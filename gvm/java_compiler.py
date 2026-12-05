"""Java-subset compiler (v0.2) targeting the zero-GC GVM bytecode architecture.

Supports:
- Primitives: long / int (i64), double (f64), boolean (bool), String
- Inline value classes & records, including nested inline value classes (zero internal pointers)
- Instance methods, constructors, static methods, and implicit `this` field access
- Closed interfaces (`sealed interface ... permits ...` and `interface` + `implements`)
  compiled to fixed-size inline tagged unions
- Growable lists (`ArrayList<Long>`, `ArrayList<Double>`, `ArrayList<ClassName>`, `List<T>`)
  with multi-stack coloring & caller-owned `r_out`
- Flat inline hash maps (`HashMap<Long, Long>`, `Map<Long, Long>`)
- Control flow: if/else, for (classic & enhanced for-each), while, switch (colon & arrow cases),
  break, continue, try/finally (deterministic cleanup before RESET)
- Compile-time zero-GC escape & lifetime checking + load-time bytecode verification
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional

from .bytecode import (
    FieldDef,
    FunctionDef,
    Instruction,
    Module,
    NUM_DATA_STACKS,
    Op,
    StructDef,
    TypeKind,
    UnionDef,
    ValueType,
    f64_to_bits,
)
from .verifier import verify_module


class CompileError(Exception):
    """Raised on syntax, type, or zero-GC region/lifetime errors."""


# ===========================================================================
# 1. Lexer
# ===========================================================================

KEYWORDS = {
    "package", "import", "public", "private", "protected", "static", "final",
    "sealed", "permits", "class", "record", "interface", "implements",
    "void", "var", "new", "this", "return",
    "if", "else", "for", "while", "switch", "case", "default",
    "break", "continue", "try", "finally",
    "true", "false", "long", "int", "double", "boolean",
}

MODIFIERS = {"public", "private", "protected", "static", "final", "sealed"}

MULTI_OPS = {"==", "!=", "<=", ">=", "&&", "||", "++", "--", "+=", "-=", "->"}
SINGLE_CHARS = set("+-*/%<>=!&|()[]{};,.:")


@dataclass
class Token:
    kind: str
    value: str
    line: int


def tokenize(src: str) -> list[Token]:
    tokens: list[Token] = []
    i = 0
    n = len(src)
    line = 1
    while i < n:
        ch = src[i]
        if ch == "\n":
            line += 1
            i += 1
            continue
        if ch in " \t\r":
            i += 1
            continue
        # Line comment //
        if ch == "/" and i + 1 < n and src[i + 1] == "/":
            while i < n and src[i] != "\n":
                i += 1
            continue
        # Block comment /* ... */
        if ch == "/" and i + 1 < n and src[i + 1] == "*":
            i += 2
            while i + 1 < n and not (src[i] == "*" and src[i + 1] == "/"):
                if src[i] == "\n":
                    line += 1
                i += 1
            if i + 1 >= n:
                raise CompileError(f"Line {line}: unterminated block comment")
            i += 2
            continue
        # String literal
        if ch == '"':
            i += 1
            chars: list[str] = []
            while i < n and src[i] != '"':
                if src[i] == "\\" and i + 1 < n:
                    esc = src[i + 1]
                    chars.append({"n": "\n", "t": "\t", '"': '"', "\\": "\\"}.get(esc, esc))
                    i += 2
                else:
                    chars.append(src[i])
                    i += 1
            if i >= n:
                raise CompileError(f"Line {line}: unterminated string literal")
            i += 1
            tokens.append(Token("STRING", "".join(chars), line))
            continue
        # Number literal (int/long or double)
        if ch.isdigit():
            start = i
            while i < n and src[i].isdigit():
                i += 1
            if i + 1 < n and src[i] == "." and src[i + 1].isdigit():
                i += 1
                while i < n and src[i].isdigit():
                    i += 1
                num_str = src[start:i]
                if i < n and src[i] in ("d", "D"):
                    i += 1
                tokens.append(Token("FLOAT", num_str, line))
            else:
                num_str = src[start:i]
                if i < n and src[i] in ("L", "l"):
                    i += 1
                tokens.append(Token("INT", num_str, line))
            continue
        # Identifier / keyword (including non-sealed)
        if ch.isalpha() or ch == "_":
            start = i
            while i < n and (src[i].isalnum() or src[i] == "_"):
                i += 1
            word = src[start:i]
            if word == "non" and i + 7 <= n and src[i:i + 7] == "-sealed":
                i += 7
                tokens.append(Token("non-sealed", "non-sealed", line))
                continue
            kind = word if word in KEYWORDS else "IDENT"
            tokens.append(Token(kind, word, line))
            continue
        # Multi-character operators
        if i + 1 < n and src[i:i + 2] in MULTI_OPS:
            op = src[i:i + 2]
            tokens.append(Token(op, op, line))
            i += 2
            continue
        if ch in SINGLE_CHARS:
            tokens.append(Token(ch, ch, line))
            i += 1
            continue
        raise CompileError(f"Line {line}: unexpected character '{ch}'")
    tokens.append(Token("EOF", "", line))
    return tokens


# ===========================================================================
# 2. AST
# ===========================================================================

@dataclass
class TypeAst:
    name: str
    type_args: list["TypeAst"] = field(default_factory=list)
    is_array: bool = False

    @property
    def is_list(self) -> bool:
        return self.name in ("ArrayList", "List")

    @property
    def is_map(self) -> bool:
        return self.name in ("HashMap", "Map")


@dataclass
class ParamAst:
    name: str
    typ: TypeAst


@dataclass
class FieldDeclAst:
    name: str
    typ: TypeAst
    line: int


@dataclass
class ConstructorDecl:
    class_name: str
    params: list[ParamAst]
    body: list["Stmt"]
    line: int


@dataclass
class MethodDecl:
    name: str
    owner_class: Optional[str]
    is_static: bool
    params: list[ParamAst]
    ret_type: TypeAst
    body: list["Stmt"]
    line: int


@dataclass
class ClassDecl:
    name: str
    is_record: bool
    implements: list[str]
    fields: list[FieldDeclAst]
    constructors: list[ConstructorDecl]
    methods: list[MethodDecl]
    line: int


@dataclass
class InterfaceMethodAst:
    name: str
    params: list[ParamAst]
    ret_type: TypeAst


@dataclass
class InterfaceDecl:
    name: str
    is_sealed: bool
    permits: list[str]
    methods: list[InterfaceMethodAst]
    line: int


class Stmt:
    line: int


@dataclass
class VarDeclStmt(Stmt):
    name: str
    typ: Optional[TypeAst]  # None for `var x = expr;`
    init: Optional["Expr"]
    line: int


@dataclass
class AssignStmt(Stmt):
    target: "Expr"
    op: str  # "=", "+=", "-="
    value: "Expr"
    line: int


@dataclass
class IncDecStmt(Stmt):
    target: "Expr"
    op: str
    line: int


@dataclass
class ReturnStmt(Stmt):
    value: Optional["Expr"]
    line: int


@dataclass
class IfStmt(Stmt):
    cond: "Expr"
    then_body: list[Stmt]
    else_body: list[Stmt]
    line: int


@dataclass
class WhileStmt(Stmt):
    cond: "Expr"
    body: list[Stmt]
    line: int


@dataclass
class ForStmt(Stmt):
    init: Optional[Stmt]
    cond: Optional["Expr"]
    post: Optional[Stmt]
    body: list[Stmt]
    line: int


@dataclass
class ForEachStmt(Stmt):
    elem_type: Optional[TypeAst]
    var_name: str
    iterable: "Expr"
    body: list[Stmt]
    line: int


@dataclass
class SwitchCase:
    exprs: list["Expr"]  # Empty = default
    body: list[Stmt]


@dataclass
class SwitchStmt(Stmt):
    expr: "Expr"
    cases: list[SwitchCase]
    line: int


@dataclass
class TryFinallyStmt(Stmt):
    try_body: list[Stmt]
    finally_body: list[Stmt]
    line: int


@dataclass
class BreakStmt(Stmt):
    line: int


@dataclass
class ContinueStmt(Stmt):
    line: int


@dataclass
class ExprStmt(Stmt):
    expr: "Expr"
    line: int


class Expr:
    line: int


@dataclass
class IntLit(Expr):
    value: int
    line: int


@dataclass
class FloatLit(Expr):
    value: float
    line: int


@dataclass
class BoolLit(Expr):
    value: bool
    line: int


@dataclass
class StrLit(Expr):
    value: str
    line: int


@dataclass
class IdentExpr(Expr):
    name: str
    line: int


@dataclass
class ThisExpr(Expr):
    line: int


@dataclass
class UnaryExpr(Expr):
    op: str
    operand: Expr
    line: int


@dataclass
class CastExpr(Expr):
    target_type: str  # "long", "int", "double"
    operand: Expr
    line: int


@dataclass
class BinaryExpr(Expr):
    op: str
    left: Expr
    right: Expr
    line: int


@dataclass
class CallExpr(Expr):
    callee: str
    args: list[Expr]
    line: int


@dataclass
class MethodCallExpr(Expr):
    target: Expr
    method: str
    args: list[Expr]
    line: int


@dataclass
class FieldExpr(Expr):
    target: Expr
    field: str
    line: int


@dataclass
class NewExpr(Expr):
    typ: TypeAst
    args: list[Expr]
    line: int


# ===========================================================================
# 3. Parser
# ===========================================================================

class Parser:
    def __init__(self, tokens: list[Token]) -> None:
        self.tokens = tokens
        self.pos = 0
        self.classes: list[ClassDecl] = []
        self.interfaces: list[InterfaceDecl] = []

    def cur(self) -> Token:
        return self.tokens[self.pos]

    def peek(self, offset: int = 1) -> Token:
        idx = min(self.pos + offset, len(self.tokens) - 1)
        return self.tokens[idx]

    def eat(self, kind: str) -> Token:
        tok = self.cur()
        if tok.kind != kind:
            raise CompileError(f"Line {tok.line}: expected '{kind}', got '{tok.value}' ({tok.kind})")
        self.pos += 1
        return tok

    def match(self, kind: str) -> bool:
        if self.cur().kind == kind:
            self.pos += 1
            return True
        return False

    def _eat_modifiers(self) -> set[str]:
        mods: set[str] = set()
        while self.cur().kind in MODIFIERS or self.cur().kind == "non-sealed":
            mods.add(self.cur().kind)
            self.pos += 1
        return mods

    def parse_program(self) -> tuple[list[ClassDecl], list[InterfaceDecl]]:
        if self.match("package"):
            while self.cur().kind not in (";", "EOF"):
                self.pos += 1
            self.eat(";")
        while self.match("import"):
            while self.cur().kind not in (";", "EOF"):
                self.pos += 1
            self.eat(";")

        while self.cur().kind != "EOF":
            if self.match(";"):
                continue
            mods = self._eat_modifiers()
            tok = self.cur()
            if tok.kind == "interface":
                self.interfaces.append(self.parse_interface_decl(mods))
            elif tok.kind == "record":
                self.classes.append(self.parse_record_decl())
            elif tok.kind == "class":
                self.classes.append(self.parse_class_decl())
            else:
                raise CompileError(f"Line {tok.line}: unexpected top-level token '{tok.value}'")
        return self.classes, self.interfaces

    def parse_type(self) -> TypeAst:
        tok = self.cur()
        if tok.kind in ("void", "long", "int", "double", "boolean", "IDENT"):
            name = tok.value
            self.pos += 1
        else:
            raise CompileError(f"Line {tok.line}: expected type name, got '{tok.value}'")

        type_args: list[TypeAst] = []
        if self.match("<"):
            if not self.match(">"):
                type_args.append(self.parse_type())
                while self.match(","):
                    type_args.append(self.parse_type())
                self.eat(">")

        is_array = False
        if self.cur().kind == "[" and self.peek().kind == "]":
            self.pos += 2
            is_array = True

        return TypeAst(name=name, type_args=type_args, is_array=is_array)

    def _try_parse_type_ahead(self) -> Optional[tuple[TypeAst, int]]:
        """Speculatively parse a TypeAst and return (type, new_pos) or None."""
        saved = self.pos
        try:
            tok = self.cur()
            if tok.kind not in ("void", "long", "int", "double", "boolean", "IDENT"):
                return None
            t = self.parse_type()
            new_pos = self.pos
            self.pos = saved
            return t, new_pos
        except CompileError:
            self.pos = saved
            return None

    def parse_interface_decl(self, mods: set[str]) -> InterfaceDecl:
        tok = self.eat("interface")
        name = self.eat("IDENT").value
        permits: list[str] = []
        if self.match("permits"):
            permits.append(self.eat("IDENT").value)
            while self.match(","):
                permits.append(self.eat("IDENT").value)
        self.eat("{")
        methods: list[InterfaceMethodAst] = []
        while self.cur().kind != "}":
            if self.match(";"):
                continue
            self._eat_modifiers()
            ret_t = self.parse_type()
            mname = self.eat("IDENT").value
            params = self._parse_param_list()
            self.eat(";")
            methods.append(InterfaceMethodAst(mname, params, ret_t))
        self.eat("}")
        return InterfaceDecl(
            name=name,
            is_sealed="sealed" in mods,
            permits=permits,
            methods=methods,
            line=tok.line,
        )

    def _parse_param_list(self) -> list[ParamAst]:
        self.eat("(")
        params: list[ParamAst] = []
        while self.cur().kind != ")":
            self._eat_modifiers()
            ptyp = self.parse_type()
            pname = self.eat("IDENT").value
            params.append(ParamAst(pname, ptyp))
            if not self.match(","):
                break
        self.eat(")")
        return params

    def parse_record_decl(self) -> ClassDecl:
        tok = self.eat("record")
        name = self.eat("IDENT").value
        params = self._parse_param_list()
        fields = [FieldDeclAst(p.name, p.typ, tok.line) for p in params]
        implements: list[str] = []
        if self.match("implements"):
            implements.append(self.eat("IDENT").value)
            while self.match(","):
                implements.append(self.eat("IDENT").value)
        self.eat("{")
        methods: list[MethodDecl] = []
        while self.cur().kind != "}":
            if self.match(";"):
                continue
            mods = self._eat_modifiers()
            ret_t = self.parse_type()
            mname = self.eat("IDENT").value
            mparams = self._parse_param_list()
            body = self.parse_block()
            methods.append(
                MethodDecl(
                    name=mname,
                    owner_class=name,
                    is_static="static" in mods,
                    params=mparams,
                    ret_type=ret_t,
                    body=body,
                    line=tok.line,
                )
            )
        self.eat("}")
        # Synthesize canonical constructor for record: `this.f = f;`
        ctor_body: list[Stmt] = [
            AssignStmt(FieldExpr(ThisExpr(tok.line), f.name, tok.line), "=", IdentExpr(f.name, tok.line), tok.line)
            for f in fields
        ]
        ctor = ConstructorDecl(class_name=name, params=params, body=ctor_body, line=tok.line)
        return ClassDecl(
            name=name,
            is_record=True,
            implements=implements,
            fields=fields,
            constructors=[ctor],
            methods=methods,
            line=tok.line,
        )

    def parse_class_decl(self) -> ClassDecl:
        tok = self.eat("class")
        name = self.eat("IDENT").value
        implements: list[str] = []
        if self.match("implements"):
            implements.append(self.eat("IDENT").value)
            while self.match(","):
                implements.append(self.eat("IDENT").value)
        self.eat("{")

        fields: list[FieldDeclAst] = []
        constructors: list[ConstructorDecl] = []
        methods: list[MethodDecl] = []

        while self.cur().kind != "}":
            if self.match(";"):
                continue
            member_line = self.cur().line
            mods = self._eat_modifiers()

            # Nested interface / record / class
            if self.cur().kind == "interface":
                self.interfaces.append(self.parse_interface_decl(mods))
                continue
            if self.cur().kind == "record":
                self.classes.append(self.parse_record_decl())
                continue
            if self.cur().kind == "class":
                self.classes.append(self.parse_class_decl())
                continue

            # Constructor: ClassName(...) { ... }
            if self.cur().kind == "IDENT" and self.cur().value == name and self.peek().kind == "(":
                self.pos += 1
                cparams = self._parse_param_list()
                cbody = self.parse_block()
                constructors.append(ConstructorDecl(name, cparams, cbody, member_line))
                continue

            # Field or method
            mtype = self.parse_type()
            mname = self.eat("IDENT").value
            if self.cur().kind == "(":
                mparams = self._parse_param_list()
                mbody = self.parse_block()
                methods.append(
                    MethodDecl(
                        name=mname,
                        owner_class=name,
                        is_static="static" in mods,
                        params=mparams,
                        ret_type=mtype,
                        body=mbody,
                        line=member_line,
                    )
                )
            else:
                self.eat(";")
                fields.append(FieldDeclAst(mname, mtype, member_line))

        self.eat("}")
        return ClassDecl(
            name=name,
            is_record=False,
            implements=implements,
            fields=fields,
            constructors=constructors,
            methods=methods,
            line=tok.line,
        )

    def parse_block(self) -> list[Stmt]:
        self.eat("{")
        stmts: list[Stmt] = []
        while self.cur().kind != "}":
            if self.match(";"):
                continue
            stmts.append(self.parse_stmt())
        self.eat("}")
        return stmts

    def parse_stmt(self) -> Stmt:
        tok = self.cur()
        if tok.kind == "return":
            return self.parse_return_stmt()
        if tok.kind == "if":
            return self.parse_if_stmt()
        if tok.kind == "while":
            return self.parse_while_stmt()
        if tok.kind == "for":
            return self.parse_for_stmt()
        if tok.kind == "switch":
            return self.parse_switch_stmt()
        if tok.kind == "try":
            return self.parse_try_stmt()
        if tok.kind == "break":
            self.pos += 1
            self.eat(";")
            return BreakStmt(line=tok.line)
        if tok.kind == "continue":
            self.pos += 1
            self.eat(";")
            return ContinueStmt(line=tok.line)
        stmt = self.parse_simple_stmt()
        self.eat(";")
        return stmt

    def parse_return_stmt(self) -> ReturnStmt:
        tok = self.eat("return")
        if self.match(";"):
            return ReturnStmt(value=None, line=tok.line)
        val = self.parse_expr()
        self.eat(";")
        return ReturnStmt(value=val, line=tok.line)

    def parse_if_stmt(self) -> IfStmt:
        tok = self.eat("if")
        self.eat("(")
        cond = self.parse_expr()
        self.eat(")")
        then_body = self.parse_block() if self.cur().kind == "{" else [self.parse_stmt()]
        else_body: list[Stmt] = []
        if self.match("else"):
            if self.cur().kind == "if":
                else_body = [self.parse_if_stmt()]
            elif self.cur().kind == "{":
                else_body = self.parse_block()
            else:
                else_body = [self.parse_stmt()]
        return IfStmt(cond=cond, then_body=then_body, else_body=else_body, line=tok.line)

    def parse_while_stmt(self) -> WhileStmt:
        tok = self.eat("while")
        self.eat("(")
        cond = self.parse_expr()
        self.eat(")")
        body = self.parse_block()
        return WhileStmt(cond=cond, body=body, line=tok.line)

    def parse_for_stmt(self) -> Stmt:
        tok = self.eat("for")
        self.eat("(")

        # Check for enhanced for-each: `for (Type x : iterable)` or `for (var x : iterable)`
        saved = self.pos
        self.match("final")
        if self.match("var"):
            if self.cur().kind == "IDENT" and self.peek().kind == ":":
                vname = self.eat("IDENT").value
                self.eat(":")
                iterable = self.parse_expr()
                self.eat(")")
                body = self.parse_block()
                return ForEachStmt(None, vname, iterable, body, tok.line)
        else:
            parsed = self._try_parse_type_ahead()
            if parsed is not None:
                etyp, after_type = parsed
                self.pos = after_type
                if self.cur().kind == "IDENT" and self.peek().kind == ":":
                    vname = self.eat("IDENT").value
                    self.eat(":")
                    iterable = self.parse_expr()
                    self.eat(")")
                    body = self.parse_block()
                    return ForEachStmt(etyp, vname, iterable, body, tok.line)
        self.pos = saved

        init: Optional[Stmt] = None
        if self.cur().kind != ";":
            init = self.parse_simple_stmt()
        self.eat(";")

        cond: Optional[Expr] = None
        if self.cur().kind != ";":
            cond = self.parse_expr()
        self.eat(";")

        post: Optional[Stmt] = None
        if self.cur().kind != ")":
            post = self.parse_simple_stmt()
        self.eat(")")

        body = self.parse_block()
        return ForStmt(init=init, cond=cond, post=post, body=body, line=tok.line)

    def parse_switch_stmt(self) -> SwitchStmt:
        tok = self.eat("switch")
        self.eat("(")
        expr = self.parse_expr()
        self.eat(")")
        self.eat("{")
        cases: list[SwitchCase] = []
        while self.cur().kind != "}":
            if self.match("case"):
                cexprs = [self.parse_expr()]
                while self.match(","):
                    cexprs.append(self.parse_expr())
                if self.match("->"):
                    cbody = self.parse_block() if self.cur().kind == "{" else [self.parse_stmt()]
                else:
                    self.eat(":")
                    cbody = []
                    while self.cur().kind not in ("case", "default", "}", "EOF"):
                        cbody.append(self.parse_stmt())
                cases.append(SwitchCase(cexprs, cbody))
            elif self.match("default"):
                if self.match("->"):
                    cbody = self.parse_block() if self.cur().kind == "{" else [self.parse_stmt()]
                else:
                    self.eat(":")
                    cbody = []
                    while self.cur().kind not in ("case", "default", "}", "EOF"):
                        cbody.append(self.parse_stmt())
                cases.append(SwitchCase([], cbody))
            else:
                raise CompileError(f"Line {self.cur().line}: expected 'case' or 'default' in switch")
        self.eat("}")
        return SwitchStmt(expr=expr, cases=cases, line=tok.line)

    def parse_try_stmt(self) -> TryFinallyStmt:
        tok = self.eat("try")
        try_body = self.parse_block()
        self.eat("finally")
        finally_body = self.parse_block()
        return TryFinallyStmt(try_body=try_body, finally_body=finally_body, line=tok.line)

    def parse_simple_stmt(self) -> Stmt:
        tok = self.cur()

        # `final` local variable modifier
        saved = self.pos
        self.match("final")

        # `var x = expr`
        if self.match("var"):
            vname = self.eat("IDENT").value
            self.eat("=")
            val = self.parse_expr()
            return VarDeclStmt(name=vname, typ=None, init=val, line=tok.line)

        # Typed local variable declaration: `Type x = expr` or `Type x`
        parsed = self._try_parse_type_ahead()
        if parsed is not None:
            vtyp, after_type = parsed
            if self.tokens[after_type].kind == "IDENT":
                self.pos = after_type
                vname = self.eat("IDENT").value
                init: Optional[Expr] = None
                if self.match("="):
                    init = self.parse_expr()
                return VarDeclStmt(name=vname, typ=vtyp, init=init, line=tok.line)

        self.pos = saved

        target = self.parse_expr()
        if self.cur().kind in ("=", "+=", "-="):
            op = self.cur().kind
            self.pos += 1
            rhs = self.parse_expr()
            return AssignStmt(target=target, op=op, value=rhs, line=tok.line)
        if self.cur().kind in ("++", "--"):
            op = self.cur().kind
            self.pos += 1
            return IncDecStmt(target=target, op=op, line=tok.line)
        return ExprStmt(expr=target, line=tok.line)

    def parse_expr(self) -> Expr:
        return self.parse_or()

    def parse_or(self) -> Expr:
        left = self.parse_and()
        while self.match("||"):
            left = BinaryExpr("||", left, self.parse_and(), left.line)
        return left

    def parse_and(self) -> Expr:
        left = self.parse_cmp()
        while self.match("&&"):
            left = BinaryExpr("&&", left, self.parse_cmp(), left.line)
        return left

    def parse_cmp(self) -> Expr:
        left = self.parse_add()
        while self.cur().kind in ("==", "!=", "<", "<=", ">", ">="):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_add(), left.line)
        return left

    def parse_add(self) -> Expr:
        left = self.parse_mul()
        while self.cur().kind in ("+", "-"):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_mul(), left.line)
        return left

    def parse_mul(self) -> Expr:
        left = self.parse_unary()
        while self.cur().kind in ("*", "/", "%"):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_unary(), left.line)
        return left

    def parse_unary(self) -> Expr:
        tok = self.cur()
        if tok.kind in ("-", "!"):
            self.pos += 1
            return UnaryExpr(tok.kind, self.parse_unary(), tok.line)
        # Primitive cast: `(double) expr`, `(long) expr`, `(int) expr`
        if (
            tok.kind == "("
            and self.peek(1).kind in ("double", "long", "int")
            and self.peek(2).kind == ")"
        ):
            target_type = self.peek(1).value
            self.pos += 3
            return CastExpr(target_type, self.parse_unary(), tok.line)
        return self.parse_postfix()

    def parse_postfix(self) -> Expr:
        expr = self.parse_primary()
        while True:
            if self.match("."):
                fname = self.eat("IDENT").value
                if self.match("("):
                    args = self._parse_arg_list()
                    expr = MethodCallExpr(expr, fname, args, expr.line)
                else:
                    expr = FieldExpr(expr, fname, expr.line)
            else:
                break
        return expr

    def _parse_arg_list(self) -> list[Expr]:
        args: list[Expr] = []
        while self.cur().kind != ")":
            args.append(self.parse_expr())
            if not self.match(","):
                break
        self.eat(")")
        return args

    def parse_primary(self) -> Expr:
        tok = self.cur()
        if tok.kind == "INT":
            self.pos += 1
            return IntLit(int(tok.value), tok.line)
        if tok.kind == "FLOAT":
            self.pos += 1
            return FloatLit(float(tok.value), tok.line)
        if tok.kind == "STRING":
            self.pos += 1
            return StrLit(tok.value, tok.line)
        if tok.kind == "true":
            self.pos += 1
            return BoolLit(True, tok.line)
        if tok.kind == "false":
            self.pos += 1
            return BoolLit(False, tok.line)
        if tok.kind == "this":
            self.pos += 1
            return ThisExpr(tok.line)
        if tok.kind == "new":
            self.pos += 1
            typ = self.parse_type()
            self.eat("(")
            args = self._parse_arg_list()
            return NewExpr(typ=typ, args=args, line=tok.line)
        if tok.kind == "(":
            self.pos += 1
            e = self.parse_expr()
            self.eat(")")
            return e
        if tok.kind == "IDENT":
            name = self.eat("IDENT").value
            if self.match("("):
                args = self._parse_arg_list()
                return CallExpr(name, args, tok.line)
            return IdentExpr(name, tok.line)
        raise CompileError(f"Line {tok.line}: unexpected token '{tok.value}' in expression")


# ===========================================================================
# 4. Region Inference & Bytecode Codegen
# ===========================================================================

@dataclass
class VarInfo:
    name: str
    local_idx: int
    vtype: ValueType
    scope_depth: int
    region: int = -1
    is_open_vec: bool = False
    vec_elem_kind: int = -1
    vec_struct_idx: int = -1


@dataclass
class FuncSig:
    index: int
    name: str
    num_regions: int
    param_types: list[ValueType]
    return_types: list[ValueType]
    out_region: int
    scratch_regions: list[int]


@dataclass
class BreakCtx:
    scope_depth: int
    finally_depth: int
    is_loop: bool
    break_jumps: list[int] = field(default_factory=list)
    continue_jumps: list[int] = field(default_factory=list)


@dataclass
class _CompiledFnWorkItem:
    mangled_name: str
    owner_class: Optional[str]
    is_instance: bool
    params: list[ParamAst]
    ret_type: TypeAst
    body: list[Stmt]
    line: int


class JavaToGVMCompiler:
    def __init__(self) -> None:
        self.structs: list[StructDef] = []
        self.struct_map: dict[str, int] = {}
        self.class_decls: dict[str, ClassDecl] = {}
        self.unions: list[UnionDef] = []
        self.union_map: dict[str, int] = {}
        self.iface_decls: dict[str, InterfaceDecl] = {}
        self.string_pool: list[str] = []
        self.string_map: dict[str, int] = {}
        self.func_sigs: dict[str, FuncSig] = {}
        # (class_name, method_name) -> mangled_func_name
        self.methods: dict[tuple[str, str], str] = {}
        # (class_name, arity) -> mangled_ctor_name
        self.constructors: dict[tuple[str, int], str] = {}
        # static_methods: (class_name, method_name) -> mangled_func_name, plus unqualified name -> mangled_func_name
        self.static_methods: dict[tuple[str, str], str] = {}
        self.unqualified_funcs: dict[str, str] = {}

    def intern_string(self, s: str) -> int:
        if s not in self.string_map:
            self.string_map[s] = len(self.string_pool)
            self.string_pool.append(s)
        return self.string_map[s]

    def _resolve_type(self, t: TypeAst, region: int = -1, inline_field: bool = False) -> ValueType:
        if t.is_array:
            raise CompileError(f"Arrays ('{t.name}[]') are not supported; use ArrayList<T> on a Data Stack")
        if t.name == "void":
            return ValueType.void()
        if t.is_map:
            if t.type_args:
                if len(t.type_args) != 2 or t.type_args[0].name not in ("Long", "Integer") or t.type_args[1].name not in ("Long", "Integer"):
                    raise CompileError("Only HashMap<Long, Long> / Map<Long, Long> is supported")
            return ValueType.ref_map_i64(region)
        if t.is_list:
            if not t.type_args:
                raise CompileError("List/ArrayList type requires an element type parameter")
            elem = t.type_args[0]
            if elem.name in ("Long", "Integer"):
                return ValueType.ref_vec_i64(region)
            if elem.name == "Double":
                return ValueType.ref_vec_f64(region)
            if elem.name in self.struct_map:
                return ValueType.ref_vec_struct(region, self.struct_map[elem.name])
            raise CompileError(f"Unsupported ArrayList element type ArrayList<{elem.name}>")
        if t.name in ("long", "int", "Long", "Integer"):
            return ValueType.i64()
        if t.name in ("double", "Double"):
            return ValueType.f64()
        if t.name in ("boolean", "Boolean"):
            return ValueType.boolean()
        if t.name == "String":
            return ValueType.ref_str(region)
        if t.name in self.struct_map:
            if inline_field:
                return ValueType.struct_val(self.struct_map[t.name])
            return ValueType.ref_struct(region, self.struct_map[t.name])
        if t.name in self.union_map:
            return ValueType.ref_union(region, self.union_map[t.name])
        raise CompileError(f"Unknown type '{t.name}'")

    def _is_value_class(self, cd: ClassDecl) -> bool:
        return bool(
            cd.is_record
            or cd.fields
            or cd.implements
            or cd.constructors
            or any(not m.is_static for m in cd.methods)
        )

    def _check_struct_cycles(self) -> None:
        visiting: set[int] = set()
        visited: set[int] = set()

        def dfs(sidx: int) -> None:
            if sidx in visited:
                return
            if sidx in visiting:
                raise CompileError(
                    f"Recursive inline value class '{self.structs[sidx].name}' is disallowed in zero-GC mode; "
                    f"use flat long indices into an ArrayList<{self.structs[sidx].name}> arena instead"
                )
            visiting.add(sidx)
            for f in self.structs[sidx].fields:
                if f.vtype.kind == TypeKind.STRUCT:
                    dfs(f.vtype.struct_idx)
            visiting.remove(sidx)
            visited.add(sidx)

        for i in range(len(self.structs)):
            dfs(i)

    def compile(self, src: str) -> Module:
        tokens = tokenize(src)
        class_decls, iface_decls = Parser(tokens).parse_program()

        # Pass 1: register value classes / records as inline StructDefs
        value_classes: list[ClassDecl] = []
        for cd in class_decls:
            if cd.name in self.class_decls:
                raise CompileError(f"Line {cd.line}: duplicate class '{cd.name}'")
            self.class_decls[cd.name] = cd
            if self._is_value_class(cd):
                self.struct_map[cd.name] = len(self.structs)
                self.structs.append(StructDef(cd.name))
                value_classes.append(cd)

        for cd in value_classes:
            sidx = self.struct_map[cd.name]
            fields: list[FieldDef] = []
            for fd in cd.fields:
                ftyp = fd.typ
                if ftyp.is_list or ftyp.is_map or ftyp.is_array or ftyp.name == "String":
                    raise CompileError(
                        f"Line {fd.line}: value class field '{cd.name}.{fd.name}' cannot contain heap reference/collection; "
                        f"use flat long indices into an ArrayList<T> Data Stack arena instead"
                    )
                if ftyp.name in self.struct_map and self.struct_map[ftyp.name] == sidx:
                    raise CompileError(
                        f"Line {fd.line}: recursive reference field '{cd.name}.{fd.name}' is disallowed in zero-GC mode; "
                        f"use flat long indices into an ArrayList<{cd.name}> Data Stack arena instead"
                    )
                vt = self._resolve_type(ftyp, inline_field=True)
                fields.append(FieldDef(fd.name, vt))
            self.structs[sidx].fields = fields

        self._check_struct_cycles()
        for st in self.structs:
            st.compute_layout(self.structs)

        # Pass 1.5: register methods and build closed-interface UnionDefs
        for cd in value_classes:
            for m in cd.methods:
                if not m.is_static:
                    self.methods[(cd.name, m.name)] = f"{cd.name}__{m.name}"

        for idcl in iface_decls:
            self.iface_decls[idcl.name] = idcl
            impls: list[int] = []
            for cd in value_classes:
                implements_iface = idcl.name in cd.implements
                if idcl.is_sealed and idcl.permits:
                    if implements_iface and cd.name not in idcl.permits:
                        raise CompileError(
                            f"Line {cd.line}: class '{cd.name}' is not permitted to implement sealed interface '{idcl.name}'"
                        )
                    if cd.name in idcl.permits:
                        implements_iface = True
                if implements_iface:
                    for im in idcl.methods:
                        if (cd.name, im.name) not in self.methods:
                            raise CompileError(
                                f"Line {cd.line}: class '{cd.name}' must implement method '{im.name}' of interface '{idcl.name}'"
                            )
                    impls.append(self.struct_map[cd.name])
            u = UnionDef(idcl.name, impls)
            u.compute_layout(self.structs)
            self.union_map[idcl.name] = len(self.unions)
            self.unions.append(u)

        # Pass 2: collect all methods & constructors into work items and assign region signatures
        work_items: list[_CompiledFnWorkItem] = []

        for cd in class_decls:
            # Explicit constructors
            for ctor in cd.constructors:
                cname = f"{cd.name}__init_{len(ctor.params)}"
                self.constructors[(cd.name, len(ctor.params))] = cname
                work_items.append(
                    _CompiledFnWorkItem(
                        mangled_name=cname,
                        owner_class=cd.name,
                        is_instance=True,
                        params=ctor.params,
                        ret_type=TypeAst("void"),
                        body=ctor.body,
                        line=ctor.line,
                    )
                )

            # Methods (static & instance)
            for m in cd.methods:
                if m.is_static:
                    is_main = m.name == "main"
                    mangled = "main" if is_main else f"{cd.name}__{m.name}"
                    self.static_methods[(cd.name, m.name)] = mangled
                    if m.name not in self.unqualified_funcs:
                        self.unqualified_funcs[m.name] = mangled
                    # Strip `String[] args` on `public static void main(String[] args)`
                    mparams = [] if is_main else m.params
                    work_items.append(
                        _CompiledFnWorkItem(
                            mangled_name=mangled,
                            owner_class=cd.name,
                            is_instance=False,
                            params=mparams,
                            ret_type=m.ret_type,
                            body=m.body,
                            line=m.line,
                        )
                    )
                else:
                    mangled = f"{cd.name}__{m.name}"
                    work_items.append(
                        _CompiledFnWorkItem(
                            mangled_name=mangled,
                            owner_class=cd.name,
                            is_instance=True,
                            params=m.params,
                            ret_type=m.ret_type,
                            body=m.body,
                            line=m.line,
                        )
                    )

        for fi, item in enumerate(work_items):
            all_params: list[ParamAst] = []
            if item.is_instance:
                assert item.owner_class is not None
                all_params.append(ParamAst("this", TypeAst(item.owner_class)))
            all_params.extend(item.params)

            next_r = 0
            param_types: list[ValueType] = []
            for p in all_params:
                vt = self._resolve_type(p.typ, region=next_r)
                if vt.is_ref():
                    next_r += 1
                param_types.append(vt)

            out_region = -1
            ret_types: list[ValueType] = []
            if item.ret_type.name != "void":
                rt = self._resolve_type(item.ret_type, region=next_r)
                if rt.is_ref():
                    out_region = next_r
                    next_r += 1
                    rt = rt.with_region(out_region)
                ret_types.append(rt)

            num_scratch = max(0, NUM_DATA_STACKS - next_r)
            scratch_regions = list(range(next_r, next_r + num_scratch))
            total_regions = next_r + num_scratch

            self.func_sigs[item.mangled_name] = FuncSig(
                index=fi,
                name=item.mangled_name,
                num_regions=total_regions,
                param_types=param_types,
                return_types=ret_types,
                out_region=out_region,
                scratch_regions=scratch_regions,
            )

        # Pass 3: compile each function body
        functions: list[FunctionDef] = []
        entry_idx = 0
        for fi, item in enumerate(work_items):
            if item.mangled_name == "main":
                entry_idx = fi
            functions.append(_FuncCompiler(self, item, self.func_sigs[item.mangled_name]).compile())

        mod = Module(
            structs=self.structs,
            unions=self.unions,
            string_pool=self.string_pool,
            functions=functions,
            entry_func=entry_idx,
        )
        verify_module(mod)
        return mod


class _FuncCompiler:
    def __init__(self, parent: JavaToGVMCompiler, item: _CompiledFnWorkItem, sig: FuncSig) -> None:
        self.parent = parent
        self.item = item
        self.sig = sig
        self.code: list[Instruction] = []
        self.local_types: list[ValueType] = list(sig.param_types)
        self.scopes: list[dict[str, VarInfo]] = [{}]
        self.scope_marks: list[list[int]] = [[]]
        self.open_vec_regions: set[int] = set()
        self.region_mark_depth: dict[int, int] = {r: 0 for r in range(sig.num_regions)}
        self.returned_vars: set[str] = self._find_returned_vars(item.body)
        self.break_stack: list[BreakCtx] = []
        self.finally_stack: list[list[Stmt]] = []

        all_params: list[ParamAst] = []
        if item.is_instance:
            assert item.owner_class is not None
            all_params.append(ParamAst("this", TypeAst(item.owner_class)))
        all_params.extend(item.params)

        for i, (p, pt) in enumerate(zip(all_params, sig.param_types)):
            self.scopes[0][p.name] = VarInfo(
                name=p.name,
                local_idx=i,
                vtype=pt,
                scope_depth=0,
                region=pt.region if pt.is_ref() else -1,
            )

    def _find_returned_vars(self, stmts: list[Stmt]) -> set[str]:
        found: set[str] = set()
        for s in stmts:
            if isinstance(s, ReturnStmt):
                if isinstance(s.value, IdentExpr):
                    found.add(s.value.name)
            elif isinstance(s, IfStmt):
                found |= self._find_returned_vars(s.then_body)
                found |= self._find_returned_vars(s.else_body)
            elif isinstance(s, (ForStmt, ForEachStmt, WhileStmt)):
                found |= self._find_returned_vars(s.body)
            elif isinstance(s, SwitchStmt):
                for c in s.cases:
                    found |= self._find_returned_vars(c.body)
            elif isinstance(s, TryFinallyStmt):
                found |= self._find_returned_vars(s.try_body)
                found |= self._find_returned_vars(s.finally_body)
        return found

    def emit(self, op: Op, arg0: int = 0, arg1: int = 0, region_map: tuple[int, ...] = ()) -> int:
        idx = len(self.code)
        self.code.append(Instruction(op, arg0, arg1, region_map))
        return idx

    def lookup_optional(self, name: str) -> Optional[VarInfo]:
        for scope in reversed(self.scopes):
            if name in scope:
                return scope[name]
        return None

    def lookup(self, name: str, line: int) -> VarInfo:
        v = self.lookup_optional(name)
        if v is not None:
            return v
        raise CompileError(f"Line {line}: undefined variable '{name}'")

    def _this_field_index(self, name: str) -> Optional[tuple[VarInfo, StructDef, int]]:
        """Inside an instance method, check if `name` refers to an implicit `this.<name>` field."""
        if not self.item.is_instance:
            return None
        this_var = self.scopes[0]["this"]
        st_def = self.parent.structs[this_var.vtype.struct_idx]
        for i, f in enumerate(st_def.fields):
            if f.name == name:
                return this_var, st_def, i
        return None

    def alloc_local(self, vtype: ValueType) -> int:
        idx = len(self.local_types)
        self.local_types.append(vtype)
        return idx

    def pick_free_scratch_region(self, line: int, avoid: Optional[set[int]] = None) -> int:
        avoid = avoid or set()
        for r in self.sig.scratch_regions:
            if r not in self.open_vec_regions and r not in avoid:
                return r
        raise CompileError(
            f"Line {line}: no free Data Stack available (all {len(self.sig.scratch_regions)} scratch stacks busy)"
        )

    def ensure_marked_in_current_scope(self, r: int) -> None:
        if r == self.sig.out_region:
            return
        if r not in self.scope_marks[-1]:
            self.emit(Op.MARK, r)
            self.scope_marks[-1].append(r)
            self.region_mark_depth[r] += 1

    def close_var_vec_if_open(self, var: VarInfo) -> None:
        if var.is_open_vec:
            self.emit(Op.VEC_CLOSE, var.region)
            var.is_open_vec = False
            self.open_vec_regions.discard(var.region)

    def push_scope(self) -> None:
        self.scopes.append({})
        self.scope_marks.append([])

    def pop_scope(self) -> None:
        for var in self.scopes[-1].values():
            if var.is_open_vec:
                self.emit(Op.VEC_CLOSE, var.region)
                var.is_open_vec = False
                self.open_vec_regions.discard(var.region)
        for r in reversed(self.scope_marks[-1]):
            self.emit(Op.RESET, r)
            self.region_mark_depth[r] -= 1
        self.scopes.pop()
        self.scope_marks.pop()

    def _emit_resets_above_depth(self, min_depth: int) -> None:
        for depth in range(len(self.scopes) - 1, min_depth, -1):
            for var in self.scopes[depth].values():
                if var.is_open_vec:
                    self.emit(Op.VEC_CLOSE, var.region)
            for r in reversed(self.scope_marks[depth]):
                self.emit(Op.RESET, r)

    def _emit_finally_blocks(self, down_to: int = 0) -> None:
        if len(self.finally_stack) <= down_to:
            return
        saved = self.finally_stack[down_to:]
        self.finally_stack = self.finally_stack[:down_to]
        try:
            for block in reversed(saved):
                self.push_scope()
                for s in block:
                    self.compile_stmt(s)
                self.pop_scope()
        finally:
            self.finally_stack.extend(saved)

    def _emit_all_resets_for_return(self, preserve_var: Optional[VarInfo] = None) -> None:
        for sc in reversed(self.scopes):
            for var in sc.values():
                if var.is_open_vec and var is not preserve_var:
                    self.emit(Op.VEC_CLOSE, var.region)
        for marks in reversed(self.scope_marks):
            for r in reversed(marks):
                self.emit(Op.RESET, r)

    def _is_fallthrough_reachable(self) -> bool:
        if not self.code:
            return True
        if self.code[-1].op not in (Op.RET, Op.RET_VOID, Op.JMP):
            return True
        cur_pc = len(self.code)
        return any(
            ins.op in (Op.JMP, Op.JMP_IF_FALSE) and ins.arg0 == cur_pc
            for ins in self.code
        )

    def compile(self) -> FunctionDef:
        for stmt in self.item.body:
            self.compile_stmt(stmt)

        if self._is_fallthrough_reachable():
            if not self.sig.return_types:
                self._emit_all_resets_for_return()
                self.emit(Op.RET_VOID)
            else:
                raise CompileError(f"Method '{self.sig.name}' missing return statement")

        return FunctionDef(
            name=self.sig.name,
            num_regions=self.sig.num_regions,
            param_types=self.sig.param_types,
            return_types=self.sig.return_types,
            local_types=self.local_types,
            code=self.code,
        )

    def compile_stmt(self, stmt: Stmt) -> None:
        if isinstance(stmt, VarDeclStmt):
            self._compile_var_decl(stmt)
        elif isinstance(stmt, AssignStmt):
            self._compile_assign(stmt)
        elif isinstance(stmt, IncDecStmt):
            self._compile_inc_dec(stmt)
        elif isinstance(stmt, ReturnStmt):
            self._compile_return(stmt)
        elif isinstance(stmt, IfStmt):
            self._compile_if(stmt)
        elif isinstance(stmt, WhileStmt):
            self._compile_while(stmt)
        elif isinstance(stmt, ForStmt):
            self._compile_for(stmt)
        elif isinstance(stmt, ForEachStmt):
            self._compile_for_each(stmt)
        elif isinstance(stmt, SwitchStmt):
            self._compile_switch(stmt)
        elif isinstance(stmt, TryFinallyStmt):
            self._compile_try_finally(stmt)
        elif isinstance(stmt, BreakStmt):
            self._compile_break(stmt)
        elif isinstance(stmt, ContinueStmt):
            self._compile_continue(stmt)
        elif isinstance(stmt, ExprStmt):
            vt = self.compile_expr(stmt.expr)
            if vt.kind != TypeKind.VOID:
                self.emit(Op.POP)
        else:
            raise CompileError(f"Line {stmt.line}: unsupported statement")

    def _pack_to_union_if_needed(
        self,
        actual: ValueType,
        expected: ValueType,
        line: int,
        target_r: Optional[int] = None,
        avoid: Optional[set[int]] = None,
    ) -> ValueType:
        if expected.is_ref_union() and actual.is_ref_struct():
            uidx = expected.struct_idx
            udef = self.parent.unions[uidx]
            if actual.struct_idx not in udef.impl_structs:
                st_name = self.parent.structs[actual.struct_idx].name
                raise CompileError(f"Line {line}: class '{st_name}' does not implement interface '{udef.name}'")
            tag = udef.impl_structs.index(actual.struct_idx)
            if target_r is not None and target_r not in self.open_vec_regions and target_r not in (avoid or set()):
                r = target_r
            else:
                r = self.pick_free_scratch_region(line, avoid=avoid)
                self.ensure_marked_in_current_scope(r)
            self.emit(Op.UNION_PACK, r, (uidx << 8) | tag)
            return ValueType.ref_union(r, uidx)
        return actual

    def _compile_var_decl(self, stmt: VarDeclStmt) -> None:
        scope_depth = len(self.scopes) - 1
        name = stmt.name

        # `ArrayList<T> out = new ArrayList<>();` or `var out = new ArrayList<T>();`
        if isinstance(stmt.init, NewExpr) and stmt.init.typ.is_list:
            list_type_ast = stmt.init.typ if stmt.init.typ.type_args else stmt.typ
            if list_type_ast is None or not list_type_ast.type_args:
                raise CompileError(f"Line {stmt.line}: cannot infer element type for ArrayList")
            use_out = (
                name in self.returned_vars
                and self.sig.out_region >= 0
                and self.sig.out_region not in self.open_vec_regions
                and scope_depth == 0
            )
            if use_out:
                r = self.sig.out_region
            else:
                r = self.pick_free_scratch_region(stmt.line)
                self.ensure_marked_in_current_scope(r)

            vt = self.parent._resolve_type(list_type_ast, region=r)
            lidx = self.alloc_local(vt)
            if vt.elem_kind == TypeKind.I64:
                self.emit(Op.VEC_OPEN_I64, r)
                elem_kind, sidx = int(TypeKind.I64), -1
            elif vt.elem_kind == TypeKind.F64:
                self.emit(Op.VEC_OPEN_F64, r)
                elem_kind, sidx = int(TypeKind.F64), -1
            else:
                self.emit(Op.VEC_OPEN_STRUCT, r, vt.struct_idx)
                elem_kind, sidx = int(TypeKind.STRUCT), vt.struct_idx
            self.emit(Op.STORE_LOCAL, lidx)
            self.open_vec_regions.add(r)
            self.scopes[-1][name] = VarInfo(
                name=name,
                local_idx=lidx,
                vtype=vt,
                scope_depth=scope_depth,
                region=r,
                is_open_vec=True,
                vec_elem_kind=elem_kind,
                vec_struct_idx=sidx,
            )
            return

        # Uninitialized declaration: `long x;`
        if stmt.typ is not None and stmt.init is None:
            vt = self.parent._resolve_type(stmt.typ)
            if vt.kind == TypeKind.I64:
                lidx = self.alloc_local(vt)
                self.emit(Op.PUSH_I64, 0)
                self.emit(Op.STORE_LOCAL, lidx)
                self.scopes[-1][name] = VarInfo(name, lidx, vt, scope_depth)
                return
            if vt.kind == TypeKind.F64:
                lidx = self.alloc_local(vt)
                self.emit(Op.PUSH_F64, f64_to_bits(0.0))
                self.emit(Op.STORE_LOCAL, lidx)
                self.scopes[-1][name] = VarInfo(name, lidx, vt, scope_depth)
                return
            if vt.kind == TypeKind.BOOL:
                lidx = self.alloc_local(vt)
                self.emit(Op.PUSH_BOOL, 0)
                self.emit(Op.STORE_LOCAL, lidx)
                self.scopes[-1][name] = VarInfo(name, lidx, vt, scope_depth)
                return
            if vt.is_ref_str():
                pidx = self.parent.intern_string("")
                lidx = self.alloc_local(ValueType.ref_str(-1))
                self.emit(Op.PUSH_STR_LIT, pidx)
                self.emit(Op.STORE_LOCAL, lidx)
                self.scopes[-1][name] = VarInfo(name, lidx, ValueType.ref_str(-1), scope_depth, region=-1)
                return
            raise CompileError(f"Line {stmt.line}: default initialization not supported for type {stmt.typ.name}")

        assert stmt.init is not None
        target_r: Optional[int] = None
        if name in self.returned_vars and self.sig.out_region >= 0 and scope_depth == 0:
            target_r = self.sig.out_region

        vt = self.compile_expr(stmt.init, target_region=target_r)
        if stmt.typ is not None:
            expected = self.parent._resolve_type(stmt.typ)
            vt = self._pack_to_union_if_needed(vt, expected, stmt.line, target_r=target_r)
        lidx = self.alloc_local(vt)
        self.emit(Op.STORE_LOCAL, lidx)
        self.scopes[-1][name] = VarInfo(
            name=name,
            local_idx=lidx,
            vtype=vt,
            scope_depth=scope_depth,
            region=vt.region if vt.is_ref() else -1,
        )

    def _compile_assign(self, stmt: AssignStmt) -> None:
        target = stmt.target

        # Implicit `this.field = ...` inside instance methods
        if isinstance(target, IdentExpr) and self.lookup_optional(target.name) is None:
            tf = self._this_field_index(target.name)
            if tf is not None:
                target = FieldExpr(ThisExpr(target.line), target.name, target.line)

        # Local variable assignment
        if isinstance(target, IdentExpr):
            var = self.lookup(target.name, stmt.line)
            if stmt.op in ("+=", "-="):
                self.emit(Op.LOAD_LOCAL, var.local_idx)
                vt = self.compile_expr(stmt.value)
                if var.vtype.kind == TypeKind.I64 and vt.kind == TypeKind.I64:
                    self.emit(Op.ADD if stmt.op == "+=" else Op.SUB)
                elif var.vtype.kind == TypeKind.F64 and vt.kind == TypeKind.F64:
                    self.emit(Op.FADD if stmt.op == "+=" else Op.FSUB)
                else:
                    raise CompileError(f"Line {stmt.line}: {stmt.op} type mismatch")
                self.emit(Op.STORE_LOCAL, var.local_idx)
                return

            vt = self.compile_expr(stmt.value, target_region=var.region if var.region >= 0 else None)
            vt = self._pack_to_union_if_needed(vt, var.vtype, stmt.line, target_r=var.region if var.region >= 0 else None)
            if vt.is_ref() and vt.region >= 0:
                if var.scope_depth < len(self.scopes) - 1 and self.region_mark_depth.get(vt.region, 0) > 0:
                    raise CompileError(
                        f"Line {stmt.line}: lifetime escape violation: cannot assign reference from inner "
                        f"marked region r{vt.region} to outer variable '{var.name}' (zero-GC mode)"
                    )
                if var.vtype.is_ref() and var.vtype.region >= 0 and var.vtype.region != vt.region:
                    raise CompileError(
                        f"Line {stmt.line}: region mismatch assigning r{vt.region} to '{var.name}' (r{var.vtype.region})"
                    )
            self.emit(Op.STORE_LOCAL, var.local_idx)
            return

        # Field assignment: `obj.field = expr` (supports nested inline value classes!)
        if isinstance(target, FieldExpr):
            obj_t = self.compile_expr(target.target)
            if not obj_t.is_ref_struct():
                raise CompileError(f"Line {stmt.line}: field assignment requires value class ref")
            st_def = self.parent.structs[obj_t.struct_idx]
            fidx = st_def.field_index(target.field)
            fdef = st_def.fields[fidx]

            # Nested inline value class assignment: `r.size = new Point(6, 7);`
            if fdef.vtype.kind == TypeKind.STRUCT:
                self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                tmp_r = self.pick_free_scratch_region(stmt.line, avoid={obj_t.region})
                self.emit(Op.MARK, tmp_r)
                self.region_mark_depth[tmp_r] += 1
                rhs_t = self.compile_expr(stmt.value, target_region=tmp_r)
                if not (rhs_t.is_ref_struct() and rhs_t.struct_idx == fdef.vtype.struct_idx):
                    raise CompileError(f"Line {stmt.line}: nested value class assignment type mismatch")
                self.emit(Op.COPY_STRUCT, fdef.vtype.struct_idx)
                self.emit(Op.RESET, tmp_r)
                self.region_mark_depth[tmp_r] -= 1
                return

            if stmt.op in ("+=", "-="):
                self.emit(Op.DUP)
                self.emit(Op.GET_FIELD, fidx, fdef.offset)
                vt = self.compile_expr(stmt.value)
                if fdef.vtype.kind == TypeKind.F64:
                    self.emit(Op.FADD if stmt.op == "+=" else Op.FSUB)
                else:
                    self.emit(Op.ADD if stmt.op == "+=" else Op.SUB)
                self.emit(Op.SET_FIELD, fidx, fdef.offset)
            else:
                self.compile_expr(stmt.value)
                self.emit(Op.SET_FIELD, fidx, fdef.offset)
            return

        raise CompileError(f"Line {stmt.line}: unsupported assignment target")

    def _compile_inc_dec(self, stmt: IncDecStmt) -> None:
        if not isinstance(stmt.target, IdentExpr):
            raise CompileError(f"Line {stmt.line}: ++/-- only supported on local variables")
        var = self.lookup(stmt.target.name, stmt.line)
        self.emit(Op.LOAD_LOCAL, var.local_idx)
        self.emit(Op.PUSH_I64, 1)
        self.emit(Op.ADD if stmt.op == "++" else Op.SUB)
        self.emit(Op.STORE_LOCAL, var.local_idx)

    def _compile_return(self, stmt: ReturnStmt) -> None:
        if stmt.value is None:
            if self.sig.return_types:
                raise CompileError(f"Line {stmt.line}: missing return value in non-void method")
            self._emit_finally_blocks(0)
            self._emit_all_resets_for_return()
            self.emit(Op.RET_VOID)
            return

        if not self.sig.return_types:
            raise CompileError(f"Line {stmt.line}: cannot return a value from void method")

        preserve_var: Optional[VarInfo] = None
        target_r = self.sig.out_region if self.sig.out_region >= 0 else None

        if isinstance(stmt.value, IdentExpr):
            v = self.lookup_optional(stmt.value.name)
            if v is not None and v.is_open_vec:
                if v.region != self.sig.out_region:
                    raise CompileError(
                        f"Line {stmt.line}: cannot return local list '{v.name}' (in scratch region r{v.region})"
                    )
                self.close_var_vec_if_open(v)
                preserve_var = v

        vt = self.compile_expr(stmt.value, target_region=target_r)
        vt = self._pack_to_union_if_needed(vt, self.sig.return_types[0], stmt.line, target_r=target_r)
        if vt.is_ref() and vt.region >= 0 and self.region_mark_depth.get(vt.region, 0) > 0:
            raise CompileError(
                f"Line {stmt.line}: cannot return dangling reference from locally marked region r{vt.region}"
            )

        if self.finally_stack:
            ret_tmp = self.alloc_local(vt)
            self.emit(Op.STORE_LOCAL, ret_tmp)
            self._emit_finally_blocks(0)
            self.emit(Op.LOAD_LOCAL, ret_tmp)

        self._emit_all_resets_for_return(preserve_var=preserve_var)
        self.emit(Op.RET)

    def _compile_if(self, stmt: IfStmt) -> None:
        cond_t = self.compile_expr(stmt.cond)
        if cond_t.kind != TypeKind.BOOL:
            raise CompileError(f"Line {stmt.line}: if condition must be boolean")
        jmp_false = self.emit(Op.JMP_IF_FALSE, 0)

        self.push_scope()
        for s in stmt.then_body:
            self.compile_stmt(s)
        self.pop_scope()

        if stmt.else_body:
            jmp_end = self.emit(Op.JMP, 0) if self._is_fallthrough_reachable() else -1
            self.code[jmp_false].arg0 = len(self.code)
            self.push_scope()
            for s in stmt.else_body:
                self.compile_stmt(s)
            self.pop_scope()
            if jmp_end >= 0:
                self.code[jmp_end].arg0 = len(self.code)
        else:
            self.code[jmp_false].arg0 = len(self.code)

    def _compile_while(self, stmt: WhileStmt) -> None:
        self.push_scope()
        loop_scope_depth = len(self.scopes) - 1
        loop_start = len(self.code)

        cond_t = self.compile_expr(stmt.cond)
        if cond_t.kind != TypeKind.BOOL:
            raise CompileError(f"Line {stmt.line}: while condition must be boolean")
        jmp_exit = self.emit(Op.JMP_IF_FALSE, 0)

        ctx = BreakCtx(scope_depth=loop_scope_depth, finally_depth=len(self.finally_stack), is_loop=True)
        self.break_stack.append(ctx)

        self.push_scope()
        for s in stmt.body:
            self.compile_stmt(s)
        self.pop_scope()

        self.break_stack.pop()

        continue_pc = len(self.code)
        for cj in ctx.continue_jumps:
            self.code[cj].arg0 = continue_pc

        self.emit(Op.JMP, loop_start)
        exit_pc = len(self.code)
        self.code[jmp_exit].arg0 = exit_pc
        for bj in ctx.break_jumps:
            self.code[bj].arg0 = exit_pc
        self.pop_scope()

    def _compile_for(self, stmt: ForStmt) -> None:
        self.push_scope()
        loop_scope_depth = len(self.scopes) - 1
        if stmt.init is not None:
            self.compile_stmt(stmt.init)

        loop_start = len(self.code)
        jmp_exit = -1
        if stmt.cond is not None:
            cond_t = self.compile_expr(stmt.cond)
            if cond_t.kind != TypeKind.BOOL:
                raise CompileError(f"Line {stmt.line}: for condition must be boolean")
            jmp_exit = self.emit(Op.JMP_IF_FALSE, 0)

        ctx = BreakCtx(scope_depth=loop_scope_depth, finally_depth=len(self.finally_stack), is_loop=True)
        self.break_stack.append(ctx)

        self.push_scope()
        for s in stmt.body:
            self.compile_stmt(s)
        self.pop_scope()

        self.break_stack.pop()

        continue_pc = len(self.code)
        for cj in ctx.continue_jumps:
            self.code[cj].arg0 = continue_pc

        if stmt.post is not None:
            self.compile_stmt(stmt.post)
        self.emit(Op.JMP, loop_start)

        exit_pc = len(self.code)
        if jmp_exit >= 0:
            self.code[jmp_exit].arg0 = exit_pc
        for bj in ctx.break_jumps:
            self.code[bj].arg0 = exit_pc
        self.pop_scope()

    def _compile_for_each(self, stmt: ForEachStmt) -> None:
        self.push_scope()
        loop_scope_depth = len(self.scopes) - 1

        iter_t = self.compile_expr(stmt.iterable)
        if not iter_t.is_ref_vec():
            raise CompileError(f"Line {stmt.line}: enhanced for-each requires an ArrayList/List, got {iter_t}")
        vec_loc = self.alloc_local(iter_t)
        self.emit(Op.STORE_LOCAL, vec_loc)

        idx_loc = self.alloc_local(ValueType.i64())
        self.emit(Op.PUSH_I64, 0)
        self.emit(Op.STORE_LOCAL, idx_loc)

        loop_start = len(self.code)
        self.emit(Op.LOAD_LOCAL, idx_loc)
        self.emit(Op.LOAD_LOCAL, vec_loc)
        self.emit(Op.VEC_LEN)
        self.emit(Op.LT)
        jmp_exit = self.emit(Op.JMP_IF_FALSE, 0)

        ctx = BreakCtx(scope_depth=loop_scope_depth, finally_depth=len(self.finally_stack), is_loop=True)
        self.break_stack.append(ctx)

        self.push_scope()
        body_depth = len(self.scopes) - 1
        self.emit(Op.LOAD_LOCAL, vec_loc)
        self.emit(Op.LOAD_LOCAL, idx_loc)
        if iter_t.elem_kind == TypeKind.I64:
            self.emit(Op.VEC_GET_I64)
            elem_t = ValueType.i64()
        elif iter_t.elem_kind == TypeKind.F64:
            self.emit(Op.VEC_GET_F64)
            elem_t = ValueType.f64()
        else:
            self.emit(Op.VEC_GET_ELEM_REF, iter_t.struct_idx)
            elem_t = ValueType.ref_struct(iter_t.region, iter_t.struct_idx)
        vloc = self.alloc_local(elem_t)
        self.emit(Op.STORE_LOCAL, vloc)
        self.scopes[-1][stmt.var_name] = VarInfo(
            stmt.var_name, vloc, elem_t, body_depth, region=elem_t.region if elem_t.is_ref() else -1
        )

        for s in stmt.body:
            self.compile_stmt(s)
        self.pop_scope()
        self.break_stack.pop()

        continue_pc = len(self.code)
        for cj in ctx.continue_jumps:
            self.code[cj].arg0 = continue_pc

        self.emit(Op.LOAD_LOCAL, idx_loc)
        self.emit(Op.PUSH_I64, 1)
        self.emit(Op.ADD)
        self.emit(Op.STORE_LOCAL, idx_loc)
        self.emit(Op.JMP, loop_start)

        exit_pc = len(self.code)
        self.code[jmp_exit].arg0 = exit_pc
        for bj in ctx.break_jumps:
            self.code[bj].arg0 = exit_pc
        self.pop_scope()

    def _compile_switch(self, stmt: SwitchStmt) -> None:
        val_t = self.compile_expr(stmt.expr)
        tmp = self.alloc_local(val_t)
        self.emit(Op.STORE_LOCAL, tmp)

        switch_ctx = BreakCtx(scope_depth=len(self.scopes) - 1, finally_depth=len(self.finally_stack), is_loop=False)
        self.break_stack.append(switch_ctx)

        end_jumps: list[int] = []
        default_case: Optional[SwitchCase] = None

        for case in stmt.cases:
            if not case.exprs:
                default_case = case
                continue
            body_jumps: list[int] = []
            for ce in case.exprs:
                self.emit(Op.LOAD_LOCAL, tmp)
                ct = self.compile_expr(ce)
                if val_t.is_ref_str() and ct.is_ref_str():
                    self.emit(Op.STR_EQ)
                elif val_t.kind == TypeKind.F64:
                    self.emit(Op.FEQ)
                else:
                    self.emit(Op.EQ)
                skip = self.emit(Op.JMP_IF_FALSE, 0)
                body_jumps.append(self.emit(Op.JMP, 0))
                self.code[skip].arg0 = len(self.code)
            next_case_jmp = self.emit(Op.JMP, 0)

            body_pc = len(self.code)
            for bj in body_jumps:
                self.code[bj].arg0 = body_pc
            self.push_scope()
            for s in case.body:
                self.compile_stmt(s)
            self.pop_scope()
            if self._is_fallthrough_reachable():
                end_jumps.append(self.emit(Op.JMP, 0))
            self.code[next_case_jmp].arg0 = len(self.code)

        if default_case is not None:
            self.push_scope()
            for s in default_case.body:
                self.compile_stmt(s)
            self.pop_scope()

        self.break_stack.pop()
        end_pc = len(self.code)
        for ej in end_jumps:
            self.code[ej].arg0 = end_pc
        for bj in switch_ctx.break_jumps:
            self.code[bj].arg0 = end_pc

    def _compile_try_finally(self, stmt: TryFinallyStmt) -> None:
        self.finally_stack.append(stmt.finally_body)
        self.push_scope()
        for s in stmt.try_body:
            self.compile_stmt(s)
        self.pop_scope()
        self.finally_stack.pop()

        # Normal fallthrough execution of finally block (skip if try body always exits)
        if self._is_fallthrough_reachable():
            self.push_scope()
            for s in stmt.finally_body:
                self.compile_stmt(s)
            self.pop_scope()

    def _compile_break(self, stmt: BreakStmt) -> None:
        if not self.break_stack:
            raise CompileError(f"Line {stmt.line}: break outside loop or switch")
        ctx = self.break_stack[-1]
        self._emit_finally_blocks(ctx.finally_depth)
        self._emit_resets_above_depth(ctx.scope_depth)
        ctx.break_jumps.append(self.emit(Op.JMP, 0))

    def _compile_continue(self, stmt: ContinueStmt) -> None:
        loop_ctx = next((c for c in reversed(self.break_stack) if c.is_loop), None)
        if loop_ctx is None:
            raise CompileError(f"Line {stmt.line}: continue outside loop")
        self._emit_finally_blocks(loop_ctx.finally_depth)
        self._emit_resets_above_depth(loop_ctx.scope_depth)
        loop_ctx.continue_jumps.append(self.emit(Op.JMP, 0))

    def compile_expr(
        self,
        expr: Expr,
        target_region: Optional[int] = None,
        avoid_regions: Optional[set[int]] = None,
    ) -> ValueType:
        if isinstance(expr, IntLit):
            self.emit(Op.PUSH_I64, expr.value)
            return ValueType.i64()

        if isinstance(expr, FloatLit):
            self.emit(Op.PUSH_F64, f64_to_bits(expr.value))
            return ValueType.f64()

        if isinstance(expr, BoolLit):
            self.emit(Op.PUSH_BOOL, 1 if expr.value else 0)
            return ValueType.boolean()

        if isinstance(expr, StrLit):
            pidx = self.parent.intern_string(expr.value)
            self.emit(Op.PUSH_STR_LIT, pidx)
            return ValueType.ref_str(-1)

        if isinstance(expr, ThisExpr):
            if not self.item.is_instance:
                raise CompileError(f"Line {expr.line}: 'this' used in static context")
            var = self.scopes[0]["this"]
            self.emit(Op.LOAD_LOCAL, var.local_idx)
            return var.vtype

        if isinstance(expr, IdentExpr):
            var = self.lookup_optional(expr.name)
            if var is not None:
                self.emit(Op.LOAD_LOCAL, var.local_idx)
                return var.vtype
            tf = self._this_field_index(expr.name)
            if tf is not None:
                this_var, st_def, fidx = tf
                fdef = st_def.fields[fidx]
                self.emit(Op.LOAD_LOCAL, this_var.local_idx)
                if fdef.vtype.kind == TypeKind.STRUCT:
                    self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                    return ValueType.ref_struct(this_var.region, fdef.vtype.struct_idx)
                self.emit(Op.GET_FIELD, fidx, fdef.offset)
                return fdef.vtype
            raise CompileError(f"Line {expr.line}: undefined variable '{expr.name}'")

        if isinstance(expr, UnaryExpr):
            vt = self.compile_expr(expr.operand, avoid_regions=avoid_regions)
            if expr.op == "-":
                if vt.kind == TypeKind.F64:
                    self.emit(Op.FNEG)
                    return ValueType.f64()
                self.emit(Op.NEG)
                return ValueType.i64()
            if expr.op == "!":
                self.emit(Op.NOT)
                return ValueType.boolean()
            raise CompileError(f"Line {expr.line}: unsupported unary op '{expr.op}'")

        if isinstance(expr, CastExpr):
            vt = self.compile_expr(expr.operand, avoid_regions=avoid_regions)
            if expr.target_type == "double":
                if vt.kind == TypeKind.I64:
                    self.emit(Op.I64_TO_F64)
                return ValueType.f64()
            if expr.target_type in ("long", "int"):
                if vt.kind == TypeKind.F64:
                    self.emit(Op.F64_TO_I64)
                return ValueType.i64()
            raise CompileError(f"Line {expr.line}: unsupported cast to '{expr.target_type}'")

        if isinstance(expr, BinaryExpr):
            if expr.op == "&&":
                self.compile_expr(expr.left, avoid_regions=avoid_regions)
                self.emit(Op.DUP)
                jmp_end = self.emit(Op.JMP_IF_FALSE, 0)
                self.emit(Op.POP)
                self.compile_expr(expr.right, avoid_regions=avoid_regions)
                self.code[jmp_end].arg0 = len(self.code)
                return ValueType.boolean()
            if expr.op == "||":
                self.compile_expr(expr.left, avoid_regions=avoid_regions)
                self.emit(Op.DUP)
                self.emit(Op.NOT)
                jmp_end = self.emit(Op.JMP_IF_FALSE, 0)
                self.emit(Op.POP)
                self.compile_expr(expr.right, avoid_regions=avoid_regions)
                self.code[jmp_end].arg0 = len(self.code)
                return ValueType.boolean()

            lt = self.compile_expr(expr.left, avoid_regions=avoid_regions)
            rt = self.compile_expr(expr.right, avoid_regions=avoid_regions)
            if lt.is_ref_str() and rt.is_ref_str():
                if expr.op == "+":
                    use_target = (
                        target_region is not None
                        and target_region not in self.open_vec_regions
                        and target_region not in (avoid_regions or set())
                    )
                    r = target_region if use_target else self.pick_free_scratch_region(expr.line, avoid=avoid_regions)
                    self.ensure_marked_in_current_scope(r)
                    self.emit(Op.STR_CONCAT, r)
                    return ValueType.ref_str(r)
                if expr.op == "==":
                    self.emit(Op.STR_EQ)
                    return ValueType.boolean()
                if expr.op == "!=":
                    self.emit(Op.STR_EQ)
                    self.emit(Op.NOT)
                    return ValueType.boolean()
                raise CompileError(f"Line {expr.line}: unsupported String op '{expr.op}'")

            if lt.kind == TypeKind.F64 and rt.kind == TypeKind.F64:
                fop_map = {
                    "+": (Op.FADD, ValueType.f64()),
                    "-": (Op.FSUB, ValueType.f64()),
                    "*": (Op.FMUL, ValueType.f64()),
                    "/": (Op.FDIV, ValueType.f64()),
                    "==": (Op.FEQ, ValueType.boolean()),
                    "!=": (Op.FNEQ, ValueType.boolean()),
                    "<": (Op.FLT, ValueType.boolean()),
                    "<=": (Op.FLE, ValueType.boolean()),
                    ">": (Op.FGT, ValueType.boolean()),
                    ">=": (Op.FGE, ValueType.boolean()),
                }
                op, res_t = fop_map[expr.op]
                self.emit(op)
                return res_t

            op_map = {
                "+": (Op.ADD, ValueType.i64()),
                "-": (Op.SUB, ValueType.i64()),
                "*": (Op.MUL, ValueType.i64()),
                "/": (Op.DIV, ValueType.i64()),
                "%": (Op.MOD, ValueType.i64()),
                "==": (Op.EQ, ValueType.boolean()),
                "!=": (Op.NEQ, ValueType.boolean()),
                "<": (Op.LT, ValueType.boolean()),
                "<=": (Op.LE, ValueType.boolean()),
                ">": (Op.GT, ValueType.boolean()),
                ">=": (Op.GE, ValueType.boolean()),
            }
            op, res_t = op_map[expr.op]
            self.emit(op)
            return res_t

        if isinstance(expr, NewExpr):
            return self._compile_new(expr, target_region=target_region, avoid_regions=avoid_regions)

        if isinstance(expr, FieldExpr):
            obj_t = self.compile_expr(expr.target, avoid_regions=avoid_regions)
            if not obj_t.is_ref_struct():
                raise CompileError(f"Line {expr.line}: field access requires value class ref, got {obj_t}")
            st_def = self.parent.structs[obj_t.struct_idx]
            fidx = st_def.field_index(expr.field)
            fdef = st_def.fields[fidx]
            if fdef.vtype.kind == TypeKind.STRUCT:
                self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                return ValueType.ref_struct(obj_t.region, fdef.vtype.struct_idx)
            self.emit(Op.GET_FIELD, fidx, fdef.offset)
            return fdef.vtype

        if isinstance(expr, MethodCallExpr):
            return self._compile_method_call(expr, target_region=target_region, avoid_regions=avoid_regions)

        if isinstance(expr, CallExpr):
            return self._compile_call(expr, target_region=target_region, avoid_regions=avoid_regions)

        raise CompileError(f"Line {expr.line}: unsupported expression")

    def _compile_new(
        self,
        expr: NewExpr,
        target_region: Optional[int] = None,
        avoid_regions: Optional[set[int]] = None,
    ) -> ValueType:
        avoid = set(avoid_regions or set())

        # `new HashMap<>()` or `new HashMap<>(cap)`
        if expr.typ.is_map:
            cap = 64
            if len(expr.args) == 1 and isinstance(expr.args[0], IntLit):
                cap = expr.args[0].value
            elif len(expr.args) > 1:
                raise CompileError(f"Line {expr.line}: HashMap constructor accepts at most 1 capacity argument")
            if target_region is not None and target_region not in self.open_vec_regions and target_region not in avoid:
                r = target_region
            else:
                r = self.pick_free_scratch_region(expr.line, avoid=avoid)
                self.ensure_marked_in_current_scope(r)
            self.emit(Op.MAP_NEW, r, cap)
            return ValueType.ref_map_i64(r)

        # `new ClassName(args...)`
        cname = expr.typ.name
        if cname not in self.parent.struct_map:
            raise CompileError(f"Line {expr.line}: unknown value class '{cname}'")
        sidx = self.parent.struct_map[cname]
        st_def = self.parent.structs[sidx]

        if target_region is not None and target_region not in self.open_vec_regions and target_region not in avoid:
            r = target_region
        else:
            r = self.pick_free_scratch_region(expr.line, avoid=avoid)
            self.ensure_marked_in_current_scope(r)

        self.emit(Op.ALLOC_STRUCT, r, sidx)
        obj_vt = ValueType.ref_struct(r, sidx)

        ctor_key = (cname, len(expr.args))
        if ctor_key in self.parent.constructors:
            ctor_sig = self.parent.func_sigs[self.parent.constructors[ctor_key]]
            obj_loc = self.alloc_local(obj_vt)
            self.emit(Op.STORE_LOCAL, obj_loc)

            # Evaluate constructor arguments in a temporary scope avoiding `r` so temporary nested
            # objects are immediately RESET after the constructor copies them inline!
            self.push_scope()
            self.emit(Op.LOAD_LOCAL, obj_loc)
            arg_types = [obj_vt]
            child_avoid = avoid | {r}
            for aexpr, expected_pt in zip(expr.args, ctor_sig.param_types[1:]):
                at = self.compile_expr(aexpr, avoid_regions=child_avoid)
                at = self._pack_to_union_if_needed(at, expected_pt, expr.line, avoid=child_avoid)
                arg_types.append(at)
            self._emit_invoke(ctor_sig, arg_types, expr.line, target_region=None)
            self.pop_scope()

            self.emit(Op.LOAD_LOCAL, obj_loc)
            return obj_vt

        # Zero-arg default constructor (already zeroed by ALLOC_STRUCT)
        if len(expr.args) == 0:
            return obj_vt

        # Implicit positional all-fields initializer if no explicit constructor was declared
        if len(expr.args) == len(st_def.fields):
            for fidx, (fdef, fexpr) in enumerate(zip(st_def.fields, expr.args)):
                self.emit(Op.DUP)
                if fdef.vtype.kind == TypeKind.STRUCT:
                    self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                    tmp_r = self.pick_free_scratch_region(expr.line, avoid=avoid | {r})
                    self.emit(Op.MARK, tmp_r)
                    self.region_mark_depth[tmp_r] += 1
                    self.compile_expr(fexpr, target_region=tmp_r, avoid_regions=avoid | {r})
                    self.emit(Op.COPY_STRUCT, fdef.vtype.struct_idx)
                    self.emit(Op.RESET, tmp_r)
                    self.region_mark_depth[tmp_r] -= 1
                else:
                    self.compile_expr(fexpr, avoid_regions=avoid | {r})
                    self.emit(Op.SET_FIELD, fidx, fdef.offset)
            return obj_vt

        raise CompileError(f"Line {expr.line}: no matching constructor {cname} with {len(expr.args)} args")

    def _emit_invoke(
        self,
        callee: FuncSig,
        arg_types: list[ValueType],
        line: int,
        target_region: Optional[int],
        avoid_regions: Optional[set[int]] = None,
    ) -> ValueType:
        avoid = set(avoid_regions or set())
        rmap: list[int] = [0] * callee.num_regions
        used_regions: set[int] = set()
        for at, expected_pt in zip(arg_types, callee.param_types):
            if expected_pt.is_ref() and expected_pt.region >= 0:
                if at.region >= 0:
                    rmap[expected_pt.region] = at.region
                    used_regions.add(at.region)
                else:
                    free_r = self.pick_free_scratch_region(line, avoid=avoid)
                    rmap[expected_pt.region] = free_r
                    used_regions.add(free_r)

        out_caller_r = -1
        if callee.out_region >= 0:
            if target_region is not None and target_region not in self.open_vec_regions and target_region not in avoid:
                out_caller_r = target_region
            else:
                out_caller_r = self.pick_free_scratch_region(line, avoid=used_regions | avoid)
                self.ensure_marked_in_current_scope(out_caller_r)
            rmap[callee.out_region] = out_caller_r
            used_regions.add(out_caller_r)

        # Callee scratch regions MUST come from caller's scratch pool (never parameter regions that may hold open vecs)
        free_pool = [
            r for r in self.sig.scratch_regions
            if r not in self.open_vec_regions and r != out_caller_r and r not in avoid
        ]
        if not free_pool:
            free_pool = [r for r in self.sig.scratch_regions if r not in self.open_vec_regions and r != out_caller_r]
        if not free_pool:
            raise CompileError(f"Line {line}: no free Data Stack for callee '{callee.name}' scratch space")
        for i, cr in enumerate(callee.scratch_regions):
            rmap[cr] = free_pool[i % len(free_pool)]

        self.emit(Op.INVOKE, callee.index, 0, tuple(rmap))
        if not callee.return_types:
            return ValueType.void()
        rt = callee.return_types[0]
        if rt.is_ref() and rt.region >= 0:
            return rt.with_region(out_caller_r)
        return rt

    def _compile_call(
        self,
        expr: CallExpr,
        target_region: Optional[int] = None,
        avoid_regions: Optional[set[int]] = None,
    ) -> ValueType:
        # Check same-class instance method call `foo(...)` -> `this.foo(...)`
        if self.item.is_instance and self.item.owner_class is not None:
            key = (self.item.owner_class, expr.callee)
            if key in self.parent.methods:
                return self._compile_method_call(
                    MethodCallExpr(ThisExpr(expr.line), expr.callee, expr.args, expr.line),
                    target_region=target_region,
                    avoid_regions=avoid_regions,
                )

        # Check static method in same class first, then unqualified static methods
        mangled: Optional[str] = None
        if self.item.owner_class is not None and (self.item.owner_class, expr.callee) in self.parent.static_methods:
            mangled = self.parent.static_methods[(self.item.owner_class, expr.callee)]
        elif expr.callee in self.parent.unqualified_funcs:
            mangled = self.parent.unqualified_funcs[expr.callee]

        if mangled is None or mangled not in self.parent.func_sigs:
            raise CompileError(f"Line {expr.line}: undefined method '{expr.callee}'")

        callee = self.parent.func_sigs[mangled]
        if len(expr.args) != len(callee.param_types):
            raise CompileError(
                f"Line {expr.line}: {expr.callee} expects {len(callee.param_types)} args, got {len(expr.args)}"
            )
        arg_types: list[ValueType] = []
        for arg_expr, expected_pt in zip(expr.args, callee.param_types):
            at = self.compile_expr(arg_expr, avoid_regions=avoid_regions)
            at = self._pack_to_union_if_needed(at, expected_pt, expr.line, avoid=avoid_regions)
            arg_types.append(at)
        return self._emit_invoke(callee, arg_types, expr.line, target_region, avoid_regions=avoid_regions)

    def _compile_method_call(
        self,
        expr: MethodCallExpr,
        target_region: Optional[int] = None,
        avoid_regions: Optional[set[int]] = None,
    ) -> ValueType:
        # Built-in: `System.out.println(x)`
        if (
            isinstance(expr.target, FieldExpr)
            and isinstance(expr.target.target, IdentExpr)
            and expr.target.target.name == "System"
            and expr.target.field == "out"
            and expr.method == "println"
        ):
            if len(expr.args) != 1:
                raise CompileError(f"Line {expr.line}: System.out.println expects 1 argument")
            vt = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
            if vt.kind == TypeKind.I64:
                self.emit(Op.PRINT_I64)
            elif vt.kind == TypeKind.F64:
                self.emit(Op.PRINT_F64)
            elif vt.kind == TypeKind.BOOL:
                self.emit(Op.PRINT_BOOL)
            elif vt.is_ref_str():
                self.emit(Op.PRINT_STR)
            elif vt.is_ref() and vt.elem_kind == TypeKind.I64:
                self.emit(Op.PRINT_VEC_I64)
            else:
                raise CompileError(f"Line {expr.line}: System.out.println does not support {vt}")
            return ValueType.void()

        # Static class method call: `ClassName.method(args...)`
        if (
            isinstance(expr.target, IdentExpr)
            and self.lookup_optional(expr.target.name) is None
            and (expr.target.name, expr.method) in self.parent.static_methods
        ):
            mangled = self.parent.static_methods[(expr.target.name, expr.method)]
            callee = self.parent.func_sigs[mangled]
            if len(expr.args) != len(callee.param_types):
                raise CompileError(
                    f"Line {expr.line}: {expr.target.name}.{expr.method} expects {len(callee.param_types)} args, got {len(expr.args)}"
                )
            arg_types: list[ValueType] = []
            for arg_expr, expected_pt in zip(expr.args, callee.param_types):
                at = self.compile_expr(arg_expr, avoid_regions=avoid_regions)
                at = self._pack_to_union_if_needed(at, expected_pt, expr.line, avoid=avoid_regions)
                arg_types.append(at)
            return self._emit_invoke(callee, arg_types, expr.line, target_region, avoid_regions=avoid_regions)

        # Special zero-GC growable list `.add(val)` on an open Data Stack tip
        if expr.method == "add" and isinstance(expr.target, IdentExpr):
            var = self.lookup_optional(expr.target.name)
            if var is not None and var.vtype.is_ref_vec():
                if len(expr.args) != 1:
                    raise CompileError(f"Line {expr.line}: add() expects 1 argument")
                if not var.is_open_vec:
                    raise CompileError(
                        f"Line {expr.line}: cannot add to '{var.name}'—ArrayList does not own an open Data Stack tip"
                    )
                arg = expr.args[0]
                if var.vec_elem_kind == int(TypeKind.I64):
                    vt = self.compile_expr(arg, avoid_regions=avoid_regions)
                    if vt.kind != TypeKind.I64:
                        raise CompileError(f"Line {expr.line}: ArrayList<Long>.add expects long/int")
                    self.emit(Op.VEC_PUSH_I64, var.region)
                elif var.vec_elem_kind == int(TypeKind.F64):
                    vt = self.compile_expr(arg, avoid_regions=avoid_regions)
                    if vt.kind != TypeKind.F64:
                        raise CompileError(f"Line {expr.line}: ArrayList<Double>.add expects double")
                    self.emit(Op.VEC_PUSH_F64, var.region)
                else:
                    tmp_r = self.pick_free_scratch_region(expr.line, avoid=(avoid_regions or set()) | {var.region})
                    self.emit(Op.MARK, tmp_r)
                    self.region_mark_depth[tmp_r] += 1
                    vt = self.compile_expr(arg, target_region=tmp_r, avoid_regions=(avoid_regions or set()) | {var.region})
                    if not vt.is_ref_struct() or vt.struct_idx != var.vec_struct_idx:
                        raise CompileError(f"Line {expr.line}: ArrayList.add element type mismatch")
                    self.emit(Op.VEC_PUSH_STRUCT, var.region, var.vec_struct_idx)
                    self.emit(Op.RESET, tmp_r)
                    self.region_mark_depth[tmp_r] -= 1
                return ValueType.void()

        recv_t = self.compile_expr(expr.target, avoid_regions=avoid_regions)

        # ArrayList / List methods: size(), get(i), set(i, v)
        if recv_t.is_ref_vec():
            if expr.method == "size":
                if expr.args:
                    raise CompileError(f"Line {expr.line}: size() takes 0 arguments")
                self.emit(Op.VEC_LEN)
                return ValueType.i64()
            if expr.method == "get":
                if len(expr.args) != 1:
                    raise CompileError(f"Line {expr.line}: get() takes 1 argument")
                idx_t = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                if idx_t.kind != TypeKind.I64:
                    raise CompileError(f"Line {expr.line}: list index must be int/long")
                if recv_t.elem_kind == TypeKind.I64:
                    self.emit(Op.VEC_GET_I64)
                    return ValueType.i64()
                if recv_t.elem_kind == TypeKind.F64:
                    self.emit(Op.VEC_GET_F64)
                    return ValueType.f64()
                self.emit(Op.VEC_GET_ELEM_REF, recv_t.struct_idx)
                return ValueType.ref_struct(recv_t.region, recv_t.struct_idx)
            if expr.method == "set":
                if len(expr.args) != 2:
                    raise CompileError(f"Line {expr.line}: set() takes 2 arguments")
                idx_t = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                if idx_t.kind != TypeKind.I64:
                    raise CompileError(f"Line {expr.line}: list index must be int/long")
                if recv_t.elem_kind == TypeKind.I64:
                    vt = self.compile_expr(expr.args[1], avoid_regions=avoid_regions)
                    if vt.kind != TypeKind.I64:
                        raise CompileError(f"Line {expr.line}: set() value must be long/int")
                    self.emit(Op.VEC_SET_I64)
                    return ValueType.void()
                if recv_t.elem_kind == TypeKind.F64:
                    vt = self.compile_expr(expr.args[1], avoid_regions=avoid_regions)
                    if vt.kind != TypeKind.F64:
                        raise CompileError(f"Line {expr.line}: set() value must be double")
                    self.emit(Op.VEC_SET_F64)
                    return ValueType.void()
                self.emit(Op.VEC_GET_ELEM_REF, recv_t.struct_idx)
                tmp_r = self.pick_free_scratch_region(expr.line, avoid=(avoid_regions or set()) | {recv_t.region})
                self.emit(Op.MARK, tmp_r)
                self.region_mark_depth[tmp_r] += 1
                vt = self.compile_expr(expr.args[1], target_region=tmp_r, avoid_regions=(avoid_regions or set()) | {recv_t.region})
                if not vt.is_ref_struct() or vt.struct_idx != recv_t.struct_idx:
                    raise CompileError(f"Line {expr.line}: set() element type mismatch")
                self.emit(Op.COPY_STRUCT, recv_t.struct_idx)
                self.emit(Op.RESET, tmp_r)
                self.region_mark_depth[tmp_r] -= 1
                return ValueType.void()
            if expr.method == "add":
                raise CompileError(f"Line {expr.line}: cannot add to non-owning ArrayList expression")
            raise CompileError(f"Line {expr.line}: unsupported ArrayList method '{expr.method}'")

        # String methods: length(), equals(other)
        if recv_t.is_ref_str():
            if expr.method == "length":
                if expr.args:
                    raise CompileError(f"Line {expr.line}: String.length() takes 0 arguments")
                self.emit(Op.STR_LEN)
                return ValueType.i64()
            if expr.method == "equals":
                if len(expr.args) != 1:
                    raise CompileError(f"Line {expr.line}: String.equals() takes 1 argument")
                ot = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                if not ot.is_ref_str():
                    raise CompileError(f"Line {expr.line}: String.equals() requires a String argument")
                self.emit(Op.STR_EQ)
                return ValueType.boolean()
            raise CompileError(f"Line {expr.line}: unsupported String method '{expr.method}'")

        # HashMap / Map methods: put(k, v), get(k), size(), remove(k)
        if recv_t.is_ref_map():
            if expr.method == "put":
                if len(expr.args) != 2:
                    raise CompileError(f"Line {expr.line}: HashMap.put() takes 2 arguments")
                kt = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                vt = self.compile_expr(expr.args[1], avoid_regions=avoid_regions)
                if kt.kind != TypeKind.I64 or vt.kind != TypeKind.I64:
                    raise CompileError(f"Line {expr.line}: HashMap<Long, Long>.put expects (long, long)")
                self.emit(Op.MAP_SET)
                return ValueType.void()
            if expr.method == "get":
                if len(expr.args) != 1:
                    raise CompileError(f"Line {expr.line}: HashMap.get() takes 1 argument")
                kt = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                if kt.kind != TypeKind.I64:
                    raise CompileError(f"Line {expr.line}: HashMap<Long, Long>.get expects long key")
                self.emit(Op.MAP_GET)
                return ValueType.i64()
            if expr.method == "size":
                if expr.args:
                    raise CompileError(f"Line {expr.line}: HashMap.size() takes 0 arguments")
                self.emit(Op.MAP_LEN)
                return ValueType.i64()
            if expr.method == "remove":
                if len(expr.args) != 1:
                    raise CompileError(f"Line {expr.line}: HashMap.remove() takes 1 argument")
                kt = self.compile_expr(expr.args[0], avoid_regions=avoid_regions)
                if kt.kind != TypeKind.I64:
                    raise CompileError(f"Line {expr.line}: HashMap<Long, Long>.remove expects long key")
                self.emit(Op.MAP_DELETE)
                return ValueType.void()
            raise CompileError(f"Line {expr.line}: unsupported HashMap method '{expr.method}'")

        # Direct value class method call (and record accessor `rec.field()`)
        if recv_t.is_ref_struct():
            sname = self.parent.structs[recv_t.struct_idx].name
            key = (sname, expr.method)
            if key in self.parent.methods:
                callee = self.parent.func_sigs[self.parent.methods[key]]
                if len(expr.args) != len(callee.param_types) - 1:
                    raise CompileError(
                        f"Line {expr.line}: {sname}.{expr.method} expects {len(callee.param_types) - 1} args, got {len(expr.args)}"
                    )
                arg_types = [recv_t]
                for arg_expr, expected_pt in zip(expr.args, callee.param_types[1:]):
                    at = self.compile_expr(arg_expr, avoid_regions=avoid_regions)
                    at = self._pack_to_union_if_needed(at, expected_pt, expr.line, avoid=avoid_regions)
                    arg_types.append(at)
                return self._emit_invoke(callee, arg_types, expr.line, target_region, avoid_regions=avoid_regions)

            # Record component accessor: `p.x()` -> field read
            cd = self.parent.class_decls.get(sname)
            if cd is not None and cd.is_record and not expr.args:
                st_def = self.parent.structs[recv_t.struct_idx]
                for fidx, fdef in enumerate(st_def.fields):
                    if fdef.name == expr.method:
                        if fdef.vtype.kind == TypeKind.STRUCT:
                            self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                            return ValueType.ref_struct(recv_t.region, fdef.vtype.struct_idx)
                        self.emit(Op.GET_FIELD, fidx, fdef.offset)
                        return fdef.vtype

            raise CompileError(f"Line {expr.line}: class '{sname}' has no method '{expr.method}'")

        # Closed interface dispatch via inline tagged union
        if recv_t.is_ref_union():
            udef = self.parent.unions[recv_t.struct_idx]
            if not udef.impl_structs:
                raise CompileError(f"Line {expr.line}: interface '{udef.name}' has no implementing classes")

            u_loc = self.alloc_local(recv_t)
            self.emit(Op.STORE_LOCAL, u_loc)

            arg_locs: list[tuple[int, ValueType]] = []
            for aexpr in expr.args:
                at = self.compile_expr(aexpr, avoid_regions=avoid_regions)
                aloc = self.alloc_local(at)
                self.emit(Op.STORE_LOCAL, aloc)
                arg_locs.append((aloc, at))

            end_jumps: list[int] = []
            res_t = ValueType.void()

            for tag, sidx in enumerate(udef.impl_structs):
                sname = self.parent.structs[sidx].name
                callee = self.parent.func_sigs[self.parent.methods[(sname, expr.method)]]
                is_last = tag == len(udef.impl_structs) - 1
                skip_jmp = -1
                if not is_last:
                    self.emit(Op.LOAD_LOCAL, u_loc)
                    self.emit(Op.UNION_TAG)
                    self.emit(Op.PUSH_I64, tag)
                    self.emit(Op.EQ)
                    skip_jmp = self.emit(Op.JMP_IF_FALSE, 0)

                self.emit(Op.LOAD_LOCAL, u_loc)
                self.emit(Op.UNION_UNPACK, sidx)
                call_arg_types = [ValueType.ref_struct(recv_t.region, sidx)]
                for aloc, at in arg_locs:
                    self.emit(Op.LOAD_LOCAL, aloc)
                    call_arg_types.append(at)
                res_t = self._emit_invoke(callee, call_arg_types, expr.line, target_region, avoid_regions=avoid_regions)
                if not is_last:
                    end_jumps.append(self.emit(Op.JMP, 0))
                    self.code[skip_jmp].arg0 = len(self.code)

            end_pc = len(self.code)
            for ej in end_jumps:
                self.code[ej].arg0 = end_pc
            return res_t

        raise CompileError(f"Line {expr.line}: cannot call method '{expr.method}' on {recv_t}")


def compile_java(src: str) -> Module:
    """Compile Java-subset source code into a verified zero-GC GVM Module."""
    return JavaToGVMCompiler().compile(src)
