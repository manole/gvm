package gvm.compiler;

import gvm.compiler.Bytecode.CompileException;

import java.util.*;

/**
 * Lexer, AST, and recursive-descent parser for the zero-GC Java (.jless) language subset.
 */
public final class Parser {
    // -----------------------------------------------------------------------
    // Tokens & Lexer
    // -----------------------------------------------------------------------

    public record Token(String kind, String value, int line) {}

    private static final Set<String> KEYWORDS = Set.of(
            "package", "import", "public", "private", "protected", "static", "final",
            "sealed", "permits", "class", "record", "interface", "implements",
            "void", "var", "new", "this", "return",
            "if", "else", "for", "while", "switch", "case", "default",
            "break", "continue", "try", "finally",
            "true", "false", "long", "int", "double", "boolean"
    );

    private static final Set<String> MODIFIERS = Set.of(
            "public", "private", "protected", "static", "final", "sealed", "non-sealed"
    );

    private static final Set<String> MULTI_OPS = Set.of(
            "==", "!=", "<=", ">=", "&&", "||", "++", "--", "+=", "-=", "->"
    );

    private static final String SINGLE_CHARS = "+-*/%<>=!&|^()[]{};,.:";

    public static List<Token> tokenize(String src) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = src.length();
        int line = 1;
        while (i < n) {
            char ch = src.charAt(i);
            if (ch == '\n') { line++; i++; continue; }
            if (ch == ' ' || ch == '\t' || ch == '\r') { i++; continue; }
            if (ch == '/' && i + 1 < n && src.charAt(i + 1) == '/') {
                while (i < n && src.charAt(i) != '\n') i++;
                continue;
            }
            if (ch == '/' && i + 1 < n && src.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(src.charAt(i) == '*' && src.charAt(i + 1) == '/')) {
                    if (src.charAt(i) == '\n') line++;
                    i++;
                }
                if (i + 1 >= n) throw new CompileException("Line " + line + ": unterminated block comment");
                i += 2;
                continue;
            }
            if (ch == '"') {
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < n && src.charAt(i) != '"') {
                    if (src.charAt(i) == '\\' && i + 1 < n) {
                        char esc = src.charAt(i + 1);
                        sb.append(switch (esc) {
                            case 'n' -> '\n';
                            case 't' -> '\t';
                            case '"' -> '"';
                            case '\\' -> '\\';
                            default -> esc;
                        });
                        i += 2;
                    } else {
                        sb.append(src.charAt(i));
                        i++;
                    }
                }
                if (i >= n) throw new CompileException("Line " + line + ": unterminated string literal");
                i++;
                tokens.add(new Token("STRING", sb.toString(), line));
                continue;
            }
            if (Character.isDigit(ch)) {
                int start = i;
                boolean hasUnderscore = false;
                while (i < n) {
                    char d = src.charAt(i);
                    if (d == '_') hasUnderscore = true;
                    else if (d < '0' || d > '9') break;
                    i++;
                }
                if (i + 1 < n && src.charAt(i) == '.' && Character.isDigit(src.charAt(i + 1))) {
                    i++;
                    while (i < n) {
                        char d = src.charAt(i);
                        if (d == '_') hasUnderscore = true;
                        else if (d < '0' || d > '9') break;
                        i++;
                    }
                    String num = src.substring(start, i);
                    if (hasUnderscore) num = num.replace("_", "");
                    if (i < n && (src.charAt(i) == 'd' || src.charAt(i) == 'D')) i++;
                    tokens.add(new Token("FLOAT", num, line));
                } else {
                    String num = src.substring(start, i);
                    if (hasUnderscore) num = num.replace("_", "");
                    if (i < n && (src.charAt(i) == 'L' || src.charAt(i) == 'l')) i++;
                    tokens.add(new Token("INT", num, line));
                }
                continue;
            }
            if (Character.isLetter(ch) || ch == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(src.charAt(i)) || src.charAt(i) == '_')) i++;
                String word = src.substring(start, i);
                if (word.equals("non") && i + 7 <= n && src.startsWith("-sealed", i)) {
                    i += 7;
                    tokens.add(new Token("non-sealed", "non-sealed", line));
                    continue;
                }
                tokens.add(new Token(KEYWORDS.contains(word) ? word : "IDENT", word, line));
                continue;
            }
            if (i + 1 < n) {
                String two = src.substring(i, i + 2);
                if (MULTI_OPS.contains(two)) {
                    tokens.add(new Token(two, two, line));
                    i += 2;
                    continue;
                }
            }
            if (SINGLE_CHARS.indexOf(ch) >= 0) {
                String s = String.valueOf(ch);
                tokens.add(new Token(s, s, line));
                i++;
                continue;
            }
            throw new CompileException("Line " + line + ": unexpected character '" + ch + "'");
        }
        tokens.add(new Token("EOF", "", line));
        return tokens;
    }

    // -----------------------------------------------------------------------
    // AST Nodes
    // -----------------------------------------------------------------------

    public record TypeAst(String name, List<TypeAst> typeArgs, boolean isArray) {
        public boolean isList() { return name.equals("ArrayList") || name.equals("List"); }
        public boolean isMap() { return name.equals("HashMap") || name.equals("Map"); }
    }

    public record ParamAst(String name, TypeAst typ) {}
    public record FieldDeclAst(String name, TypeAst typ, int line) {}
    public record ConstructorDecl(String className, List<ParamAst> params, List<Stmt> body, int line) {}
    public record MethodDecl(String name, String ownerClass, boolean isStatic, List<String> typeParams, List<ParamAst> params, TypeAst retType, List<Stmt> body, int line) {}
    public record ClassDecl(String name, boolean isRecord, List<String> typeParams, List<String> implementsList, List<FieldDeclAst> fields, List<ConstructorDecl> constructors, List<MethodDecl> methods, int line) {}
    public record InterfaceMethodAst(String name, List<ParamAst> params, TypeAst retType) {}
    public record InterfaceDecl(String name, boolean isSealed, List<String> permits, List<InterfaceMethodAst> methods, int line) {}
    public record Program(List<ClassDecl> classes, List<InterfaceDecl> interfaces) {}

    public sealed interface Stmt { int line(); }
    public record VarDeclStmt(String name, TypeAst typ, Expr init, int line) implements Stmt {}
    public record AssignStmt(Expr target, String op, Expr value, int line) implements Stmt {}
    public record IncDecStmt(Expr target, String op, int line) implements Stmt {}
    public record ReturnStmt(Expr value, int line) implements Stmt {}
    public record IfStmt(Expr cond, List<Stmt> thenBody, List<Stmt> elseBody, int line) implements Stmt {}
    public record WhileStmt(Expr cond, List<Stmt> body, int line) implements Stmt {}
    public record ForStmt(Stmt init, Expr cond, Stmt post, List<Stmt> body, int line) implements Stmt {}
    public record ForEachStmt(TypeAst elemType, String varName, Expr iterable, List<Stmt> body, int line) implements Stmt {}
    public record SwitchCase(List<Expr> exprs, List<Stmt> body) {}
    public record SwitchStmt(Expr expr, List<SwitchCase> cases, int line) implements Stmt {}
    public record TryFinallyStmt(List<Stmt> tryBody, List<Stmt> finallyBody, int line) implements Stmt {}
    public record BreakStmt(int line) implements Stmt {}
    public record ContinueStmt(int line) implements Stmt {}
    public record ExprStmt(Expr expr, int line) implements Stmt {}

    public sealed interface Expr { int line(); }
    public record IntLit(long value, int line) implements Expr {}
    public record FloatLit(double value, int line) implements Expr {}
    public record BoolLit(boolean value, int line) implements Expr {}
    public record StrLit(String value, int line) implements Expr {}
    public record IdentExpr(String name, int line) implements Expr {}
    public record ThisExpr(int line) implements Expr {}
    public record UnaryExpr(String op, Expr operand, int line) implements Expr {}
    public record CastExpr(String targetType, Expr operand, int line) implements Expr {}
    public record BinaryExpr(String op, Expr left, Expr right, int line) implements Expr {}
    public record CallExpr(String callee, List<TypeAst> typeArgs, List<Expr> args, int line) implements Expr {}
    public record MethodCallExpr(Expr target, String method, List<TypeAst> typeArgs, List<Expr> args, int line) implements Expr {}
    public record FieldExpr(Expr target, String field, int line) implements Expr {}
    public record NewExpr(TypeAst typ, List<Expr> args, int line) implements Expr {}

    // -----------------------------------------------------------------------
    // Recursive-Descent Parser
    // -----------------------------------------------------------------------

    private final List<Token> tokens;
    private int pos = 0;
    private final List<ClassDecl> classes = new ArrayList<>();
    private final List<InterfaceDecl> interfaces = new ArrayList<>();

    public Parser(List<Token> tokens) {
        this.tokens = tokens;
    }

    public static Program parse(String src) {
        return new Parser(tokenize(src)).parseProgram();
    }

    private Token cur() { return tokens.get(pos); }
    private Token peek(int off) { return tokens.get(Math.min(pos + off, tokens.size() - 1)); }

    private Token eat(String kind) {
        Token t = cur();
        if (!t.kind().equals(kind)) {
            throw new CompileException("Line " + t.line() + ": expected '" + kind + "', got '" + t.value() + "' (" + t.kind() + ")");
        }
        pos++;
        return t;
    }

    private boolean match(String kind) {
        if (cur().kind().equals(kind)) {
            pos++;
            return true;
        }
        return false;
    }

    private Set<String> eatModifiers() {
        Set<String> mods = new HashSet<>();
        while (MODIFIERS.contains(cur().kind())) {
            mods.add(cur().kind());
            pos++;
        }
        return mods;
    }

    private Program parseProgram() {
        if (match("package")) {
            while (!cur().kind().equals(";") && !cur().kind().equals("EOF")) pos++;
            eat(";");
        }
        while (match("import")) {
            while (!cur().kind().equals(";") && !cur().kind().equals("EOF")) pos++;
            eat(";");
        }
        while (!cur().kind().equals("EOF")) {
            if (match(";")) continue;
            Set<String> mods = eatModifiers();
            Token tok = cur();
            switch (tok.kind()) {
                case "interface" -> interfaces.add(parseInterfaceDecl(mods));
                case "record" -> classes.add(parseRecordDecl());
                case "class" -> classes.add(parseClassDecl());
                default -> throw new CompileException("Line " + tok.line() + ": unexpected top-level token '" + tok.value() + "'");
            }
        }
        return new Program(classes, interfaces);
    }

    private static boolean isTypeStart(String kind) {
        return switch (kind) {
            case "void", "long", "int", "double", "boolean", "IDENT" -> true;
            default -> false;
        };
    }

    private static boolean isSwitchCaseEnd(String kind) {
        return switch (kind) {
            case "case", "default", "}", "EOF" -> true;
            default -> false;
        };
    }

    private static boolean isAssignOp(String kind) {
        return kind.equals("=") || kind.equals("+=") || kind.equals("-=");
    }

    private static boolean isCmpOp(String kind) {
        return switch (kind) {
            case "==", "!=", "<", "<=", ">", ">=" -> true;
            default -> false;
        };
    }

    private static boolean isMulOp(String kind) {
        return kind.equals("*") || kind.equals("/") || kind.equals("%");
    }

    private static boolean isCastType(String kind) {
        return kind.equals("double") || kind.equals("long") || kind.equals("int");
    }

    private TypeAst parseType() {
        Token tok = cur();
        String name;
        if (isTypeStart(tok.kind())) {
            name = tok.value();
            pos++;
        } else {
            throw new CompileException("Line " + tok.line() + ": expected type name, got '" + tok.value() + "'");
        }
        List<TypeAst> typeArgs = new ArrayList<>();
        if (match("<")) {
            if (!match(">")) {
                typeArgs.add(parseType());
                while (match(",")) {
                    typeArgs.add(parseType());
                }
                eat(">");
            }
        }
        boolean isArray = false;
        if (cur().kind().equals("[") && peek(1).kind().equals("]")) {
            pos += 2;
            isArray = true;
        }
        return new TypeAst(name, typeArgs, isArray);
    }

    private record TypeProbe(TypeAst type, int newPos) {}

    private TypeProbe tryParseTypeAhead() {
        int saved = pos;
        try {
            if (!isTypeStart(cur().kind())) {
                return null;
            }
            TypeAst t = parseType();
            int nextPos = pos;
            pos = saved;
            return new TypeProbe(t, nextPos);
        } catch (CompileException e) {
            pos = saved;
            return null;
        }
    }

    private List<ParamAst> parseParamList() {
        eat("(");
        List<ParamAst> params = new ArrayList<>();
        while (!cur().kind().equals(")")) {
            eatModifiers();
            TypeAst pt = parseType();
            String pname = eat("IDENT").value();
            params.add(new ParamAst(pname, pt));
            if (!match(",")) break;
        }
        eat(")");
        return params;
    }

    private InterfaceDecl parseInterfaceDecl(Set<String> mods) {
        Token tok = eat("interface");
        String name = eat("IDENT").value();
        List<String> permits = new ArrayList<>();
        if (match("permits")) {
            permits.add(eat("IDENT").value());
            while (match(",")) permits.add(eat("IDENT").value());
        }
        eat("{");
        List<InterfaceMethodAst> methods = new ArrayList<>();
        while (!cur().kind().equals("}")) {
            if (match(";")) continue;
            eatModifiers();
            TypeAst rt = parseType();
            String mname = eat("IDENT").value();
            List<ParamAst> params = parseParamList();
            eat(";");
            methods.add(new InterfaceMethodAst(mname, params, rt));
        }
        eat("}");
        return new InterfaceDecl(name, mods.contains("sealed"), permits, methods, tok.line());
    }

    private List<String> parseTypeParamDecl() {
        List<String> tparams = new ArrayList<>();
        if (match("<")) {
            tparams.add(eat("IDENT").value());
            while (match(",")) {
                tparams.add(eat("IDENT").value());
            }
            eat(">");
        }
        return tparams;
    }

    private ClassDecl parseRecordDecl() {
        Token tok = eat("record");
        String name = eat("IDENT").value();
        List<String> typeParams = parseTypeParamDecl();
        List<ParamAst> params = parseParamList();
        List<FieldDeclAst> fields = new ArrayList<>();
        for (ParamAst p : params) fields.add(new FieldDeclAst(p.name(), p.typ(), tok.line()));
        List<String> impls = new ArrayList<>();
        if (match("implements")) {
            impls.add(eat("IDENT").value());
            while (match(",")) impls.add(eat("IDENT").value());
        }
        eat("{");
        List<MethodDecl> methods = new ArrayList<>();
        while (!cur().kind().equals("}")) {
            if (match(";")) continue;
            Set<String> mods = eatModifiers();
            List<String> mTypeParams = parseTypeParamDecl();
            TypeAst rt = parseType();
            String mname = eat("IDENT").value();
            List<ParamAst> mparams = parseParamList();
            List<Stmt> body = parseBlock();
            methods.add(new MethodDecl(mname, name, mods.contains("static"), mTypeParams, mparams, rt, body, tok.line()));
        }
        eat("}");
        List<Stmt> ctorBody = new ArrayList<>();
        for (FieldDeclAst f : fields) {
            ctorBody.add(new AssignStmt(new FieldExpr(new ThisExpr(tok.line()), f.name(), tok.line()), "=", new IdentExpr(f.name(), tok.line()), tok.line()));
        }
        return new ClassDecl(name, true, typeParams, impls, fields, List.of(new ConstructorDecl(name, params, ctorBody, tok.line())), methods, tok.line());
    }

    private ClassDecl parseClassDecl() {
        Token tok = eat("class");
        String name = eat("IDENT").value();
        List<String> typeParams = parseTypeParamDecl();
        List<String> impls = new ArrayList<>();
        if (match("implements")) {
            impls.add(eat("IDENT").value());
            while (match(",")) impls.add(eat("IDENT").value());
        }
        eat("{");
        List<FieldDeclAst> fields = new ArrayList<>();
        List<ConstructorDecl> ctors = new ArrayList<>();
        List<MethodDecl> methods = new ArrayList<>();

        while (!cur().kind().equals("}")) {
            if (match(";")) continue;
            int memberLine = cur().line();
            Set<String> mods = eatModifiers();
            if (cur().kind().equals("interface")) { interfaces.add(parseInterfaceDecl(mods)); continue; }
            if (cur().kind().equals("record")) { classes.add(parseRecordDecl()); continue; }
            if (cur().kind().equals("class")) { classes.add(parseClassDecl()); continue; }

            if (cur().kind().equals("IDENT") && cur().value().equals(name) && peek(1).kind().equals("(")) {
                pos++;
                List<ParamAst> cparams = parseParamList();
                List<Stmt> cbody = parseBlock();
                ctors.add(new ConstructorDecl(name, cparams, cbody, memberLine));
                continue;
            }

            List<String> mTypeParams = parseTypeParamDecl();
            TypeAst mtype = parseType();
            String mname = eat("IDENT").value();
            if (cur().kind().equals("(")) {
                List<ParamAst> mparams = parseParamList();
                List<Stmt> mbody = parseBlock();
                methods.add(new MethodDecl(mname, name, mods.contains("static"), mTypeParams, mparams, mtype, mbody, memberLine));
            } else {
                eat(";");
                fields.add(new FieldDeclAst(mname, mtype, memberLine));
            }
        }
        eat("}");
        return new ClassDecl(name, false, typeParams, impls, fields, ctors, methods, tok.line());
    }

    private List<Stmt> parseBlock() {
        eat("{");
        List<Stmt> stmts = new ArrayList<>();
        while (!cur().kind().equals("}")) {
            if (match(";")) continue;
            stmts.add(parseStmt());
        }
        eat("}");
        return stmts;
    }

    private Stmt parseStmt() {
        Token tok = cur();
        return switch (tok.kind()) {
            case "return" -> parseReturnStmt();
            case "if" -> parseIfStmt();
            case "while" -> parseWhileStmt();
            case "for" -> parseForStmt();
            case "switch" -> parseSwitchStmt();
            case "try" -> parseTryStmt();
            case "break" -> { pos++; eat(";"); yield new BreakStmt(tok.line()); }
            case "continue" -> { pos++; eat(";"); yield new ContinueStmt(tok.line()); }
            default -> {
                Stmt s = parseSimpleStmt();
                eat(";");
                yield s;
            }
        };
    }

    private ReturnStmt parseReturnStmt() {
        Token tok = eat("return");
        if (match(";")) return new ReturnStmt(null, tok.line());
        Expr val = parseExpr();
        eat(";");
        return new ReturnStmt(val, tok.line());
    }

    private IfStmt parseIfStmt() {
        Token tok = eat("if");
        eat("(");
        Expr cond = parseExpr();
        eat(")");
        List<Stmt> thenBody = cur().kind().equals("{") ? parseBlock() : List.of(parseStmt());
        List<Stmt> elseBody = List.of();
        if (match("else")) {
            if (cur().kind().equals("if")) elseBody = List.of(parseIfStmt());
            else if (cur().kind().equals("{")) elseBody = parseBlock();
            else elseBody = List.of(parseStmt());
        }
        return new IfStmt(cond, thenBody, elseBody, tok.line());
    }

    private WhileStmt parseWhileStmt() {
        Token tok = eat("while");
        eat("(");
        Expr cond = parseExpr();
        eat(")");
        return new WhileStmt(cond, parseBlock(), tok.line());
    }

    private Stmt parseForStmt() {
        Token tok = eat("for");
        eat("(");
        int saved = pos;
        match("final");
        if (match("var")) {
            if (cur().kind().equals("IDENT") && peek(1).kind().equals(":")) {
                String vname = eat("IDENT").value();
                eat(":");
                Expr iter = parseExpr();
                eat(")");
                return new ForEachStmt(null, vname, iter, parseBlock(), tok.line());
            }
        } else {
            TypeProbe probe = tryParseTypeAhead();
            if (probe != null) {
                pos = probe.newPos();
                if (cur().kind().equals("IDENT") && peek(1).kind().equals(":")) {
                    String vname = eat("IDENT").value();
                    eat(":");
                    Expr iter = parseExpr();
                    eat(")");
                    return new ForEachStmt(probe.type(), vname, iter, parseBlock(), tok.line());
                }
            }
        }
        pos = saved;

        Stmt init = cur().kind().equals(";") ? null : parseSimpleStmt();
        eat(";");
        Expr cond = cur().kind().equals(";") ? null : parseExpr();
        eat(";");
        Stmt post = cur().kind().equals(")") ? null : parseSimpleStmt();
        eat(")");
        return new ForStmt(init, cond, post, parseBlock(), tok.line());
    }

    private SwitchStmt parseSwitchStmt() {
        Token tok = eat("switch");
        eat("(");
        Expr expr = parseExpr();
        eat(")");
        eat("{");
        List<SwitchCase> cases = new ArrayList<>();
        while (!cur().kind().equals("}")) {
            if (match("case")) {
                List<Expr> cexprs = new ArrayList<>();
                cexprs.add(parseExpr());
                while (match(",")) cexprs.add(parseExpr());
                List<Stmt> cbody = new ArrayList<>();
                if (match("->")) {
                    cbody.addAll(cur().kind().equals("{") ? parseBlock() : List.of(parseStmt()));
                } else {
                    eat(":");
                    while (!isSwitchCaseEnd(cur().kind())) {
                        cbody.add(parseStmt());
                    }
                }
                cases.add(new SwitchCase(cexprs, cbody));
            } else if (match("default")) {
                List<Stmt> cbody = new ArrayList<>();
                if (match("->")) {
                    cbody.addAll(cur().kind().equals("{") ? parseBlock() : List.of(parseStmt()));
                } else {
                    eat(":");
                    while (!isSwitchCaseEnd(cur().kind())) {
                        cbody.add(parseStmt());
                    }
                }
                cases.add(new SwitchCase(List.of(), cbody));
            } else {
                throw new CompileException("Line " + cur().line() + ": expected 'case' or 'default'");
            }
        }
        eat("}");
        return new SwitchStmt(expr, cases, tok.line());
    }

    private TryFinallyStmt parseTryStmt() {
        Token tok = eat("try");
        List<Stmt> tb = parseBlock();
        eat("finally");
        List<Stmt> fb = parseBlock();
        return new TryFinallyStmt(tb, fb, tok.line());
    }

    private Stmt parseSimpleStmt() {
        Token tok = cur();
        int saved = pos;
        match("final");
        if (match("var")) {
            String vname = eat("IDENT").value();
            eat("=");
            return new VarDeclStmt(vname, null, parseExpr(), tok.line());
        }
        TypeProbe probe = tryParseTypeAhead();
        if (probe != null && tokens.get(probe.newPos()).kind().equals("IDENT")) {
            pos = probe.newPos();
            String vname = eat("IDENT").value();
            Expr init = match("=") ? parseExpr() : null;
            return new VarDeclStmt(vname, probe.type(), init, tok.line());
        }
        pos = saved;

        Expr target = parseExpr();
        if (isAssignOp(cur().kind())) {
            String op = cur().kind();
            pos++;
            return new AssignStmt(target, op, parseExpr(), tok.line());
        }
        if (cur().kind().equals("++") || cur().kind().equals("--")) {
            String op = cur().kind();
            pos++;
            return new IncDecStmt(target, op, tok.line());
        }
        return new ExprStmt(target, tok.line());
    }

    private Expr parseExpr() { return parseOr(); }

    private Expr parseOr() {
        Expr left = parseAnd();
        while (match("||")) left = new BinaryExpr("||", left, parseAnd(), left.line());
        return left;
    }

    private Expr parseAnd() {
        Expr left = parseBitOr();
        while (match("&&")) left = new BinaryExpr("&&", left, parseBitOr(), left.line());
        return left;
    }

    private Expr parseBitOr() {
        Expr left = parseBitXor();
        while (match("|")) left = new BinaryExpr("|", left, parseBitXor(), left.line());
        return left;
    }

    private Expr parseBitXor() {
        Expr left = parseBitAnd();
        while (match("^")) left = new BinaryExpr("^", left, parseBitAnd(), left.line());
        return left;
    }

    private Expr parseBitAnd() {
        Expr left = parseCmp();
        while (match("&")) left = new BinaryExpr("&", left, parseCmp(), left.line());
        return left;
    }

    private Expr parseCmp() {
        Expr left = parseShift();
        while (isCmpOp(cur().kind())) {
            // Do not treat `<<`, `>>`, `>>>` as relational `<` or `>`
            if (cur().kind().equals("<") && peek(1).kind().equals("<")) break;
            if (cur().kind().equals(">") && peek(1).kind().equals(">")) break;
            String op = cur().kind();
            pos++;
            left = new BinaryExpr(op, left, parseShift(), left.line());
        }
        return left;
    }

    private Expr parseShift() {
        Expr left = parseAdd();
        while (true) {
            if (cur().kind().equals("<") && peek(1).kind().equals("<")) {
                pos += 2;
                left = new BinaryExpr("<<", left, parseAdd(), left.line());
            } else if (cur().kind().equals(">") && peek(1).kind().equals(">") && peek(2).kind().equals(">")) {
                pos += 3;
                left = new BinaryExpr(">>>", left, parseAdd(), left.line());
            } else if (cur().kind().equals(">") && peek(1).kind().equals(">")) {
                pos += 2;
                left = new BinaryExpr(">>", left, parseAdd(), left.line());
            } else {
                break;
            }
        }
        return left;
    }

    private Expr parseAdd() {
        Expr left = parseMul();
        while (cur().kind().equals("+") || cur().kind().equals("-")) {
            String op = cur().kind();
            pos++;
            left = new BinaryExpr(op, left, parseMul(), left.line());
        }
        return left;
    }

    private Expr parseMul() {
        Expr left = parseUnary();
        while (isMulOp(cur().kind())) {
            String op = cur().kind();
            pos++;
            left = new BinaryExpr(op, left, parseUnary(), left.line());
        }
        return left;
    }

    private Expr parseUnary() {
        Token tok = cur();
        if (tok.kind().equals("-") || tok.kind().equals("!")) {
            pos++;
            return new UnaryExpr(tok.kind(), parseUnary(), tok.line());
        }
        if (tok.kind().equals("(")
                && isCastType(peek(1).kind())
                && peek(2).kind().equals(")")) {
            String targetType = peek(1).value();
            pos += 3;
            return new CastExpr(targetType, parseUnary(), tok.line());
        }
        return parsePostfix();
    }

    private Expr parsePostfix() {
        Expr expr = parsePrimary();
        while (match(".")) {
            List<TypeAst> explicitTypeArgs = List.of();
            if (match("<")) {
                explicitTypeArgs = new ArrayList<>();
                explicitTypeArgs.add(parseType());
                while (match(",")) explicitTypeArgs.add(parseType());
                eat(">");
            }
            String fname = eat("IDENT").value();
            if (match("(")) {
                expr = new MethodCallExpr(expr, fname, explicitTypeArgs, parseArgList(), expr.line());
            } else {
                expr = new FieldExpr(expr, fname, expr.line());
            }
        }
        return expr;
    }

    private List<Expr> parseArgList() {
        List<Expr> args = new ArrayList<>();
        while (!cur().kind().equals(")")) {
            args.add(parseExpr());
            if (!match(",")) break;
        }
        eat(")");
        return args;
    }

    private Expr parsePrimary() {
        Token tok = cur();
        switch (tok.kind()) {
            case "INT" -> { pos++; return new IntLit(Long.parseLong(tok.value()), tok.line()); }
            case "FLOAT" -> { pos++; return new FloatLit(Double.parseDouble(tok.value()), tok.line()); }
            case "STRING" -> { pos++; return new StrLit(tok.value(), tok.line()); }
            case "true" -> { pos++; return new BoolLit(true, tok.line()); }
            case "false" -> { pos++; return new BoolLit(false, tok.line()); }
            case "this" -> { pos++; return new ThisExpr(tok.line()); }
            case "new" -> {
                pos++;
                TypeAst t = parseType();
                eat("(");
                return new NewExpr(t, parseArgList(), tok.line());
            }
            case "(" -> {
                pos++;
                Expr e = parseExpr();
                eat(")");
                return e;
            }
            case "IDENT" -> {
                String name = eat("IDENT").value();
                if (match("(")) return new CallExpr(name, List.of(), parseArgList(), tok.line());
                return new IdentExpr(name, tok.line());
            }
            default -> throw new CompileException("Line " + tok.line() + ": unexpected token '" + tok.value() + "'");
        }
    }
}
