package gvm.compiler;

import gvm.compiler.Bytecode.CompileException;
import gvm.compiler.Parser.*;

import java.util.*;

/**
 * Compile-time monomorphization pass for user-defined zero-GC generics in .jless.
 *
 * Supports:
 * - Generic value classes & records: `class Box<T>`, `record Pair<K, V>(K k, V v)`, `class ListNode<T>`
 * - Nested generic types: `ArrayList<ListNode<Point>>`, `Box<Pair<Long, Double>>`
 * - Diamond operator on generic constructors: `Box<Long> b = new Box<>(42)`, `nodes.add(new ListNode<>(...))`
 * - Generic static methods with automatic type inference or explicit type arguments:
 *     `static <T> ArrayList<T> reverse(ArrayList<T> src)`
 */
public final class Monomorphizer {
    private final Map<String, ClassDecl> genericClasses = new LinkedHashMap<>();
    private final Map<String, ClassDecl> specializedClasses = new LinkedHashMap<>();
    private final Map<String, MethodDecl> genericStaticMethods = new LinkedHashMap<>(); // "Owner#name" -> template
    private final Map<String, MethodDecl> genericUnqualified = new LinkedHashMap<>();   // "name" -> template
    private final Map<String, MethodDecl> specializedMethods = new LinkedHashMap<>();   // "Owner#mangled" -> concrete
    private final Map<String, String> ownerOfSpecializedMethod = new LinkedHashMap<>();
    private final Deque<ClassDecl> classQueue = new ArrayDeque<>();
    private final Deque<MethodDecl> methodQueue = new ArrayDeque<>();
    private final Map<TypeAst, TypeAst> emptyEnvNormCache = new HashMap<>();

    public static Program monomorphize(Program prog) {
        return new Monomorphizer().run(prog);
    }

    private Program run(Program prog) {
        List<ClassDecl> concreteClasses = new ArrayList<>();
        for (ClassDecl cd : prog.classes()) {
            if (!cd.typeParams().isEmpty()) {
                genericClasses.put(cd.name(), cd);
            } else {
                concreteClasses.add(cd);
            }
        }

        // Extract generic static methods from concrete classes
        List<ClassDecl> strippedConcrete = new ArrayList<>();
        for (ClassDecl cd : concreteClasses) {
            List<MethodDecl> nonGenericMethods = new ArrayList<>();
            for (MethodDecl m : cd.methods()) {
                if (!m.typeParams().isEmpty()) {
                    if (!m.isStatic()) {
                        throw new CompileException("Line " + m.line() + ": generic instance methods are not yet supported; put type parameters on the class or make the method static");
                    }
                    genericStaticMethods.put(cd.name() + "#" + m.name(), m);
                    genericUnqualified.putIfAbsent(m.name(), m);
                } else {
                    nonGenericMethods.add(m);
                }
            }
            strippedConcrete.add(new ClassDecl(
                    cd.name(), cd.isRecord(), List.of(), cd.implementsList(),
                    cd.fields(), cd.constructors(), nonGenericMethods, cd.line()
            ));
        }

        // Rewrite all concrete classes (discovering generic class & method instantiations)
        List<ClassDecl> rewrittenConcrete = new ArrayList<>();
        for (ClassDecl cd : strippedConcrete) {
            rewrittenConcrete.add(rewriteConcreteClass(cd));
        }

        // Fixed-point process any newly specialized generic classes & generic static methods
        while (!classQueue.isEmpty() || !methodQueue.isEmpty()) {
            while (!classQueue.isEmpty()) {
                ClassDecl sc = classQueue.removeFirst();
                specializedClasses.put(sc.name(), rewriteConcreteClass(sc));
            }
            while (!methodQueue.isEmpty()) {
                MethodDecl sm = methodQueue.removeFirst();
                MethodDecl rewritten = rewriteMethod(sm, sm.ownerClass(), Map.of());
                specializedMethods.put(sm.ownerClass() + "#" + sm.name(), rewritten);
            }
        }

        // Attach specialized static methods back onto their owning classes
        Map<String, List<MethodDecl>> methodsByOwner = new HashMap<>();
        for (Map.Entry<String, MethodDecl> e : specializedMethods.entrySet()) {
            String owner = ownerOfSpecializedMethod.get(e.getKey());
            methodsByOwner.computeIfAbsent(owner, k -> new ArrayList<>()).add(e.getValue());
        }
        List<ClassDecl> finalClasses = new ArrayList<>(rewrittenConcrete.size() + specializedClasses.size());
        for (ClassDecl cd : rewrittenConcrete) {
            List<MethodDecl> extra = methodsByOwner.get(cd.name());
            if (extra == null) {
                finalClasses.add(cd);
            } else {
                List<MethodDecl> allMethods = new ArrayList<>(cd.methods().size() + extra.size());
                allMethods.addAll(cd.methods());
                allMethods.addAll(extra);
                finalClasses.add(new ClassDecl(
                        cd.name(), cd.isRecord(), List.of(), cd.implementsList(),
                        cd.fields(), cd.constructors(), allMethods, cd.line()
                ));
            }
        }
        finalClasses.addAll(specializedClasses.values());

        return new Program(finalClasses, prog.interfaces());
    }

    private static String canonicalArgName(TypeAst t) {
        String base = switch (t.name()) {
            case "int", "long", "Integer", "Long" -> "Long";
            case "double", "Double" -> "Double";
            case "boolean", "Boolean" -> "Boolean";
            default -> t.name();
        };
        if (t.typeArgs().isEmpty()) return base;
        StringBuilder sb = new StringBuilder(base);
        for (TypeAst ta : t.typeArgs()) {
            sb.append('$').append(canonicalArgName(ta));
        }
        return sb.toString();
    }

    private static String mangle(String base, List<TypeAst> typeArgs) {
        StringBuilder sb = new StringBuilder(base);
        for (TypeAst ta : typeArgs) {
            sb.append('$').append(canonicalArgName(ta));
        }
        return sb.toString();
    }

    /**
     * Resolve any generic class reference inside `t` into its concrete mangled TypeAst,
     * triggering specialization of generic class templates on demand.
     */
    private TypeAst normalizeType(TypeAst t, Map<String, TypeAst> env) {
        if (t == null) return null;
        if (env.isEmpty()) {
            TypeAst cached = emptyEnvNormCache.get(t);
            if (cached != null) return cached;
        }
        if (env.containsKey(t.name())) {
            TypeAst bound = env.get(t.name());
            return normalizeType(bound, Map.of());
        }
        List<TypeAst> origArgs = t.typeArgs();
        List<TypeAst> normArgs;
        if (origArgs.isEmpty()) {
            normArgs = List.of();
        } else {
            normArgs = new ArrayList<>(origArgs.size());
            for (TypeAst a : origArgs) {
                normArgs.add(normalizeType(a, env));
            }
        }
        TypeAst result;
        if (genericClasses.containsKey(t.name())) {
            ClassDecl tmpl = genericClasses.get(t.name());
            if (normArgs.size() != tmpl.typeParams().size()) {
                throw new CompileException("Generic class '" + t.name() + "' expects " + tmpl.typeParams().size() + " type arguments, got " + normArgs.size());
            }
            String mangled = mangle(t.name(), normArgs);
            ensureClassSpecialized(tmpl, normArgs, mangled);
            result = new TypeAst(mangled, List.of(), t.isArray());
        } else {
            result = new TypeAst(t.name(), normArgs, t.isArray());
        }
        if (env.isEmpty()) emptyEnvNormCache.put(t, result);
        return result;
    }

    private void ensureClassSpecialized(ClassDecl tmpl, List<TypeAst> concreteArgs, String mangled) {
        if (specializedClasses.containsKey(mangled)) return;
        Map<String, TypeAst> subEnv = new HashMap<>();
        for (int i = 0; i < tmpl.typeParams().size(); i++) {
            subEnv.put(tmpl.typeParams().get(i), concreteArgs.get(i));
        }
        // Reserve entry to prevent infinite re-entry
        specializedClasses.put(mangled, null);

        List<FieldDeclAst> newFields = new ArrayList<>();
        for (FieldDeclAst f : tmpl.fields()) {
            newFields.add(new FieldDeclAst(f.name(), normalizeType(f.typ(), subEnv), f.line()));
        }
        List<ConstructorDecl> newCtors = new ArrayList<>();
        for (ConstructorDecl c : tmpl.constructors()) {
            List<ParamAst> cparams = new ArrayList<>();
            for (ParamAst p : c.params()) cparams.add(new ParamAst(p.name(), normalizeType(p.typ(), subEnv)));
            List<Stmt> cbody = substStmts(c.body(), subEnv);
            newCtors.add(new ConstructorDecl(mangled, cparams, cbody, c.line()));
        }
        List<MethodDecl> newMethods = new ArrayList<>();
        for (MethodDecl m : tmpl.methods()) {
            List<ParamAst> mparams = new ArrayList<>();
            for (ParamAst p : m.params()) mparams.add(new ParamAst(p.name(), normalizeType(p.typ(), subEnv)));
            TypeAst mrt = normalizeType(m.retType(), subEnv);
            List<Stmt> mbody = substStmts(m.body(), subEnv);
            newMethods.add(new MethodDecl(m.name(), mangled, m.isStatic(), List.of(), mparams, mrt, mbody, m.line()));
        }
        ClassDecl instantiated = new ClassDecl(
                mangled, tmpl.isRecord(), List.of(), tmpl.implementsList(),
                newFields, newCtors, newMethods, tmpl.line()
        );
        specializedClasses.put(mangled, instantiated);
        classQueue.addLast(instantiated);
    }

    private String ensureMethodSpecialized(MethodDecl tmpl, List<TypeAst> concreteArgs) {
        String mangledName = mangle(tmpl.name(), concreteArgs);
        String key = tmpl.ownerClass() + "#" + mangledName;
        if (specializedMethods.containsKey(key)) return mangledName;

        Map<String, TypeAst> subEnv = new HashMap<>();
        for (int i = 0; i < tmpl.typeParams().size(); i++) {
            subEnv.put(tmpl.typeParams().get(i), concreteArgs.get(i));
        }

        List<ParamAst> mparams = new ArrayList<>();
        for (ParamAst p : tmpl.params()) mparams.add(new ParamAst(p.name(), normalizeType(p.typ(), subEnv)));
        TypeAst mrt = normalizeType(tmpl.retType(), subEnv);
        List<Stmt> mbody = substStmts(tmpl.body(), subEnv);

        MethodDecl instantiated = new MethodDecl(
                mangledName, tmpl.ownerClass(), true, List.of(), mparams, mrt, mbody, tmpl.line()
        );
        specializedMethods.put(key, instantiated);
        ownerOfSpecializedMethod.put(key, tmpl.ownerClass());
        methodQueue.addLast(instantiated);
        return mangledName;
    }

    // -----------------------------------------------------------------------
    // Pure type-parameter substitution (used when instantiating templates)
    // -----------------------------------------------------------------------

    private List<Stmt> substStmts(List<Stmt> stmts, Map<String, TypeAst> env) {
        List<Stmt> out = new ArrayList<>(stmts.size());
        for (Stmt s : stmts) out.add(substStmt(s, env));
        return out;
    }

    private Stmt substStmt(Stmt s, Map<String, TypeAst> env) {
        if (s instanceof VarDeclStmt v) {
            TypeAst nt = normalizeType(v.typ(), env);
            Expr ni = substExpr(v.init(), env);
            // Diamond inference: `Box<Long> b = new Box<>(42)` or `ArrayList<Long> xs = new ArrayList<>()`
            if (ni instanceof NewExpr ne && ne.typ().typeArgs().isEmpty() && nt != null) {
                if (ne.typ().isList() && nt.isList()) {
                    ni = new NewExpr(nt, ne.args(), ne.line());
                } else if (genericClasses.containsKey(ne.typ().name()) && nt.name().startsWith(ne.typ().name() + "$")) {
                    ni = new NewExpr(nt, ne.args(), ne.line());
                }
            }
            return new VarDeclStmt(v.name(), nt, ni, v.line());
        }
        if (s instanceof AssignStmt a) return new AssignStmt(substExpr(a.target(), env), a.op(), substExpr(a.value(), env), a.line());
        if (s instanceof IncDecStmt id) return new IncDecStmt(substExpr(id.target(), env), id.op(), id.line());
        if (s instanceof ReturnStmt r) return new ReturnStmt(substExpr(r.value(), env), r.line());
        if (s instanceof IfStmt ifs) return new IfStmt(substExpr(ifs.cond(), env), substStmts(ifs.thenBody(), env), substStmts(ifs.elseBody(), env), ifs.line());
        if (s instanceof WhileStmt ws) return new WhileStmt(substExpr(ws.cond(), env), substStmts(ws.body(), env), ws.line());
        if (s instanceof ForStmt fs) {
            return new ForStmt(
                    fs.init() != null ? substStmt(fs.init(), env) : null,
                    substExpr(fs.cond(), env),
                    fs.post() != null ? substStmt(fs.post(), env) : null,
                    substStmts(fs.body(), env),
                    fs.line()
            );
        }
        if (s instanceof ForEachStmt fe) {
            return new ForEachStmt(normalizeType(fe.elemType(), env), fe.varName(), substExpr(fe.iterable(), env), substStmts(fe.body(), env), fe.line());
        }
        if (s instanceof SwitchStmt sw) {
            List<SwitchCase> ncases = new ArrayList<>();
            for (SwitchCase c : sw.cases()) {
                List<Expr> ce = new ArrayList<>();
                for (Expr e : c.exprs()) ce.add(substExpr(e, env));
                ncases.add(new SwitchCase(ce, substStmts(c.body(), env)));
            }
            return new SwitchStmt(substExpr(sw.expr(), env), ncases, sw.line());
        }
        if (s instanceof TryFinallyStmt tf) return new TryFinallyStmt(substStmts(tf.tryBody(), env), substStmts(tf.finallyBody(), env), tf.line());
        if (s instanceof ExprStmt es) return new ExprStmt(substExpr(es.expr(), env), es.line());
        return s;
    }

    private Expr substExpr(Expr e, Map<String, TypeAst> env) {
        if (e == null) return null;
        if (e instanceof UnaryExpr u) return new UnaryExpr(u.op(), substExpr(u.operand(), env), u.line());
        if (e instanceof CastExpr c) return new CastExpr(c.targetType(), substExpr(c.operand(), env), c.line());
        if (e instanceof BinaryExpr b) return new BinaryExpr(b.op(), substExpr(b.left(), env), substExpr(b.right(), env), b.line());
        if (e instanceof FieldExpr f) return new FieldExpr(substExpr(f.target(), env), f.field(), f.line());
        if (e instanceof CallExpr c) {
            List<TypeAst> nta = new ArrayList<>();
            for (TypeAst ta : c.typeArgs()) nta.add(normalizeType(ta, env));
            List<Expr> na = new ArrayList<>();
            for (Expr a : c.args()) na.add(substExpr(a, env));
            return new CallExpr(c.callee(), nta, na, c.line());
        }
        if (e instanceof MethodCallExpr mc) {
            List<TypeAst> nta = new ArrayList<>();
            for (TypeAst ta : mc.typeArgs()) nta.add(normalizeType(ta, env));
            List<Expr> na = new ArrayList<>();
            for (Expr a : mc.args()) na.add(substExpr(a, env));
            return new MethodCallExpr(substExpr(mc.target(), env), mc.method(), nta, na, mc.line());
        }
        if (e instanceof NewExpr ne) {
            List<Expr> na = new ArrayList<>();
            for (Expr a : ne.args()) na.add(substExpr(a, env));
            // Keep diamond `new Box<>()` intact for enclosing VarDeclStmt / add() to fill in
            TypeAst nt = (genericClasses.containsKey(ne.typ().name()) && ne.typ().typeArgs().isEmpty())
                    ? ne.typ()
                    : normalizeType(ne.typ(), env);
            return new NewExpr(nt, na, ne.line());
        }
        return e;
    }

    // -----------------------------------------------------------------------
    // Concrete AST Rewriter (resolves types, diamond ops, and generic calls)
    // -----------------------------------------------------------------------

    private ClassDecl rewriteConcreteClass(ClassDecl cd) {
        List<FieldDeclAst> newFields = new ArrayList<>();
        for (FieldDeclAst f : cd.fields()) {
            newFields.add(new FieldDeclAst(f.name(), normalizeType(f.typ(), Map.of()), f.line()));
        }
        List<ConstructorDecl> newCtors = new ArrayList<>();
        for (ConstructorDecl c : cd.constructors()) {
            List<ParamAst> cparams = new ArrayList<>();
            Map<String, TypeAst> varTypes = new HashMap<>();
            for (ParamAst p : c.params()) {
                TypeAst nt = normalizeType(p.typ(), Map.of());
                cparams.add(new ParamAst(p.name(), nt));
                varTypes.put(p.name(), nt);
            }
            newCtors.add(new ConstructorDecl(c.className(), cparams, rewriteStmts(c.body(), cd.name(), varTypes), c.line()));
        }
        List<MethodDecl> newMethods = new ArrayList<>();
        for (MethodDecl m : cd.methods()) {
            newMethods.add(rewriteMethod(m, cd.name(), Map.of()));
        }
        return new ClassDecl(cd.name(), cd.isRecord(), List.of(), cd.implementsList(), newFields, newCtors, newMethods, cd.line());
    }

    private MethodDecl rewriteMethod(MethodDecl m, String ownerClass, Map<String, TypeAst> env) {
        List<ParamAst> mparams = new ArrayList<>();
        Map<String, TypeAst> varTypes = new HashMap<>();
        for (ParamAst p : m.params()) {
            TypeAst nt = normalizeType(p.typ(), env);
            mparams.add(new ParamAst(p.name(), nt));
            varTypes.put(p.name(), nt);
        }
        TypeAst rt = normalizeType(m.retType(), env);
        List<Stmt> body = rewriteStmts(m.body(), ownerClass, varTypes);
        return new MethodDecl(m.name(), ownerClass, m.isStatic(), List.of(), mparams, rt, body, m.line());
    }

    private List<Stmt> rewriteStmts(List<Stmt> stmts, String ownerClass, Map<String, TypeAst> varTypes) {
        Map<String, TypeAst> scopeVars = new HashMap<>(varTypes);
        List<Stmt> out = new ArrayList<>(stmts.size());
        for (Stmt s : stmts) out.add(rewriteStmt(s, ownerClass, scopeVars));
        return out;
    }

    private Stmt rewriteStmt(Stmt s, String ownerClass, Map<String, TypeAst> varTypes) {
        if (s instanceof VarDeclStmt v) {
            TypeAst nt = normalizeType(v.typ(), Map.of());
            Expr ni = v.init();
            // Handle diamond `Box<Point> b = new Box<>(...)` before normalizing `new`
            if (ni instanceof NewExpr ne && ne.typ().typeArgs().isEmpty() && nt != null) {
                if (ne.typ().isList() && nt.isList()) {
                    ni = new NewExpr(nt, ne.args(), ne.line());
                } else if (genericClasses.containsKey(ne.typ().name()) && nt.name().startsWith(ne.typ().name() + "$")) {
                    ni = new NewExpr(nt, ne.args(), ne.line());
                }
            }
            ni = rewriteExpr(ni, ownerClass, varTypes);
            TypeAst effective = nt != null ? nt : inferExprType(ni, varTypes);
            if (effective != null) varTypes.put(v.name(), effective);
            return new VarDeclStmt(v.name(), nt, ni, v.line());
        }
        if (s instanceof AssignStmt a) {
            return new AssignStmt(rewriteExpr(a.target(), ownerClass, varTypes), a.op(), rewriteExpr(a.value(), ownerClass, varTypes), a.line());
        }
        if (s instanceof IncDecStmt id) return new IncDecStmt(rewriteExpr(id.target(), ownerClass, varTypes), id.op(), id.line());
        if (s instanceof ReturnStmt r) return new ReturnStmt(rewriteExpr(r.value(), ownerClass, varTypes), r.line());
        if (s instanceof IfStmt ifs) {
            return new IfStmt(
                    rewriteExpr(ifs.cond(), ownerClass, varTypes),
                    rewriteStmts(ifs.thenBody(), ownerClass, varTypes),
                    rewriteStmts(ifs.elseBody(), ownerClass, varTypes),
                    ifs.line()
            );
        }
        if (s instanceof WhileStmt ws) {
            return new WhileStmt(rewriteExpr(ws.cond(), ownerClass, varTypes), rewriteStmts(ws.body(), ownerClass, varTypes), ws.line());
        }
        if (s instanceof ForStmt fs) {
            Map<String, TypeAst> loopVars = new HashMap<>(varTypes);
            Stmt init = fs.init() != null ? rewriteStmt(fs.init(), ownerClass, loopVars) : null;
            Expr cond = rewriteExpr(fs.cond(), ownerClass, loopVars);
            Stmt post = fs.post() != null ? rewriteStmt(fs.post(), ownerClass, loopVars) : null;
            return new ForStmt(init, cond, post, rewriteStmts(fs.body(), ownerClass, loopVars), fs.line());
        }
        if (s instanceof ForEachStmt fe) {
            TypeAst et = normalizeType(fe.elemType(), Map.of());
            Expr it = rewriteExpr(fe.iterable(), ownerClass, varTypes);
            Map<String, TypeAst> loopVars = new HashMap<>(varTypes);
            if (et != null) loopVars.put(fe.varName(), et);
            return new ForEachStmt(et, fe.varName(), it, rewriteStmts(fe.body(), ownerClass, loopVars), fe.line());
        }
        if (s instanceof SwitchStmt sw) {
            Expr e = rewriteExpr(sw.expr(), ownerClass, varTypes);
            List<SwitchCase> ncases = new ArrayList<>();
            for (SwitchCase c : sw.cases()) {
                List<Expr> ce = new ArrayList<>();
                for (Expr x : c.exprs()) ce.add(rewriteExpr(x, ownerClass, varTypes));
                ncases.add(new SwitchCase(ce, rewriteStmts(c.body(), ownerClass, varTypes)));
            }
            return new SwitchStmt(e, ncases, sw.line());
        }
        if (s instanceof TryFinallyStmt tf) {
            return new TryFinallyStmt(rewriteStmts(tf.tryBody(), ownerClass, varTypes), rewriteStmts(tf.finallyBody(), ownerClass, varTypes), tf.line());
        }
        if (s instanceof ExprStmt es) return new ExprStmt(rewriteExpr(es.expr(), ownerClass, varTypes), es.line());
        return s;
    }

    private Expr rewriteExpr(Expr e, String ownerClass, Map<String, TypeAst> varTypes) {
        if (e == null) return null;
        if (e instanceof UnaryExpr u) return new UnaryExpr(u.op(), rewriteExpr(u.operand(), ownerClass, varTypes), u.line());
        if (e instanceof CastExpr c) return new CastExpr(c.targetType(), rewriteExpr(c.operand(), ownerClass, varTypes), c.line());
        if (e instanceof BinaryExpr b) return new BinaryExpr(b.op(), rewriteExpr(b.left(), ownerClass, varTypes), rewriteExpr(b.right(), ownerClass, varTypes), b.line());
        if (e instanceof FieldExpr f) return new FieldExpr(rewriteExpr(f.target(), ownerClass, varTypes), f.field(), f.line());
        if (e instanceof NewExpr ne) {
            List<Expr> na = new ArrayList<>();
            for (Expr a : ne.args()) na.add(rewriteExpr(a, ownerClass, varTypes));
            return new NewExpr(normalizeType(ne.typ(), Map.of()), na, ne.line());
        }
        if (e instanceof CallExpr c) {
            List<Expr> na = new ArrayList<>();
            for (Expr a : c.args()) na.add(rewriteExpr(a, ownerClass, varTypes));
            MethodDecl tmpl = genericStaticMethods.get(ownerClass + "#" + c.callee());
            if (tmpl == null) tmpl = genericUnqualified.get(c.callee());
            if (tmpl != null) {
                List<TypeAst> targs = resolveGenericMethodArgs(tmpl, c.typeArgs(), na, varTypes, c.line());
                String mangled = ensureMethodSpecialized(tmpl, targs);
                return new CallExpr(mangled, List.of(), na, c.line());
            }
            return new CallExpr(c.callee(), List.of(), na, c.line());
        }
        if (e instanceof MethodCallExpr mc) {
            Expr target = rewriteExpr(mc.target(), ownerClass, varTypes);
            List<Expr> rawArgs = mc.args();

            // Diamond inference inside `list.add(new ListNode<>(...))` or `list.set(i, new ListNode<>(...))`
            if ((mc.method().equals("add") || mc.method().equals("set")) && target instanceof IdentExpr id) {
                TypeAst listT = varTypes.get(id.name());
                if (listT != null && listT.isList() && !listT.typeArgs().isEmpty()) {
                    TypeAst elemT = listT.typeArgs().get(0);
                    int valArgIdx = mc.method().equals("add") ? 0 : 1;
                    if (valArgIdx < rawArgs.size() && rawArgs.get(valArgIdx) instanceof NewExpr ne
                            && ne.typ().typeArgs().isEmpty()
                            && genericClasses.containsKey(ne.typ().name())
                            && elemT.name().startsWith(ne.typ().name() + "$")) {
                        List<Expr> patched = new ArrayList<>(rawArgs);
                        patched.set(valArgIdx, new NewExpr(elemT, ne.args(), ne.line()));
                        rawArgs = patched;
                    }
                }
            }

            List<Expr> na = new ArrayList<>();
            for (Expr a : rawArgs) na.add(rewriteExpr(a, ownerClass, varTypes));

            // Static generic method call: `Owner.<Point>reverse(xs)` or `Owner.reverse(xs)`
            if (target instanceof IdentExpr id && !varTypes.containsKey(id.name())) {
                MethodDecl tmpl = genericStaticMethods.get(id.name() + "#" + mc.method());
                if (tmpl != null) {
                    List<TypeAst> targs = resolveGenericMethodArgs(tmpl, mc.typeArgs(), na, varTypes, mc.line());
                    String mangled = ensureMethodSpecialized(tmpl, targs);
                    return new MethodCallExpr(target, mangled, List.of(), na, mc.line());
                }
            }
            return new MethodCallExpr(target, mc.method(), List.of(), na, mc.line());
        }
        return e;
    }

    private List<TypeAst> resolveGenericMethodArgs(
            MethodDecl tmpl,
            List<TypeAst> explicitArgs,
            List<Expr> callArgs,
            Map<String, TypeAst> varTypes,
            int line
    ) {
        if (!explicitArgs.isEmpty()) {
            List<TypeAst> norm = new ArrayList<>();
            for (TypeAst ta : explicitArgs) norm.add(normalizeType(ta, Map.of()));
            return norm;
        }
        Map<String, TypeAst> inferred = new HashMap<>();
        Set<String> tparamSet = new HashSet<>(tmpl.typeParams());
        for (int i = 0; i < Math.min(tmpl.params().size(), callArgs.size()); i++) {
            TypeAst actual = inferExprType(callArgs.get(i), varTypes);
            if (actual != null) {
                unify(tmpl.params().get(i).typ(), actual, tparamSet, inferred);
            }
        }
        List<TypeAst> result = new ArrayList<>();
        for (String tp : tmpl.typeParams()) {
            TypeAst bound = inferred.get(tp);
            if (bound == null) {
                throw new CompileException("Line " + line + ": cannot infer type argument '" + tp + "' for generic method '" + tmpl.name() + "'");
            }
            result.add(normalizeType(bound, Map.of()));
        }
        return result;
    }

    private void unify(TypeAst pattern, TypeAst actual, Set<String> tparams, Map<String, TypeAst> bindings) {
        if (pattern == null || actual == null) return;
        if (tparams.contains(pattern.name())) {
            bindings.putIfAbsent(pattern.name(), actual);
            return;
        }
        // Match `ArrayList<...>` against `ArrayList<...>`
        if (pattern.isList() && actual.isList() && !pattern.typeArgs().isEmpty() && !actual.typeArgs().isEmpty()) {
            unify(pattern.typeArgs().get(0), actual.typeArgs().get(0), tparams, bindings);
            return;
        }
        // Match generic template pattern `ListNode<T>` against mangled concrete `ListNode$Point`
        if (genericClasses.containsKey(pattern.name()) && actual.name().startsWith(pattern.name() + "$")) {
            String suffix = actual.name().substring(pattern.name().length() + 1);
            String[] parts = suffix.split("\\$");
            if (parts.length == pattern.typeArgs().size()) {
                for (int i = 0; i < parts.length; i++) {
                    unify(pattern.typeArgs().get(i), new TypeAst(parts[i], List.of(), false), tparams, bindings);
                }
            }
            return;
        }
        if (pattern.name().equals(actual.name()) && pattern.typeArgs().size() == actual.typeArgs().size()) {
            for (int i = 0; i < pattern.typeArgs().size(); i++) {
                unify(pattern.typeArgs().get(i), actual.typeArgs().get(i), tparams, bindings);
            }
        }
    }

    private TypeAst inferExprType(Expr e, Map<String, TypeAst> varTypes) {
        if (e == null) return null;
        if (e instanceof IntLit) return new TypeAst("Long", List.of(), false);
        if (e instanceof FloatLit) return new TypeAst("Double", List.of(), false);
        if (e instanceof BoolLit) return new TypeAst("Boolean", List.of(), false);
        if (e instanceof StrLit) return new TypeAst("String", List.of(), false);
        if (e instanceof IdentExpr id) return varTypes.get(id.name());
        if (e instanceof NewExpr ne) return ne.typ();
        if (e instanceof MethodCallExpr mc && mc.method().equals("get")) {
            TypeAst recv = inferExprType(mc.target(), varTypes);
            if (recv != null && recv.isList() && !recv.typeArgs().isEmpty()) {
                return recv.typeArgs().get(0);
            }
        }
        return null;
    }
}
