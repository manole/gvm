"""Go-subset compiler (v0.2) targeting the zero-GC GVM bytecode architecture.

Supports:
- Primitives: int / int64, float64, bool, string
- Inline structs & nested inline structs (zero internal pointers)
- Methods (value & pointer receivers)
- Closed interfaces compiled to fixed-size inline tagged unions
- Slices ([]int64, []float64, []Struct) with multi-stack coloring & caller-owned r_out
- Flat inline hash maps: make(map[int64]int64[, cap]), m[k]=v, m[k], len(m), delete(m, k)
- Multiple return values & blank identifier `_`
- Control flow: if/else, for (C-style, while, infinite, for-range), switch/case/default, break, continue, defer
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
    "package", "type", "struct", "interface", "func", "var", "return",
    "if", "else", "for", "range", "switch", "case", "default",
    "break", "continue", "defer", "map", "make", "delete",
    "true", "false",
}

MULTI_OPS = {"==", "!=", "<=", ">=", "&&", "||", ":=", "++", "--", "+=", "-="}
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
        if ch == "/" and i + 1 < n and src[i + 1] == "/":
            while i < n and src[i] != "\n":
                i += 1
            continue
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
        if ch.isdigit():
            start = i
            while i < n and src[i].isdigit():
                i += 1
            if i + 1 < n and src[i] == "." and src[i + 1].isdigit():
                i += 1
                while i < n and src[i].isdigit():
                    i += 1
                tokens.append(Token("FLOAT", src[start:i], line))
            else:
                tokens.append(Token("INT", src[start:i], line))
            continue
        if ch.isalpha() or ch == "_":
            start = i
            while i < n and (src[i].isalnum() or src[i] == "_"):
                i += 1
            word = src[start:i]
            kind = word if word in KEYWORDS else "IDENT"
            tokens.append(Token(kind, word, line))
            continue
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
    is_slice: bool = False
    is_ptr: bool = False
    is_map: bool = False
    map_key: Optional["TypeAst"] = None
    map_val: Optional["TypeAst"] = None


@dataclass
class StructDecl:
    name: str
    fields: list[tuple[str, TypeAst]]
    line: int


@dataclass
class InterfaceMethodAst:
    name: str
    params: list["ParamAst"]
    ret_types: list[TypeAst]


@dataclass
class InterfaceDecl:
    name: str
    methods: list[InterfaceMethodAst]
    line: int


@dataclass
class ParamAst:
    name: str
    typ: TypeAst


@dataclass
class FuncDecl:
    name: str
    recv: Optional[ParamAst]
    params: list[ParamAst]
    ret_types: list[TypeAst]
    body: list["Stmt"]
    line: int


class Stmt:
    line: int


@dataclass
class VarDeclStmt(Stmt):
    names: list[str]
    typ: Optional[TypeAst]
    init: Optional["Expr"]
    line: int


@dataclass
class AssignStmt(Stmt):
    targets: list["Expr"]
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
    values: list["Expr"]
    line: int


@dataclass
class IfStmt(Stmt):
    cond: "Expr"
    then_body: list[Stmt]
    else_body: list[Stmt]
    line: int


@dataclass
class ForStmt(Stmt):
    init: Optional[Stmt]
    cond: Optional["Expr"]
    post: Optional[Stmt]
    body: list[Stmt]
    line: int


@dataclass
class ForRangeStmt(Stmt):
    key_name: str
    val_name: Optional[str]
    iterable: "Expr"
    body: list[Stmt]
    line: int


@dataclass
class SwitchCase:
    exprs: list["Expr"]  # Empty list = default
    body: list[Stmt]


@dataclass
class SwitchStmt(Stmt):
    expr: "Expr"
    cases: list[SwitchCase]
    line: int


@dataclass
class BreakStmt(Stmt):
    line: int


@dataclass
class ContinueStmt(Stmt):
    line: int


@dataclass
class DeferStmt(Stmt):
    call: "Expr"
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
class UnaryExpr(Expr):
    op: str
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
class MakeMapExpr(Expr):
    key_type: TypeAst
    val_type: TypeAst
    capacity: int
    line: int


@dataclass
class IndexExpr(Expr):
    target: Expr
    index: Expr
    line: int


@dataclass
class FieldExpr(Expr):
    target: Expr
    field: str
    line: int


@dataclass
class StructLitExpr(Expr):
    struct_name: str
    fields: list[tuple[str, Expr]]
    is_addr: bool
    line: int


# ===========================================================================
# 3. Parser
# ===========================================================================

class Parser:
    def __init__(self, tokens: list[Token]) -> None:
        self.tokens = tokens
        self.pos = 0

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

    def parse_program(self) -> tuple[list[StructDecl], list[InterfaceDecl], list[FuncDecl]]:
        if self.cur().kind == "package":
            self.eat("package")
            self.eat("IDENT")
            self.match(";")
        structs: list[StructDecl] = []
        ifaces: list[InterfaceDecl] = []
        funcs: list[FuncDecl] = []
        while self.cur().kind != "EOF":
            if self.cur().kind == "type":
                decl = self.parse_type_decl()
                if isinstance(decl, StructDecl):
                    structs.append(decl)
                else:
                    ifaces.append(decl)
            elif self.cur().kind == "func":
                funcs.append(self.parse_func_decl())
            elif self.cur().kind == ";":
                self.pos += 1
            else:
                raise CompileError(f"Line {self.cur().line}: unexpected top-level token '{self.cur().value}'")
        return structs, ifaces, funcs

    def parse_type(self) -> TypeAst:
        if self.match("map"):
            self.eat("[")
            kt = self.parse_type()
            self.eat("]")
            vt = self.parse_type()
            return TypeAst(name="map", is_map=True, map_key=kt, map_val=vt)
        if self.match("["):
            self.eat("]")
            base = self.eat("IDENT").value
            return TypeAst(name=base, is_slice=True)
        if self.match("*"):
            base = self.eat("IDENT").value
            return TypeAst(name=base, is_ptr=True)
        base = self.eat("IDENT").value
        return TypeAst(name=base)

    def parse_type_decl(self) -> StructDecl | InterfaceDecl:
        tok = self.eat("type")
        name = self.eat("IDENT").value
        if self.match("struct"):
            self.eat("{")
            fields: list[tuple[str, TypeAst]] = []
            while self.cur().kind != "}":
                fname = self.eat("IDENT").value
                ftyp = self.parse_type()
                self.match(";")
                fields.append((fname, ftyp))
            self.eat("}")
            return StructDecl(name=name, fields=fields, line=tok.line)
        if self.match("interface"):
            self.eat("{")
            methods: list[InterfaceMethodAst] = []
            while self.cur().kind != "}":
                mname = self.eat("IDENT").value
                self.eat("(")
                params: list[ParamAst] = []
                while self.cur().kind != ")":
                    pname = self.eat("IDENT").value
                    ptyp = self.parse_type()
                    params.append(ParamAst(pname, ptyp))
                    if not self.match(","):
                        break
                self.eat(")")
                rets = self._parse_ret_types(stop_tokens=("}", ";", "\n"))
                self.match(";")
                methods.append(InterfaceMethodAst(mname, params, rets))
            self.eat("}")
            return InterfaceDecl(name=name, methods=methods, line=tok.line)
        raise CompileError(f"Line {tok.line}: expected 'struct' or 'interface' after type {name}")

    def _parse_ret_types(self, stop_tokens: tuple[str, ...] = ("{",)) -> list[TypeAst]:
        if self.cur().kind in stop_tokens or self.cur().kind == "EOF":
            return []
        if self.match("("):
            rets: list[TypeAst] = []
            while self.cur().kind != ")":
                rets.append(self.parse_type())
                if not self.match(","):
                    break
            self.eat(")")
            return rets
        # In interface blocks, another method starts with IDENT followed by '('
        if self.cur().kind == "IDENT" and self.peek().kind == "(":
            return []
        return [self.parse_type()]

    def parse_func_decl(self) -> FuncDecl:
        tok = self.eat("func")
        recv: Optional[ParamAst] = None
        if self.match("("):
            rname = self.eat("IDENT").value
            rtyp = self.parse_type()
            self.eat(")")
            recv = ParamAst(rname, rtyp)
        name = self.eat("IDENT").value
        self.eat("(")
        params: list[ParamAst] = []
        while self.cur().kind != ")":
            pname = self.eat("IDENT").value
            ptyp = self.parse_type()
            params.append(ParamAst(pname, ptyp))
            if not self.match(","):
                break
        self.eat(")")
        ret_types = self._parse_ret_types(stop_tokens=("{",))
        body = self.parse_block()
        return FuncDecl(name=name, recv=recv, params=params, ret_types=ret_types, body=body, line=tok.line)

    def parse_block(self) -> list[Stmt]:
        self.eat("{")
        stmts: list[Stmt] = []
        while self.cur().kind != "}":
            if self.cur().kind == ";":
                self.pos += 1
                continue
            stmts.append(self.parse_stmt())
        self.eat("}")
        return stmts

    def parse_stmt(self) -> Stmt:
        tok = self.cur()
        if tok.kind == "var":
            return self.parse_var_stmt()
        if tok.kind == "return":
            return self.parse_return_stmt()
        if tok.kind == "if":
            return self.parse_if_stmt()
        if tok.kind == "for":
            return self.parse_for_stmt()
        if tok.kind == "switch":
            return self.parse_switch_stmt()
        if tok.kind == "break":
            self.pos += 1
            self.match(";")
            return BreakStmt(line=tok.line)
        if tok.kind == "continue":
            self.pos += 1
            self.match(";")
            return ContinueStmt(line=tok.line)
        if tok.kind == "defer":
            self.pos += 1
            call = self.parse_expr()
            self.match(";")
            return DeferStmt(call=call, line=tok.line)
        stmt = self.parse_simple_stmt()
        self.match(";")
        return stmt

    def parse_var_stmt(self) -> VarDeclStmt:
        tok = self.eat("var")
        name = self.eat("IDENT").value
        typ = self.parse_type()
        init: Optional[Expr] = None
        if self.match("="):
            init = self.parse_expr()
        self.match(";")
        return VarDeclStmt(names=[name], typ=typ, init=init, line=tok.line)

    def parse_return_stmt(self) -> ReturnStmt:
        tok = self.eat("return")
        if self.cur().kind in ("}", ";", "EOF", "case", "default") or self.cur().line > tok.line:
            self.match(";")
            return ReturnStmt(values=[], line=tok.line)
        vals = [self.parse_expr()]
        while self.match(","):
            vals.append(self.parse_expr())
        self.match(";")
        return ReturnStmt(values=vals, line=tok.line)

    def parse_if_stmt(self) -> IfStmt:
        tok = self.eat("if")
        cond = self.parse_expr(allow_struct_lit=False)
        then_body = self.parse_block()
        else_body: list[Stmt] = []
        if self.match("else"):
            if self.cur().kind == "if":
                else_body = [self.parse_if_stmt()]
            else:
                else_body = self.parse_block()
        return IfStmt(cond=cond, then_body=then_body, else_body=else_body, line=tok.line)

    def parse_switch_stmt(self) -> SwitchStmt:
        tok = self.eat("switch")
        expr = self.parse_expr(allow_struct_lit=False)
        self.eat("{")
        cases: list[SwitchCase] = []
        while self.cur().kind != "}":
            if self.match("case"):
                cexprs = [self.parse_expr()]
                while self.match(","):
                    cexprs.append(self.parse_expr())
                self.eat(":")
                cbody: list[Stmt] = []
                while self.cur().kind not in ("case", "default", "}", "EOF"):
                    cbody.append(self.parse_stmt())
                cases.append(SwitchCase(cexprs, cbody))
            elif self.match("default"):
                self.eat(":")
                cbody = []
                while self.cur().kind not in ("case", "default", "}", "EOF"):
                    cbody.append(self.parse_stmt())
                cases.append(SwitchCase([], cbody))
            else:
                raise CompileError(f"Line {self.cur().line}: expected 'case' or 'default' in switch")
        self.eat("}")
        return SwitchStmt(expr=expr, cases=cases, line=tok.line)

    def parse_for_stmt(self) -> Stmt:
        tok = self.eat("for")
        if self.cur().kind == "{":
            return ForStmt(init=None, cond=None, post=None, body=self.parse_block(), line=tok.line)

        # Check for `for k, v := range expr {` or `for k := range expr {`
        saved = self.pos
        if self.cur().kind == "IDENT":
            kname = self.eat("IDENT").value
            vname: Optional[str] = None
            if self.match(","):
                if self.cur().kind == "IDENT":
                    vname = self.eat("IDENT").value
            if self.match(":=") and self.match("range"):
                iterable = self.parse_expr(allow_struct_lit=False)
                body = self.parse_block()
                return ForRangeStmt(kname, vname, iterable, body, tok.line)
        self.pos = saved

        first = self.parse_simple_stmt(allow_struct_lit=False)
        if self.match(";"):
            cond: Optional[Expr] = None
            if self.cur().kind != ";":
                cond = self.parse_expr(allow_struct_lit=False)
            self.eat(";")
            post: Optional[Stmt] = None
            if self.cur().kind != "{":
                post = self.parse_simple_stmt(allow_struct_lit=False)
            body = self.parse_block()
            return ForStmt(init=first, cond=cond, post=post, body=body, line=tok.line)

        self.pos = saved
        cond = self.parse_expr(allow_struct_lit=False)
        body = self.parse_block()
        return ForStmt(init=None, cond=cond, post=None, body=body, line=tok.line)

    def parse_simple_stmt(self, allow_struct_lit: bool = True) -> Stmt:
        tok = self.cur()
        # Check for short var decl: `a := expr` or `a, b := expr`
        saved = self.pos
        if tok.kind == "IDENT":
            names = [self.eat("IDENT").value]
            while self.match(","):
                if self.cur().kind != "IDENT":
                    break
                names.append(self.eat("IDENT").value)
            if self.match(":="):
                val = self.parse_expr(allow_struct_lit=allow_struct_lit)
                return VarDeclStmt(names=names, typ=None, init=val, line=tok.line)
        self.pos = saved

        targets = [self.parse_expr(allow_struct_lit=allow_struct_lit)]
        while self.match(","):
            targets.append(self.parse_expr(allow_struct_lit=allow_struct_lit))

        if self.cur().kind in ("=", "+=", "-="):
            op = self.cur().kind
            self.pos += 1
            rhs = self.parse_expr(allow_struct_lit=allow_struct_lit)
            return AssignStmt(targets=targets, op=op, value=rhs, line=tok.line)
        if len(targets) == 1 and self.cur().kind in ("++", "--"):
            op = self.cur().kind
            self.pos += 1
            return IncDecStmt(target=targets[0], op=op, line=tok.line)
        if len(targets) == 1:
            return ExprStmt(expr=targets[0], line=tok.line)
        raise CompileError(f"Line {tok.line}: invalid multi-expression statement")

    def parse_expr(self, allow_struct_lit: bool = True) -> Expr:
        return self.parse_or(allow_struct_lit)

    def parse_or(self, allow_struct_lit: bool) -> Expr:
        left = self.parse_and(allow_struct_lit)
        while self.match("||"):
            left = BinaryExpr("||", left, self.parse_and(allow_struct_lit), left.line)
        return left

    def parse_and(self, allow_struct_lit: bool) -> Expr:
        left = self.parse_cmp(allow_struct_lit)
        while self.match("&&"):
            left = BinaryExpr("&&", left, self.parse_cmp(allow_struct_lit), left.line)
        return left

    def parse_cmp(self, allow_struct_lit: bool) -> Expr:
        left = self.parse_add(allow_struct_lit)
        while self.cur().kind in ("==", "!=", "<", "<=", ">", ">="):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_add(allow_struct_lit), left.line)
        return left

    def parse_add(self, allow_struct_lit: bool) -> Expr:
        left = self.parse_mul(allow_struct_lit)
        while self.cur().kind in ("+", "-"):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_mul(allow_struct_lit), left.line)
        return left

    def parse_mul(self, allow_struct_lit: bool) -> Expr:
        left = self.parse_unary(allow_struct_lit)
        while self.cur().kind in ("*", "/", "%"):
            op = self.cur().kind
            self.pos += 1
            left = BinaryExpr(op, left, self.parse_unary(allow_struct_lit), left.line)
        return left

    def parse_unary(self, allow_struct_lit: bool) -> Expr:
        tok = self.cur()
        if tok.kind in ("-", "!"):
            self.pos += 1
            return UnaryExpr(tok.kind, self.parse_unary(allow_struct_lit), tok.line)
        if tok.kind == "&":
            self.pos += 1
            sname = self.eat("IDENT").value
            return self.parse_struct_lit_body(sname, is_addr=True, line=tok.line)
        return self.parse_postfix(allow_struct_lit)

    def parse_postfix(self, allow_struct_lit: bool) -> Expr:
        expr = self.parse_primary(allow_struct_lit)
        while True:
            if self.match("["):
                idx = self.parse_expr(allow_struct_lit=True)
                self.eat("]")
                expr = IndexExpr(expr, idx, expr.line)
            elif self.match("."):
                fname = self.eat("IDENT").value
                if self.match("("):
                    args: list[Expr] = []
                    while self.cur().kind != ")":
                        args.append(self.parse_expr(allow_struct_lit=True))
                        if not self.match(","):
                            break
                    self.eat(")")
                    expr = MethodCallExpr(expr, fname, args, expr.line)
                else:
                    expr = FieldExpr(expr, fname, expr.line)
            else:
                break
        return expr

    def parse_struct_lit_body(self, sname: str, is_addr: bool, line: int) -> StructLitExpr:
        self.eat("{")
        fields: list[tuple[str, Expr]] = []
        while self.cur().kind != "}":
            fname = self.eat("IDENT").value
            self.eat(":")
            val = self.parse_expr(allow_struct_lit=True)
            fields.append((fname, val))
            if not self.match(","):
                break
        self.eat("}")
        return StructLitExpr(struct_name=sname, fields=fields, is_addr=is_addr, line=line)

    def parse_primary(self, allow_struct_lit: bool) -> Expr:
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
        if tok.kind == "(":
            self.pos += 1
            e = self.parse_expr(allow_struct_lit=True)
            self.eat(")")
            return e
        if tok.kind == "make":
            self.pos += 1
            self.eat("(")
            t = self.parse_type()
            if not t.is_map:
                raise CompileError(f"Line {tok.line}: make() currently supports map[int64]int64")
            cap = 64
            if self.match(","):
                cap = int(self.eat("INT").value)
            self.eat(")")
            assert t.map_key is not None and t.map_val is not None
            return MakeMapExpr(t.map_key, t.map_val, cap, tok.line)
        if tok.kind == "delete":
            self.pos += 1
            self.eat("(")
            args = [self.parse_expr(allow_struct_lit=True)]
            self.eat(",")
            args.append(self.parse_expr(allow_struct_lit=True))
            self.eat(")")
            return CallExpr("delete", args, tok.line)
        if tok.kind == "IDENT":
            name = self.eat("IDENT").value
            if self.match("("):
                args = []
                while self.cur().kind != ")":
                    args.append(self.parse_expr(allow_struct_lit=True))
                    if not self.match(","):
                        break
                self.eat(")")
                return CallExpr(name, args, tok.line)
            if allow_struct_lit and self.cur().kind == "{":
                return self.parse_struct_lit_body(name, is_addr=False, line=tok.line)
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
class LoopCtx:
    scope_depth: int
    break_jumps: list[int] = field(default_factory=list)
    continue_jumps: list[int] = field(default_factory=list)


class GoToGVMCompiler:
    def __init__(self) -> None:
        self.structs: list[StructDef] = []
        self.struct_map: dict[str, int] = {}
        self.unions: list[UnionDef] = []
        self.union_map: dict[str, int] = {}
        self.iface_decls: dict[str, InterfaceDecl] = {}
        self.string_pool: list[str] = []
        self.string_map: dict[str, int] = {}
        self.func_sigs: dict[str, FuncSig] = {}
        # Map (struct_name, method_name) -> mangled_func_name
        self.methods: dict[tuple[str, str], str] = {}

    def intern_string(self, s: str) -> int:
        if s not in self.string_map:
            self.string_map[s] = len(self.string_pool)
            self.string_pool.append(s)
        return self.string_map[s]

    def _resolve_type(self, t: TypeAst, region: int = -1, inline_field: bool = False) -> ValueType:
        if t.is_map:
            return ValueType.ref_map_i64(region)
        if t.is_slice:
            if t.name in ("int", "int64"):
                return ValueType.ref_vec_i64(region)
            if t.name == "float64":
                return ValueType.ref_vec_f64(region)
            if t.name in self.struct_map:
                return ValueType.ref_vec_struct(region, self.struct_map[t.name])
            raise CompileError(f"Unsupported slice element type []{t.name}")
        if t.name in ("int", "int64"):
            return ValueType.i64()
        if t.name == "float64":
            return ValueType.f64()
        if t.name == "bool":
            return ValueType.boolean()
        if t.name == "string":
            return ValueType.ref_str(region)
        if t.name in self.struct_map:
            if inline_field:
                return ValueType.struct_val(self.struct_map[t.name])
            return ValueType.ref_struct(region, self.struct_map[t.name])
        if t.name in self.union_map:
            return ValueType.ref_union(region, self.union_map[t.name])
        raise CompileError(f"Unknown type '{t.name}'")

    def compile(self, src: str) -> Module:
        tokens = tokenize(src)
        struct_decls, iface_decls, func_decls = Parser(tokens).parse_program()

        # Pass 1: register structs & compute inline nested layouts
        for sd in struct_decls:
            if sd.name in self.struct_map:
                raise CompileError(f"Line {sd.line}: duplicate struct '{sd.name}'")
            self.struct_map[sd.name] = len(self.structs)
            self.structs.append(StructDef(sd.name))

        for i, sd in enumerate(struct_decls):
            fields: list[FieldDef] = []
            for fname, ftyp in sd.fields:
                if ftyp.is_slice or ftyp.is_ptr or ftyp.is_map:
                    raise CompileError(
                        f"Line {sd.line}: struct '{sd.name}.{fname}' cannot contain heap pointer/slice/map; "
                        f"use flat integer indices into a Data Stack slice instead"
                    )
                vt = self._resolve_type(ftyp, inline_field=True)
                if vt.kind == TypeKind.STRUCT and vt.struct_idx == i:
                    raise CompileError(f"Line {sd.line}: recursive inline struct '{sd.name}'")
                fields.append(FieldDef(fname, vt))
            self.structs[i].fields = fields
        for st in self.structs:
            st.compute_layout(self.structs)

        # Pass 1.5: discover methods and build closed-interface UnionDefs
        for fd in func_decls:
            if fd.recv is not None:
                mangled = f"{fd.recv.typ.name}__{fd.name}"
                self.methods[(fd.recv.typ.name, fd.name)] = mangled

        for idcl in iface_decls:
            self.iface_decls[idcl.name] = idcl
            impls: list[int] = []
            for sidx, st in enumerate(self.structs):
                if all((st.name, m.name) in self.methods for m in idcl.methods):
                    impls.append(sidx)
            u = UnionDef(idcl.name, impls)
            u.compute_layout(self.structs)
            self.union_map[idcl.name] = len(self.unions)
            self.unions.append(u)

        # Pass 2: build function signatures with region parameters
        for fi, fd in enumerate(func_decls):
            fname = f"{fd.recv.typ.name}__{fd.name}" if fd.recv is not None else fd.name
            all_params = ([fd.recv] if fd.recv is not None else []) + fd.params

            next_r = 0
            param_types: list[ValueType] = []
            for p in all_params:
                vt = self._resolve_type(p.typ, region=next_r)
                if vt.is_ref():
                    next_r += 1
                param_types.append(vt)

            out_region = -1
            ret_types: list[ValueType] = []
            for rt_ast in fd.ret_types:
                rt = self._resolve_type(rt_ast, region=next_r)
                if rt.is_ref():
                    if out_region < 0:
                        out_region = next_r
                        next_r += 1
                    rt = rt.with_region(out_region)
                ret_types.append(rt)

            num_scratch = max(3, min(NUM_DATA_STACKS - next_r, 4))
            if next_r + num_scratch > NUM_DATA_STACKS:
                num_scratch = NUM_DATA_STACKS - next_r
            scratch_regions = list(range(next_r, next_r + num_scratch))
            total_regions = next_r + num_scratch

            self.func_sigs[fname] = FuncSig(
                index=fi,
                name=fname,
                num_regions=total_regions,
                param_types=param_types,
                return_types=ret_types,
                out_region=out_region,
                scratch_regions=scratch_regions,
            )

        # Pass 3: compile each function body
        functions: list[FunctionDef] = []
        entry_idx = 0
        for fi, fd in enumerate(func_decls):
            fname = f"{fd.recv.typ.name}__{fd.name}" if fd.recv is not None else fd.name
            if fname == "main":
                entry_idx = fi
            functions.append(_FuncCompiler(self, fd, self.func_sigs[fname]).compile())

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
    def __init__(self, parent: GoToGVMCompiler, fd: FuncDecl, sig: FuncSig) -> None:
        self.parent = parent
        self.fd = fd
        self.sig = sig
        self.code: list[Instruction] = []
        self.local_types: list[ValueType] = list(sig.param_types)
        self.scopes: list[dict[str, VarInfo]] = [{}]
        self.scope_marks: list[list[int]] = [[]]
        self.open_vec_regions: set[int] = set()
        self.region_mark_depth: dict[int, int] = {r: 0 for r in range(sig.num_regions)}
        self.returned_vars: set[str] = self._find_returned_vars(fd.body)
        self.loop_stack: list[LoopCtx] = []
        self.deferred_calls: list[Expr] = []
        self.in_defer: bool = False

        all_params = ([fd.recv] if fd.recv is not None else []) + fd.params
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
                for v in s.values:
                    if isinstance(v, IdentExpr):
                        found.add(v.name)
            elif isinstance(s, IfStmt):
                found |= self._find_returned_vars(s.then_body)
                found |= self._find_returned_vars(s.else_body)
            elif isinstance(s, (ForStmt, ForRangeStmt)):
                found |= self._find_returned_vars(s.body)
            elif isinstance(s, SwitchStmt):
                for c in s.cases:
                    found |= self._find_returned_vars(c.body)
        return found

    def emit(self, op: Op, arg0: int = 0, arg1: int = 0, region_map: tuple[int, ...] = ()) -> int:
        idx = len(self.code)
        self.code.append(Instruction(op, arg0, arg1, region_map))
        return idx

    def lookup(self, name: str, line: int) -> VarInfo:
        for scope in reversed(self.scopes):
            if name in scope:
                return scope[name]
        raise CompileError(f"Line {line}: undefined variable '{name}'")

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
        """Emit RESETs (and close open vecs) for scopes strictly deeper than min_depth without mutating state."""
        for depth in range(len(self.scopes) - 1, min_depth, -1):
            for var in self.scopes[depth].values():
                if var.is_open_vec:
                    self.emit(Op.VEC_CLOSE, var.region)
            for r in reversed(self.scope_marks[depth]):
                self.emit(Op.RESET, r)

    def _emit_defers(self) -> None:
        if self.in_defer or not self.deferred_calls:
            return
        self.in_defer = True
        for call in reversed(self.deferred_calls):
            vt = self.compile_expr(call)
            if vt.kind != TypeKind.VOID:
                self.emit(Op.POP)
        self.in_defer = False

    def _emit_all_resets_for_return(self, preserve_var: Optional[VarInfo] = None) -> None:
        for sc in reversed(self.scopes):
            for var in sc.values():
                if var.is_open_vec and var is not preserve_var:
                    self.emit(Op.VEC_CLOSE, var.region)
        for marks in reversed(self.scope_marks):
            for r in reversed(marks):
                self.emit(Op.RESET, r)

    def compile(self) -> FunctionDef:
        for stmt in self.fd.body:
            self.compile_stmt(stmt)

        if not self.code or self.code[-1].op not in (Op.RET, Op.RET_VOID):
            if not self.sig.return_types:
                self._emit_defers()
                self._emit_all_resets_for_return()
                self.emit(Op.RET_VOID)
            else:
                raise CompileError(f"Function '{self.sig.name}' missing return statement")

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
        elif isinstance(stmt, ForStmt):
            self._compile_for(stmt)
        elif isinstance(stmt, ForRangeStmt):
            self._compile_for_range(stmt)
        elif isinstance(stmt, SwitchStmt):
            self._compile_switch(stmt)
        elif isinstance(stmt, BreakStmt):
            self._compile_break(stmt)
        elif isinstance(stmt, ContinueStmt):
            self._compile_continue(stmt)
        elif isinstance(stmt, DeferStmt):
            self.deferred_calls.append(stmt.call)
        elif isinstance(stmt, ExprStmt):
            vts = self.compile_expr_multi(stmt.expr)
            for vt in vts:
                if vt.kind != TypeKind.VOID:
                    self.emit(Op.POP)
        else:
            raise CompileError(f"Line {stmt.line}: unsupported statement")

    def _pack_to_union_if_needed(self, actual: ValueType, expected: ValueType, line: int, target_r: Optional[int] = None) -> ValueType:
        if expected.is_ref_union() and actual.is_ref_struct():
            uidx = expected.struct_idx
            udef = self.parent.unions[uidx]
            if actual.struct_idx not in udef.impl_structs:
                st_name = self.parent.structs[actual.struct_idx].name
                raise CompileError(f"Line {line}: struct '{st_name}' does not implement interface '{udef.name}'")
            tag = udef.impl_structs.index(actual.struct_idx)
            if target_r is not None and target_r not in self.open_vec_regions:
                r = target_r
            else:
                r = self.pick_free_scratch_region(line)
                self.ensure_marked_in_current_scope(r)
            self.emit(Op.UNION_PACK, r, (uidx << 8) | tag)
            return ValueType.ref_union(r, uidx)
        return actual

    def _compile_var_decl(self, stmt: VarDeclStmt) -> None:
        scope_depth = len(self.scopes) - 1

        # Multi-variable short declaration: `q, r := DivMod(17, 5)`
        if len(stmt.names) > 1:
            assert stmt.init is not None
            vts = self.compile_expr_multi(stmt.init)
            if len(vts) != len(stmt.names):
                raise CompileError(
                    f"Line {stmt.line}: assignment count mismatch: {len(stmt.names)} vars vs {len(vts)} values"
                )
            # Values are on operand stack with last value on top -> store in reverse order
            for name, vt in reversed(list(zip(stmt.names, vts))):
                if name == "_":
                    self.emit(Op.POP)
                else:
                    lidx = self.alloc_local(vt)
                    self.emit(Op.STORE_LOCAL, lidx)
                    self.scopes[-1][name] = VarInfo(
                        name, lidx, vt, scope_depth, region=vt.region if vt.is_ref() else -1
                    )
            return

        name = stmt.names[0]

        # `var s []T` (empty growable slice)
        if stmt.typ is not None and stmt.typ.is_slice and stmt.init is None:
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

            vt = self.parent._resolve_type(stmt.typ, region=r)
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

        # `var x T` (zero-initialized)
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
            raise CompileError(f"Line {stmt.line}: zero-init not supported for type {stmt.typ.name}")

        # `x := expr` or `var x T = expr`
        assert stmt.init is not None
        target_r: Optional[int] = None
        if name in self.returned_vars and self.sig.out_region >= 0 and scope_depth == 0:
            target_r = self.sig.out_region

        vt = self.compile_expr(stmt.init, target_region=target_r)
        if stmt.typ is not None:
            expected = self.parent._resolve_type(stmt.typ)
            vt = self._pack_to_union_if_needed(vt, expected, stmt.line, target_r=target_r)
        if name == "_":
            self.emit(Op.POP)
            return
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
        # Multi-target assignment: `a, b = DivMod(17, 5)`
        if len(stmt.targets) > 1:
            vts = self.compile_expr_multi(stmt.value)
            if len(vts) != len(stmt.targets):
                raise CompileError(f"Line {stmt.line}: assignment count mismatch")
            for tgt, vt in reversed(list(zip(stmt.targets, vts))):
                if isinstance(tgt, IdentExpr) and tgt.name == "_":
                    self.emit(Op.POP)
                elif isinstance(tgt, IdentExpr):
                    var = self.lookup(tgt.name, stmt.line)
                    self.emit(Op.STORE_LOCAL, var.local_idx)
                else:
                    raise CompileError(f"Line {stmt.line}: multi-assignment target must be identifier")
            return

        target = stmt.targets[0]

        # Special case: `s = append(s, val)`
        if (
            stmt.op == "="
            and isinstance(target, IdentExpr)
            and isinstance(stmt.value, CallExpr)
            and stmt.value.callee == "append"
        ):
            if len(stmt.value.args) != 2:
                raise CompileError(f"Line {stmt.line}: append expects 2 arguments")
            arg0, arg1 = stmt.value.args
            if not isinstance(arg0, IdentExpr) or arg0.name != target.name:
                raise CompileError(f"Line {stmt.line}: zero-GC append requires `s = append(s, v)` on the same slice")
            var = self.lookup(target.name, stmt.line)
            if not var.is_open_vec:
                raise CompileError(
                    f"Line {stmt.line}: cannot append to '{var.name}'—slice does not own an open Data Stack tip"
                )
            if var.vec_elem_kind == int(TypeKind.I64):
                vt = self.compile_expr(arg1)
                if vt.kind != TypeKind.I64:
                    raise CompileError(f"Line {stmt.line}: append element must be i64")
                self.emit(Op.VEC_PUSH_I64, var.region)
            elif var.vec_elem_kind == int(TypeKind.F64):
                vt = self.compile_expr(arg1)
                if vt.kind != TypeKind.F64:
                    raise CompileError(f"Line {stmt.line}: append element must be f64")
                self.emit(Op.VEC_PUSH_F64, var.region)
            else:
                tmp_r = self.pick_free_scratch_region(stmt.line, avoid={var.region})
                self.emit(Op.MARK, tmp_r)
                self.region_mark_depth[tmp_r] += 1
                vt = self.compile_expr(arg1, target_region=tmp_r)
                if not vt.is_ref_struct() or vt.struct_idx != var.vec_struct_idx:
                    raise CompileError(f"Line {stmt.line}: append struct type mismatch")
                self.emit(Op.VEC_PUSH_STRUCT, var.region, var.vec_struct_idx)
                self.emit(Op.RESET, tmp_r)
                self.region_mark_depth[tmp_r] -= 1
            return

        # Variable assignment
        if isinstance(target, IdentExpr):
            if target.name == "_":
                self.compile_expr(stmt.value)
                self.emit(Op.POP)
                return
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

        # Field assignment: `obj.Field = expr` (supports nested inline structs!)
        if isinstance(target, FieldExpr):
            obj_t = self.compile_expr(target.target)
            if not obj_t.is_ref_struct():
                raise CompileError(f"Line {stmt.line}: field assignment requires struct ref")
            st_def = self.parent.structs[obj_t.struct_idx]
            fidx = st_def.field_index(target.field)
            fdef = st_def.fields[fidx]

            # Nested inline struct assignment: `rect.Origin = Point{X: 1, Y: 2}`
            if fdef.vtype.kind == TypeKind.STRUCT:
                self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                tmp_r = self.pick_free_scratch_region(stmt.line)
                self.emit(Op.MARK, tmp_r)
                self.region_mark_depth[tmp_r] += 1
                rhs_t = self.compile_expr(stmt.value, target_region=tmp_r)
                if not (rhs_t.is_ref_struct() and rhs_t.struct_idx == fdef.vtype.struct_idx):
                    raise CompileError(f"Line {stmt.line}: nested struct assignment type mismatch")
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

        # Index assignment: `s[i] = val` or `m[k] = val`
        if isinstance(target, IndexExpr):
            cont_t = self.compile_expr(target.target)
            idx_t = self.compile_expr(target.index)
            if idx_t.kind != TypeKind.I64:
                raise CompileError(f"Line {stmt.line}: index/key must be i64")
            val_t = self.compile_expr(stmt.value)
            if cont_t.is_ref_map():
                if val_t.kind != TypeKind.I64:
                    raise CompileError(f"Line {stmt.line}: map value must be i64")
                self.emit(Op.MAP_SET)
                return
            if cont_t.is_ref() and cont_t.elem_kind == TypeKind.I64:
                self.emit(Op.VEC_SET_I64)
                return
            if cont_t.is_ref() and cont_t.elem_kind == TypeKind.F64:
                self.emit(Op.VEC_SET_F64)
                return
            raise CompileError(f"Line {stmt.line}: unsupported index assignment on {cont_t}")

        raise CompileError(f"Line {stmt.line}: unsupported assignment target")

    def _compile_inc_dec(self, stmt: IncDecStmt) -> None:
        if not isinstance(stmt.target, IdentExpr):
            raise CompileError(f"Line {stmt.line}: ++/-- only supported on variables")
        var = self.lookup(stmt.target.name, stmt.line)
        self.emit(Op.LOAD_LOCAL, var.local_idx)
        self.emit(Op.PUSH_I64, 1)
        self.emit(Op.ADD if stmt.op == "++" else Op.SUB)
        self.emit(Op.STORE_LOCAL, var.local_idx)

    def _compile_return(self, stmt: ReturnStmt) -> None:
        if not stmt.values:
            self._emit_defers()
            self._emit_all_resets_for_return()
            self.emit(Op.RET_VOID)
            return

        if len(stmt.values) != len(self.sig.return_types):
            raise CompileError(
                f"Line {stmt.line}: return count mismatch: expected {len(self.sig.return_types)}, got {len(stmt.values)}"
            )

        preserve_var: Optional[VarInfo] = None
        target_r = self.sig.out_region if self.sig.out_region >= 0 else None

        # Evaluate return values
        ret_temps: list[int] = []
        for expr, expected_rt in zip(stmt.values, self.sig.return_types):
            if isinstance(expr, IdentExpr):
                v = self.lookup(expr.name, stmt.line)
                if v.is_open_vec:
                    if v.region != self.sig.out_region:
                        raise CompileError(
                            f"Line {stmt.line}: cannot return local slice '{v.name}' (in scratch region r{v.region})"
                        )
                    self.close_var_vec_if_open(v)
                    preserve_var = v

            vt = self.compile_expr(expr, target_region=target_r)
            vt = self._pack_to_union_if_needed(vt, expected_rt, stmt.line, target_r=target_r)
            if vt.is_ref() and vt.region >= 0 and self.region_mark_depth.get(vt.region, 0) > 0:
                raise CompileError(
                    f"Line {stmt.line}: cannot return dangling reference from locally marked region r{vt.region}"
                )
            if self.deferred_calls:
                tidx = self.alloc_local(vt)
                self.emit(Op.STORE_LOCAL, tidx)
                ret_temps.append(tidx)

        if self.deferred_calls:
            self._emit_defers()
            for tidx in ret_temps:
                self.emit(Op.LOAD_LOCAL, tidx)

        self._emit_all_resets_for_return(preserve_var=preserve_var)
        self.emit(Op.RET)

    def _compile_if(self, stmt: IfStmt) -> None:
        cond_t = self.compile_expr(stmt.cond)
        if cond_t.kind != TypeKind.BOOL:
            raise CompileError(f"Line {stmt.line}: if condition must be bool")
        jmp_false = self.emit(Op.JMP_IF_FALSE, 0)

        self.push_scope()
        for s in stmt.then_body:
            self.compile_stmt(s)
        self.pop_scope()

        if stmt.else_body:
            jmp_end = self.emit(Op.JMP, 0)
            self.code[jmp_false].arg0 = len(self.code)
            self.push_scope()
            for s in stmt.else_body:
                self.compile_stmt(s)
            self.pop_scope()
            self.code[jmp_end].arg0 = len(self.code)
        else:
            self.code[jmp_false].arg0 = len(self.code)

    def _compile_switch(self, stmt: SwitchStmt) -> None:
        val_t = self.compile_expr(stmt.expr)
        tmp = self.alloc_local(val_t)
        self.emit(Op.STORE_LOCAL, tmp)

        end_jumps: list[int] = []
        default_case: Optional[SwitchCase] = None

        for case in stmt.cases:
            if not case.exprs:
                default_case = case
                continue
            # Match any expr in case.exprs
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
                # If equal, jump to case body (invert: JMP_IF_FALSE skip, JMP body)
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
            end_jumps.append(self.emit(Op.JMP, 0))
            self.code[next_case_jmp].arg0 = len(self.code)

        if default_case is not None:
            self.push_scope()
            for s in default_case.body:
                self.compile_stmt(s)
            self.pop_scope()

        end_pc = len(self.code)
        for ej in end_jumps:
            self.code[ej].arg0 = end_pc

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
                raise CompileError(f"Line {stmt.line}: for condition must be bool")
            jmp_exit = self.emit(Op.JMP_IF_FALSE, 0)

        ctx = LoopCtx(scope_depth=loop_scope_depth)
        self.loop_stack.append(ctx)

        self.push_scope()
        for s in stmt.body:
            self.compile_stmt(s)
        self.pop_scope()

        self.loop_stack.pop()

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

    def _compile_for_range(self, stmt: ForRangeStmt) -> None:
        self.push_scope()
        loop_scope_depth = len(self.scopes) - 1

        iter_t = self.compile_expr(stmt.iterable)
        if not iter_t.is_ref_vec():
            raise CompileError(f"Line {stmt.line}: for-range requires a slice, got {iter_t}")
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

        ctx = LoopCtx(scope_depth=loop_scope_depth)
        self.loop_stack.append(ctx)

        self.push_scope()
        body_depth = len(self.scopes) - 1
        if stmt.key_name != "_":
            self.scopes[-1][stmt.key_name] = VarInfo(stmt.key_name, idx_loc, ValueType.i64(), body_depth)
        if stmt.val_name is not None and stmt.val_name != "_":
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
            self.scopes[-1][stmt.val_name] = VarInfo(
                stmt.val_name, vloc, elem_t, body_depth, region=elem_t.region if elem_t.is_ref() else -1
            )

        for s in stmt.body:
            self.compile_stmt(s)
        self.pop_scope()
        self.loop_stack.pop()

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

    def _compile_break(self, stmt: BreakStmt) -> None:
        if not self.loop_stack:
            raise CompileError(f"Line {stmt.line}: break outside loop")
        ctx = self.loop_stack[-1]
        self._emit_resets_above_depth(ctx.scope_depth)
        ctx.break_jumps.append(self.emit(Op.JMP, 0))

    def _compile_continue(self, stmt: ContinueStmt) -> None:
        if not self.loop_stack:
            raise CompileError(f"Line {stmt.line}: continue outside loop")
        ctx = self.loop_stack[-1]
        self._emit_resets_above_depth(ctx.scope_depth)
        ctx.continue_jumps.append(self.emit(Op.JMP, 0))

    def compile_expr_multi(self, expr: Expr, target_region: Optional[int] = None) -> list[ValueType]:
        if isinstance(expr, CallExpr) and expr.callee in self.parent.func_sigs:
            return self._compile_user_call(expr, target_region=target_region)
        if isinstance(expr, MethodCallExpr):
            return self._compile_method_call(expr, target_region=target_region)
        return [self.compile_expr(expr, target_region=target_region)]

    def compile_expr(self, expr: Expr, target_region: Optional[int] = None) -> ValueType:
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

        if isinstance(expr, IdentExpr):
            var = self.lookup(expr.name, expr.line)
            self.emit(Op.LOAD_LOCAL, var.local_idx)
            return var.vtype

        if isinstance(expr, UnaryExpr):
            vt = self.compile_expr(expr.operand)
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

        if isinstance(expr, BinaryExpr):
            # Short-circuiting && and ||
            if expr.op == "&&":
                self.compile_expr(expr.left)
                self.emit(Op.DUP)
                jmp_end = self.emit(Op.JMP_IF_FALSE, 0)
                self.emit(Op.POP)
                self.compile_expr(expr.right)
                self.code[jmp_end].arg0 = len(self.code)
                return ValueType.boolean()
            if expr.op == "||":
                self.compile_expr(expr.left)
                self.emit(Op.DUP)
                self.emit(Op.NOT)
                jmp_end = self.emit(Op.JMP_IF_FALSE, 0)
                self.emit(Op.POP)
                self.compile_expr(expr.right)
                self.code[jmp_end].arg0 = len(self.code)
                return ValueType.boolean()

            lt = self.compile_expr(expr.left)
            rt = self.compile_expr(expr.right)
            if lt.is_ref_str() and rt.is_ref_str():
                if expr.op == "+":
                    r = target_region if (target_region is not None and target_region not in self.open_vec_regions) else self.pick_free_scratch_region(expr.line)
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
                raise CompileError(f"Line {expr.line}: unsupported string op '{expr.op}'")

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
                "&&": (Op.AND, ValueType.boolean()),
                "||": (Op.OR, ValueType.boolean()),
            }
            op, res_t = op_map[expr.op]
            self.emit(op)
            return res_t

        if isinstance(expr, MakeMapExpr):
            if target_region is not None and target_region not in self.open_vec_regions:
                r = target_region
            else:
                r = self.pick_free_scratch_region(expr.line)
                self.ensure_marked_in_current_scope(r)
            self.emit(Op.MAP_NEW, r, expr.capacity)
            return ValueType.ref_map_i64(r)

        if isinstance(expr, StructLitExpr):
            if expr.struct_name not in self.parent.struct_map:
                raise CompileError(f"Line {expr.line}: unknown struct '{expr.struct_name}'")
            sidx = self.parent.struct_map[expr.struct_name]
            st_def = self.parent.structs[sidx]
            if target_region is not None and target_region not in self.open_vec_regions:
                r = target_region
            else:
                r = self.pick_free_scratch_region(expr.line)
                self.ensure_marked_in_current_scope(r)
            self.emit(Op.ALLOC_STRUCT, r, sidx)
            for fname, fexpr in expr.fields:
                fidx = st_def.field_index(fname)
                fdef = st_def.fields[fidx]
                self.emit(Op.DUP)
                if fdef.vtype.kind == TypeKind.STRUCT:
                    # Inline nested struct initialization: copy into parent's inline offset!
                    self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                    tmp_r = self.pick_free_scratch_region(expr.line, avoid={r})
                    self.emit(Op.MARK, tmp_r)
                    self.region_mark_depth[tmp_r] += 1
                    self.compile_expr(fexpr, target_region=tmp_r)
                    self.emit(Op.COPY_STRUCT, fdef.vtype.struct_idx)
                    self.emit(Op.RESET, tmp_r)
                    self.region_mark_depth[tmp_r] -= 1
                else:
                    self.compile_expr(fexpr)
                    self.emit(Op.SET_FIELD, fidx, fdef.offset)
            return ValueType.ref_struct(r, sidx)

        if isinstance(expr, FieldExpr):
            obj_t = self.compile_expr(expr.target)
            if not obj_t.is_ref_struct():
                raise CompileError(f"Line {expr.line}: field access requires struct ref, got {obj_t}")
            st_def = self.parent.structs[obj_t.struct_idx]
            fidx = st_def.field_index(expr.field)
            fdef = st_def.fields[fidx]
            if fdef.vtype.kind == TypeKind.STRUCT:
                self.emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset)
                return ValueType.ref_struct(obj_t.region, fdef.vtype.struct_idx)
            self.emit(Op.GET_FIELD, fidx, fdef.offset)
            return fdef.vtype

        if isinstance(expr, IndexExpr):
            cont_t = self.compile_expr(expr.target)
            idx_t = self.compile_expr(expr.index)
            if idx_t.kind != TypeKind.I64:
                raise CompileError(f"Line {expr.line}: index/key must be i64")
            if cont_t.is_ref_map():
                self.emit(Op.MAP_GET)
                return ValueType.i64()
            if cont_t.is_ref() and cont_t.elem_kind == TypeKind.I64:
                self.emit(Op.VEC_GET_I64)
                return ValueType.i64()
            if cont_t.is_ref() and cont_t.elem_kind == TypeKind.F64:
                self.emit(Op.VEC_GET_F64)
                return ValueType.f64()
            if cont_t.is_ref() and cont_t.elem_kind == TypeKind.VEC:
                self.emit(Op.VEC_GET_ELEM_REF, cont_t.struct_idx)
                return ValueType.ref_struct(cont_t.region, cont_t.struct_idx)
            raise CompileError(f"Line {expr.line}: cannot index into {cont_t}")

        if isinstance(expr, MethodCallExpr):
            rets = self._compile_method_call(expr, target_region=target_region)
            return rets[0] if rets else ValueType.void()

        if isinstance(expr, CallExpr):
            return self._compile_call(expr, target_region=target_region)

        raise CompileError(f"Line {expr.line}: unsupported expression")

    def _compile_call(self, expr: CallExpr, target_region: Optional[int] = None) -> ValueType:
        # Built-in: len(s / str / map)
        if expr.callee == "len":
            if len(expr.args) != 1:
                raise CompileError(f"Line {expr.line}: len expects 1 argument")
            vt = self.compile_expr(expr.args[0])
            if vt.is_ref_vec():
                self.emit(Op.VEC_LEN)
            elif vt.is_ref_str():
                self.emit(Op.STR_LEN)
            elif vt.is_ref_map():
                self.emit(Op.MAP_LEN)
            else:
                raise CompileError(f"Line {expr.line}: len does not support {vt}")
            return ValueType.i64()

        # Built-in: delete(m, k)
        if expr.callee == "delete":
            mt = self.compile_expr(expr.args[0])
            kt = self.compile_expr(expr.args[1])
            if not mt.is_ref_map() or kt.kind != TypeKind.I64:
                raise CompileError(f"Line {expr.line}: delete expects (map[int64]int64, int64)")
            self.emit(Op.MAP_DELETE)
            return ValueType.void()

        # Built-in type conversions: float64(x), int64(x)
        if expr.callee == "float64" and len(expr.args) == 1:
            vt = self.compile_expr(expr.args[0])
            if vt.kind == TypeKind.I64:
                self.emit(Op.I64_TO_F64)
            return ValueType.f64()
        if expr.callee in ("int64", "int") and len(expr.args) == 1:
            vt = self.compile_expr(expr.args[0])
            if vt.kind == TypeKind.F64:
                self.emit(Op.F64_TO_I64)
            return ValueType.i64()

        # Built-in: println(x)
        if expr.callee == "println":
            if len(expr.args) != 1:
                raise CompileError(f"Line {expr.line}: println expects 1 argument")
            vt = self.compile_expr(expr.args[0])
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
                raise CompileError(f"Line {expr.line}: println does not support {vt}")
            return ValueType.void()

        rets = self._compile_user_call(expr, target_region=target_region)
        return rets[0] if rets else ValueType.void()

    def _emit_invoke(self, callee: FuncSig, arg_types: list[ValueType], line: int, target_region: Optional[int]) -> list[ValueType]:
        rmap: list[int] = [0] * callee.num_regions
        used_regions: set[int] = set()
        for at, expected_pt in zip(arg_types, callee.param_types):
            if expected_pt.is_ref() and expected_pt.region >= 0:
                if at.region >= 0:
                    rmap[expected_pt.region] = at.region
                    used_regions.add(at.region)
                else:
                    # Static string passed to ref<r, str> param -> bind to any free region
                    free_r = self.pick_free_scratch_region(line)
                    rmap[expected_pt.region] = free_r
                    used_regions.add(free_r)

        out_caller_r = -1
        if callee.out_region >= 0:
            if target_region is not None and target_region not in self.open_vec_regions:
                out_caller_r = target_region
            else:
                out_caller_r = self.pick_free_scratch_region(line, avoid=used_regions)
                self.ensure_marked_in_current_scope(out_caller_r)
            rmap[callee.out_region] = out_caller_r
            used_regions.add(out_caller_r)

        free_pool = [r for r in range(self.sig.num_regions) if r not in self.open_vec_regions and r != out_caller_r]
        if not free_pool:
            raise CompileError(f"Line {line}: no free Data Stack for callee '{callee.name}' scratch space")
        for i, cr in enumerate(callee.scratch_regions):
            rmap[cr] = free_pool[i % len(free_pool)]

        self.emit(Op.INVOKE, callee.index, 0, tuple(rmap))
        out_types: list[ValueType] = []
        for rt in callee.return_types:
            if rt.is_ref() and rt.region >= 0:
                out_types.append(rt.with_region(out_caller_r))
            else:
                out_types.append(rt)
        return out_types

    def _compile_user_call(self, expr: CallExpr, target_region: Optional[int] = None) -> list[ValueType]:
        if expr.callee not in self.parent.func_sigs:
            raise CompileError(f"Line {expr.line}: undefined function '{expr.callee}'")
        callee = self.parent.func_sigs[expr.callee]
        if len(expr.args) != len(callee.param_types):
            raise CompileError(
                f"Line {expr.line}: {callee.name} expects {len(callee.param_types)} args, got {len(expr.args)}"
            )
        arg_types: list[ValueType] = []
        for arg_expr, expected_pt in zip(expr.args, callee.param_types):
            at = self.compile_expr(arg_expr)
            at = self._pack_to_union_if_needed(at, expected_pt, expr.line)
            arg_types.append(at)
        return self._emit_invoke(callee, arg_types, expr.line, target_region)

    def _compile_method_call(self, expr: MethodCallExpr, target_region: Optional[int] = None) -> list[ValueType]:
        recv_t = self.compile_expr(expr.target)

        # Direct struct method call
        if recv_t.is_ref_struct():
            sname = self.parent.structs[recv_t.struct_idx].name
            key = (sname, expr.method)
            if key not in self.parent.methods:
                raise CompileError(f"Line {expr.line}: struct '{sname}' has no method '{expr.method}'")
            callee = self.parent.func_sigs[self.parent.methods[key]]
            arg_types = [recv_t]
            for arg_expr, expected_pt in zip(expr.args, callee.param_types[1:]):
                at = self.compile_expr(arg_expr)
                at = self._pack_to_union_if_needed(at, expected_pt, expr.line)
                arg_types.append(at)
            return self._emit_invoke(callee, arg_types, expr.line, target_region)

        # Closed interface dispatch via inline tagged union!
        if recv_t.is_ref_union():
            udef = self.parent.unions[recv_t.struct_idx]
            if not udef.impl_structs:
                raise CompileError(f"Line {expr.line}: interface '{udef.name}' has no implementing structs")

            u_loc = self.alloc_local(recv_t)
            self.emit(Op.STORE_LOCAL, u_loc)

            # Evaluate call arguments once into temp locals
            arg_locs: list[tuple[int, ValueType]] = []
            for aexpr in expr.args:
                at = self.compile_expr(aexpr)
                aloc = self.alloc_local(at)
                self.emit(Op.STORE_LOCAL, aloc)
                arg_locs.append((aloc, at))

            end_jumps: list[int] = []
            res_types: list[ValueType] = []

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
                res_types = self._emit_invoke(callee, call_arg_types, expr.line, target_region)
                if not is_last:
                    end_jumps.append(self.emit(Op.JMP, 0))
                    self.code[skip_jmp].arg0 = len(self.code)

            end_pc = len(self.code)
            for ej in end_jumps:
                self.code[ej].arg0 = end_pc
            return res_types

        raise CompileError(f"Line {expr.line}: cannot call method '{expr.method}' on {recv_t}")


def compile_go(src: str) -> Module:
    """Compile Go-subset source code into a verified zero-GC GVM Module."""
    return GoToGVMCompiler().compile(src)
