package gvm.compiler;

import gvm.compiler.Bytecode.*;
import gvm.compiler.Bytecode.Module;
import gvm.compiler.Parser.*;

import java.util.*;

/**
 * Region inference, multi-stack coloring, lifetime checking, and GVM bytecode generation
 * for zero-GC Java (.jless) programs.
 */
public final class Codegen {
    private final List<StructDef> structs = new ArrayList<>();
    private final Map<String, Integer> structMap = new HashMap<>();
    private final Map<String, ClassDecl> classDecls = new HashMap<>();
    private final List<UnionDef> unions = new ArrayList<>();
    private final Map<String, Integer> unionMap = new HashMap<>();
    private final List<String> stringPool = new ArrayList<>();
    private final Map<String, Integer> stringMap = new HashMap<>();
    private final Map<String, FuncSig> funcSigs = new HashMap<>();
    private final Map<String, String> methods = new HashMap<>();        // "Class#method" -> mangled
    private final Map<String, String> constructors = new HashMap<>();   // "Class#arity" -> mangled
    private final Map<String, String> staticMethods = new HashMap<>();  // "Class#method" -> mangled
    private final Map<String, String> unqualifiedFuncs = new HashMap<>();

    private record FuncSig(
            int index,
            String name,
            int numRegions,
            int arenaRegion,
            String arenaParamName,
            List<ValueType> paramTypes,
            List<ValueType> returnTypes,
            int outRegion,
            List<Integer> scratchRegions
    ) {}

    private record WorkItem(
            String mangledName,
            String ownerClass,
            boolean isInstance,
            List<ParamAst> params,
            TypeAst retType,
            List<Stmt> body,
            int line
    ) {}

    public static Module compile(String src) {
        return compile(src, true);
    }

    static Module compile(String src, boolean verify) {
        return new Codegen().compileProgram(Monomorphizer.monomorphize(Parser.parse(src)), verify);
    }

    private int internString(String s) {
        return stringMap.computeIfAbsent(s, k -> {
            int idx = stringPool.size();
            stringPool.add(k);
            return idx;
        });
    }

    private ValueType resolveType(TypeAst t, int region, boolean inlineField) {
        if (t.isArray()) {
            throw new CompileException("Arrays ('" + t.name() + "[]') are not supported; use ArrayList<T> on a Data Stack");
        }
        if (t.name().equals("void")) return ValueType.voidType();
        if (t.isMap()) {
            if (!t.typeArgs().isEmpty()) {
                if (t.typeArgs().size() != 2
                        || !isLongBoxedName(t.typeArgs().get(0).name())
                        || !isLongBoxedName(t.typeArgs().get(1).name())) {
                    throw new CompileException("Only HashMap<Long, Long> / Map<Long, Long> is supported");
                }
            }
            return ValueType.refMapI64(region);
        }
        if (t.isList()) {
            if (t.typeArgs().isEmpty()) throw new CompileException("ArrayList/List requires a type parameter");
            TypeAst elem = t.typeArgs().get(0);
            if (elem.name().equals("Long") || elem.name().equals("Integer")) return ValueType.refVecI64(region);
            if (elem.name().equals("Double")) return ValueType.refVecF64(region);
            if (structMap.containsKey(elem.name())) return ValueType.refVecStruct(region, structMap.get(elem.name()));
            throw new CompileException("Unsupported ArrayList element type ArrayList<" + elem.name() + ">");
        }
        String tname = t.name();
        if (tname.equals("int")) return inlineField ? ValueType.i64() : ValueType.i32();
        if (tname.equals("long") || tname.equals("Long") || tname.equals("Integer")) return ValueType.i64();
        if (tname.equals("double") || tname.equals("Double")) return ValueType.f64();
        if (tname.equals("boolean") || tname.equals("Boolean")) return ValueType.boolType();
        if (tname.equals("String")) return ValueType.refStr(region);
        if (structMap.containsKey(tname)) {
            int sidx = structMap.get(tname);
            return inlineField ? ValueType.structVal(sidx) : ValueType.refStruct(region, sidx);
        }
        if (unionMap.containsKey(tname)) {
            return ValueType.refUnion(region, unionMap.get(tname));
        }
        throw new CompileException("Unknown type '" + tname + "'");
    }

    private static boolean isLongBoxedName(String name) {
        return name.equals("Long") || name.equals("Integer");
    }

    private static Set<Integer> addRegionToSet(Set<Integer> base, int r) {
        if (base.isEmpty()) return Set.of(r);
        Set<Integer> res = new HashSet<>(base.size() + 2);
        res.addAll(base);
        res.add(r);
        return res;
    }

    private boolean isValueClass(ClassDecl cd) {
        if (cd.isRecord() || !cd.fields().isEmpty() || !cd.implementsList().isEmpty() || !cd.constructors().isEmpty()) {
            return true;
        }
        for (MethodDecl m : cd.methods()) {
            if (!m.isStatic()) return true;
        }
        return false;
    }

    private void checkStructCycles() {
        Set<Integer> visiting = new HashSet<>();
        Set<Integer> visited = new HashSet<>();
        for (int i = 0; i < structs.size(); i++) {
            dfsStruct(i, visiting, visited);
        }
    }

    private void dfsStruct(int sidx, Set<Integer> visiting, Set<Integer> visited) {
        if (visited.contains(sidx)) return;
        if (!visiting.add(sidx)) {
            throw new CompileException(
                    "Recursive inline value class '" + structs.get(sidx).name + "' is disallowed in zero-GC mode; "
                            + "use flat long indices into an ArrayList<" + structs.get(sidx).name + "> arena instead"
            );
        }
        for (FieldDef f : structs.get(sidx).fields) {
            if (f.vtype.kind() == TypeKind.STRUCT) {
                dfsStruct(f.vtype.structIdx(), visiting, visited);
            }
        }
        visiting.remove(sidx);
        visited.add(sidx);
    }

    private Module compileProgram(Program prog, boolean verify) {
        // Pass 1: register value classes
        List<ClassDecl> valueClasses = new ArrayList<>();
        for (ClassDecl cd : prog.classes()) {
            if (classDecls.containsKey(cd.name())) {
                throw new CompileException("Line " + cd.line() + ": duplicate class '" + cd.name() + "'");
            }
            classDecls.put(cd.name(), cd);
            if (isValueClass(cd)) {
                structMap.put(cd.name(), structs.size());
                structs.add(new StructDef(cd.name()));
                valueClasses.add(cd);
            }
        }

        for (ClassDecl cd : valueClasses) {
            int sidx = structMap.get(cd.name());
            StructDef sd = structs.get(sidx);
            for (FieldDeclAst fd : cd.fields()) {
                TypeAst ft = fd.typ();
                if (ft.isList() || ft.isMap() || ft.isArray() || ft.name().equals("String")) {
                    throw new CompileException(
                            "Line " + fd.line() + ": value class field '" + cd.name() + "." + fd.name()
                                    + "' cannot contain heap reference/collection; use flat long indices into an ArrayList<T> arena instead"
                    );
                }
                if (structMap.containsKey(ft.name()) && structMap.get(ft.name()) == sidx) {
                    throw new CompileException(
                            "Line " + fd.line() + ": recursive reference field '" + cd.name() + "." + fd.name()
                                    + "' is disallowed in zero-GC mode; use flat long indices into an ArrayList<" + cd.name() + "> arena instead"
                    );
                }
                sd.fields.add(new FieldDef(fd.name(), resolveType(ft, -1, true)));
            }
        }
        checkStructCycles();
        for (StructDef sd : structs) sd.computeLayout(structs);

        // Pass 1.5: register instance methods & build closed-interface UnionDefs
        for (ClassDecl cd : valueClasses) {
            for (MethodDecl m : cd.methods()) {
                if (!m.isStatic()) {
                    methods.put(cd.name() + "#" + m.name(), cd.name() + "__" + m.name());
                }
            }
        }

        for (InterfaceDecl idcl : prog.interfaces()) {
            List<Integer> impls = new ArrayList<>();
            for (ClassDecl cd : valueClasses) {
                boolean implementsIface = cd.implementsList().contains(idcl.name());
                if (idcl.isSealed() && !idcl.permits().isEmpty()) {
                    if (implementsIface && !idcl.permits().contains(cd.name())) {
                        throw new CompileException("Line " + cd.line() + ": class '" + cd.name() + "' is not permitted to implement sealed interface '" + idcl.name() + "'");
                    }
                    if (idcl.permits().contains(cd.name())) {
                        implementsIface = true;
                    }
                }
                if (implementsIface) {
                    for (InterfaceMethodAst im : idcl.methods()) {
                        if (!methods.containsKey(cd.name() + "#" + im.name())) {
                            throw new CompileException("Line " + cd.line() + ": class '" + cd.name() + "' must implement method '" + im.name() + "'");
                        }
                    }
                    impls.add(structMap.get(cd.name()));
                }
            }
            UnionDef u = new UnionDef(idcl.name(), impls);
            u.computeLayout(structs);
            unionMap.put(idcl.name(), unions.size());
            unions.add(u);
        }

        // Pass 2: collect methods & constructors and assign region signatures
        List<WorkItem> items = new ArrayList<>();
        for (ClassDecl cd : prog.classes()) {
            for (ConstructorDecl ctor : cd.constructors()) {
                String cname = cd.name() + "__init_" + ctor.params().size();
                constructors.put(cd.name() + "#" + ctor.params().size(), cname);
                items.add(new WorkItem(cname, cd.name(), true, ctor.params(), new TypeAst("void", List.of(), false), ctor.body(), ctor.line()));
            }
            for (MethodDecl m : cd.methods()) {
                if (m.isStatic()) {
                    boolean isMain = m.name().equals("main");
                    String mangled = isMain ? "main" : cd.name() + "__" + m.name();
                    staticMethods.put(cd.name() + "#" + m.name(), mangled);
                    unqualifiedFuncs.putIfAbsent(m.name(), mangled);
                    List<ParamAst> mparams = isMain ? List.of() : m.params();
                    items.add(new WorkItem(mangled, cd.name(), false, mparams, m.retType(), m.body(), m.line()));
                } else {
                    String mangled = cd.name() + "__" + m.name();
                    items.add(new WorkItem(mangled, cd.name(), true, m.params(), m.retType(), m.body(), m.line()));
                }
            }
        }

        for (int fi = 0; fi < items.size(); fi++) {
            WorkItem it = items.get(fi);
            int arenaRegion = -1;
            String arenaParamName = null;
            List<ParamAst> allParams = new ArrayList<>();
            if (it.isInstance()) {
                allParams.add(new ParamAst("this", new TypeAst(it.ownerClass(), List.of(), false)));
                allParams.addAll(it.params());
            } else if (!it.params().isEmpty() && it.params().get(0).typ().name().equals("GvmArena")) {
                arenaRegion = 0;
                arenaParamName = it.params().get(0).name();
                allParams.addAll(it.params().subList(1, it.params().size()));
            } else {
                allParams.addAll(it.params());
            }

            int nextR = arenaRegion >= 0 ? 1 : 0;
            List<ValueType> paramTypes = new ArrayList<>();
            for (ParamAst p : allParams) {
                int bindR = arenaRegion >= 0 ? arenaRegion : nextR;
                ValueType vt = resolveType(p.typ(), bindR, false);
                if (vt.isRef() && arenaRegion < 0) nextR++;
                paramTypes.add(vt);
            }

            int outRegion = -1;
            List<ValueType> retTypes = new ArrayList<>();
            if (!it.retType().name().equals("void")) {
                int bindOut = arenaRegion >= 0 ? arenaRegion : nextR;
                ValueType rt = resolveType(it.retType(), bindOut, false);
                if (rt.isRef()) {
                    if (arenaRegion >= 0) {
                        outRegion = arenaRegion;
                    } else {
                        outRegion = nextR++;
                    }
                    rt = rt.withRegion(outRegion);
                }
                retTypes.add(rt);
            }

            // Dynamic scratch region sizing: scale up to NUM_DATA_STACKS (32) when a function opens many lists
            int neededLists = countListAllocs(it.body());
            int desiredScratch = Math.max(4, neededLists + 4);
            int numScratch = Math.min(Math.max(0, Bytecode.NUM_DATA_STACKS - nextR), desiredScratch);
            List<Integer> scratchRegions = new ArrayList<>();
            for (int r = nextR; r < nextR + numScratch; r++) scratchRegions.add(r);
            int totalRegions = nextR + numScratch;

            funcSigs.put(it.mangledName(), new FuncSig(
                    fi, it.mangledName(), totalRegions, arenaRegion, arenaParamName,
                    paramTypes, retTypes, outRegion, scratchRegions
            ));
        }

        // Pass 3: compile function bodies
        List<FunctionDef> functions = new ArrayList<>();
        int entryIdx = 0;
        for (int fi = 0; fi < items.size(); fi++) {
            WorkItem it = items.get(fi);
            if (it.mangledName().equals("main")) entryIdx = fi;
            functions.add(new FuncCompiler(it, funcSigs.get(it.mangledName())).compile());
        }

        Module mod = new Module(structs, unions, stringPool, functions, entryIdx);
        if (verify) Verifier.verifyModule(mod);
        return mod;
    }

    private int countListAllocs(List<Stmt> stmts) {
        int count = 0;
        for (Stmt s : stmts) {
            if (s instanceof VarDeclStmt v && v.init() instanceof NewExpr ne && ne.typ().isList()) {
                count++;
            } else if (s instanceof IfStmt ifs) {
                count += countListAllocs(ifs.thenBody()) + countListAllocs(ifs.elseBody());
            } else if (s instanceof ForStmt fs) {
                count += countListAllocs(fs.body());
            } else if (s instanceof ForEachStmt fe) {
                count += countListAllocs(fe.body());
            } else if (s instanceof WhileStmt ws) {
                count += countListAllocs(ws.body());
            } else if (s instanceof SwitchStmt sw) {
                for (SwitchCase c : sw.cases()) count += countListAllocs(c.body());
            } else if (s instanceof TryFinallyStmt tf) {
                count += countListAllocs(tf.tryBody()) + countListAllocs(tf.finallyBody());
            }
        }
        return count;
    }

    // -----------------------------------------------------------------------
    // Per-function Compiler
    // -----------------------------------------------------------------------

    private static final class VarInfo {
        final String name;
        final int localIdx;
        final ValueType vtype;
        final int scopeDepth;
        final int region;
        boolean isOpenVec;
        TypeKind vecElemKind;
        int vecStructIdx = -1;

        VarInfo(String name, int localIdx, ValueType vtype, int scopeDepth, int region) {
            this.name = name;
            this.localIdx = localIdx;
            this.vtype = vtype;
            this.scopeDepth = scopeDepth;
            this.region = region;
        }
    }

    private static final class BreakCtx {
        final int scopeDepth;
        final int finallyDepth;
        final boolean isLoop;
        final List<Integer> breakJumps = new ArrayList<>();
        final List<Integer> continueJumps = new ArrayList<>();

        BreakCtx(int scopeDepth, int finallyDepth, boolean isLoop) {
            this.scopeDepth = scopeDepth;
            this.finallyDepth = finallyDepth;
            this.isLoop = isLoop;
        }
    }

    private final class FuncCompiler {
        final WorkItem item;
        final FuncSig sig;
        final List<Instruction> code = new ArrayList<>();
        final List<ValueType> localTypes;
        final List<Map<String, VarInfo>> scopes = new ArrayList<>();
        final List<List<Integer>> scopeMarks = new ArrayList<>();
        final Set<Integer> openVecRegions = new HashSet<>();
        final int[] regionMarkDepth;
        final Set<String> returnedVars;
        final List<BreakCtx> breakStack = new ArrayList<>();
        final List<List<Stmt>> finallyStack = new ArrayList<>();

        FuncCompiler(WorkItem item, FuncSig sig) {
            this.item = item;
            this.sig = sig;
            this.localTypes = new ArrayList<>(sig.paramTypes());
            this.scopes.add(new LinkedHashMap<>());
            this.scopeMarks.add(new ArrayList<>());
            this.regionMarkDepth = new int[sig.numRegions()];
            this.returnedVars = findReturnedVars(item.body());

            List<ParamAst> allParams = new ArrayList<>();
            if (item.isInstance()) {
                allParams.add(new ParamAst("this", new TypeAst(item.ownerClass(), List.of(), false)));
                allParams.addAll(item.params());
            } else if (sig.arenaRegion() >= 0) {
                allParams.addAll(item.params().subList(1, item.params().size()));
            } else {
                allParams.addAll(item.params());
            }
            for (int i = 0; i < allParams.size(); i++) {
                ValueType pt = sig.paramTypes().get(i);
                VarInfo vi = new VarInfo(allParams.get(i).name(), i, pt, 0, pt.isRef() ? pt.region() : -1);
                if (pt.isRefVec()) {
                    vi.vecElemKind = pt.elemKind() == TypeKind.VEC ? TypeKind.STRUCT : pt.elemKind();
                    vi.vecStructIdx = pt.structIdx();
                }
                scopes.get(0).put(allParams.get(i).name(), vi);
            }
        }

        private Set<String> findReturnedVars(List<Stmt> stmts) {
            Set<String> found = new HashSet<>();
            for (Stmt s : stmts) {
                if (s instanceof ReturnStmt rs && rs.value() instanceof IdentExpr id) found.add(id.name());
                else if (s instanceof IfStmt ifs) {
                    found.addAll(findReturnedVars(ifs.thenBody()));
                    found.addAll(findReturnedVars(ifs.elseBody()));
                } else if (s instanceof ForStmt fs) found.addAll(findReturnedVars(fs.body()));
                else if (s instanceof ForEachStmt fe) found.addAll(findReturnedVars(fe.body()));
                else if (s instanceof WhileStmt ws) found.addAll(findReturnedVars(ws.body()));
                else if (s instanceof SwitchStmt sw) {
                    for (SwitchCase c : sw.cases()) found.addAll(findReturnedVars(c.body()));
                } else if (s instanceof TryFinallyStmt tf) {
                    found.addAll(findReturnedVars(tf.tryBody()));
                    found.addAll(findReturnedVars(tf.finallyBody()));
                }
            }
            return found;
        }

        private int emit(Op op) { return emit(op, 0, 0, null); }
        private int emit(Op op, long arg0) { return emit(op, arg0, 0, null); }
        private int emit(Op op, long arg0, int arg1) { return emit(op, arg0, arg1, null); }
        private int emit(Op op, long arg0, int arg1, int[] rmap) {
            int idx = code.size();
            code.add(new Instruction(op, arg0, arg1, rmap));
            return idx;
        }

        private VarInfo lookupOptional(String name) {
            for (int i = scopes.size() - 1; i >= 0; i--) {
                VarInfo v = scopes.get(i).get(name);
                if (v != null) return v;
            }
            return null;
        }

        private VarInfo lookup(String name, int line) {
            VarInfo v = lookupOptional(name);
            if (v == null) throw new CompileException("Line " + line + ": undefined variable '" + name + "'");
            return v;
        }

        private record ThisField(VarInfo thisVar, StructDef sd, int fieldIdx) {}

        private ThisField findThisField(String name) {
            if (!item.isInstance()) return null;
            VarInfo thisVar = scopes.get(0).get("this");
            StructDef sd = structs.get(thisVar.vtype.structIdx());
            for (int i = 0; i < sd.fields.size(); i++) {
                if (sd.fields.get(i).name.equals(name)) return new ThisField(thisVar, sd, i);
            }
            return null;
        }

        private int allocLocal(ValueType vt) {
            int idx = localTypes.size();
            localTypes.add(vt);
            return idx;
        }

        private int pickFreeScratchRegion(int line, Set<Integer> avoid) {
            for (int r : sig.scratchRegions()) {
                if (!openVecRegions.contains(r) && (avoid == null || !avoid.contains(r))) return r;
            }
            throw new CompileException("Line " + line + ": no free Data Stack available");
        }

        private void ensureMarked(int r) {
            if (r == sig.outRegion() || r == sig.arenaRegion()) return;
            List<Integer> curMarks = scopeMarks.get(scopeMarks.size() - 1);
            if (!curMarks.contains(r)) {
                emit(Op.MARK, r);
                curMarks.add(r);
                regionMarkDepth[r]++;
            }
        }

        private void closeVarVecIfOpen(VarInfo v) {
            if (v.isOpenVec) {
                emit(Op.VEC_CLOSE, v.region);
                v.isOpenVec = false;
                openVecRegions.remove(v.region);
            }
        }

        private void pushScope() {
            scopes.add(new LinkedHashMap<>());
            scopeMarks.add(new ArrayList<>());
        }

        private void popScope() {
            Map<String, VarInfo> topVars = scopes.remove(scopes.size() - 1);
            for (VarInfo v : topVars.values()) {
                if (v.isOpenVec) {
                    emit(Op.VEC_CLOSE, v.region);
                    v.isOpenVec = false;
                    openVecRegions.remove(v.region);
                }
            }
            List<Integer> topMarks = scopeMarks.remove(scopeMarks.size() - 1);
            for (int i = topMarks.size() - 1; i >= 0; i--) {
                int r = topMarks.get(i);
                emit(Op.RESET, r);
                regionMarkDepth[r]--;
            }
        }

        private void emitResetsAboveDepth(int minDepth) {
            for (int d = scopes.size() - 1; d > minDepth; d--) {
                for (VarInfo v : scopes.get(d).values()) {
                    if (v.isOpenVec) emit(Op.VEC_CLOSE, v.region);
                }
                List<Integer> marks = scopeMarks.get(d);
                for (int i = marks.size() - 1; i >= 0; i--) emit(Op.RESET, marks.get(i));
            }
        }

        private void emitFinallyBlocks(int downTo) {
            if (finallyStack.size() <= downTo) return;
            List<List<Stmt>> saved = new ArrayList<>(finallyStack.subList(downTo, finallyStack.size()));
            finallyStack.subList(downTo, finallyStack.size()).clear();
            try {
                for (int i = saved.size() - 1; i >= 0; i--) {
                    pushScope();
                    for (Stmt s : saved.get(i)) compileStmt(s);
                    popScope();
                }
            } finally {
                finallyStack.addAll(saved);
            }
        }

        private void emitAllResetsForReturn(VarInfo preserveVar) {
            for (int d = scopes.size() - 1; d >= 0; d--) {
                for (VarInfo v : scopes.get(d).values()) {
                    if (v.isOpenVec && v != preserveVar) emit(Op.VEC_CLOSE, v.region);
                }
            }
            for (int d = scopeMarks.size() - 1; d >= 0; d--) {
                List<Integer> marks = scopeMarks.get(d);
                for (int i = marks.size() - 1; i >= 0; i--) emit(Op.RESET, marks.get(i));
            }
        }

        private boolean isFallthroughReachable() {
            if (code.isEmpty()) return true;
            Op last = code.get(code.size() - 1).op;
            if (last != Op.RET && last != Op.RET_VOID && last != Op.JMP) return true;
            int curPc = code.size();
            for (Instruction ins : code) {
                if ((ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) && ins.arg0 == curPc) return true;
            }
            return false;
        }

        FunctionDef compile() {
            for (Stmt s : item.body()) compileStmt(s);
            if (isFallthroughReachable()) {
                if (sig.returnTypes().isEmpty()) {
                    emitAllResetsForReturn(null);
                    emit(Op.RET_VOID);
                } else {
                    throw new CompileException("Method '" + sig.name() + "' missing return statement");
                }
            }
            return new FunctionDef(sig.name(), sig.numRegions(), sig.arenaRegion(), sig.paramTypes(), sig.returnTypes(), localTypes, code);
        }

        private void compileStmt(Stmt stmt) {
            if (stmt instanceof VarDeclStmt v) compileVarDecl(v);
            else if (stmt instanceof AssignStmt a) compileAssign(a);
            else if (stmt instanceof IncDecStmt id) compileIncDec(id);
            else if (stmt instanceof ReturnStmt r) compileReturn(r);
            else if (stmt instanceof IfStmt ifs) compileIf(ifs);
            else if (stmt instanceof WhileStmt ws) compileWhile(ws);
            else if (stmt instanceof ForStmt fs) compileFor(fs);
            else if (stmt instanceof ForEachStmt fe) compileForEach(fe);
            else if (stmt instanceof SwitchStmt sw) compileSwitch(sw);
            else if (stmt instanceof TryFinallyStmt tf) compileTryFinally(tf);
            else if (stmt instanceof BreakStmt br) compileBreak(br);
            else if (stmt instanceof ContinueStmt ct) compileContinue(ct);
            else if (stmt instanceof ExprStmt es) {
                ValueType vt = compileExpr(es.expr(), -1, null);
                if (vt.kind() != TypeKind.VOID) emit(Op.POP);
            }
        }

        private ValueType packToUnionIfNeeded(ValueType actual, ValueType expected, int line, int targetR, Set<Integer> avoid) {
            if (expected.isRefUnion() && actual.isRefStruct()) {
                int uidx = expected.structIdx();
                UnionDef ud = unions.get(uidx);
                int tag = ud.implStructs.indexOf(actual.structIdx());
                if (tag < 0) {
                    throw new CompileException("Line " + line + ": class '" + structs.get(actual.structIdx()).name + "' does not implement '" + ud.name + "'");
                }
                int r;
                if (targetR >= 0 && !openVecRegions.contains(targetR) && (avoid == null || !avoid.contains(targetR))) {
                    r = targetR;
                } else {
                    r = pickFreeScratchRegion(line, avoid);
                    ensureMarked(r);
                }
                emit(Op.UNION_PACK, r, (uidx << 8) | tag);
                return ValueType.refUnion(r, uidx);
            }
            return actual;
        }

        private void compileVarDecl(VarDeclStmt stmt) {
            int depth = scopes.size() - 1;
            String name = stmt.name();

            if (stmt.init() instanceof NewExpr ne && ne.typ().isList()) {
                TypeAst listType = !ne.typ().typeArgs().isEmpty() ? ne.typ() : stmt.typ();
                if (listType == null || listType.typeArgs().isEmpty()) {
                    throw new CompileException("Line " + stmt.line() + ": cannot infer ArrayList element type");
                }
                boolean explicitArena = sig.arenaRegion() >= 0
                        && ne.args().size() == 1
                        && ne.args().get(0) instanceof IdentExpr aid
                        && aid.name().equals(sig.arenaParamName());
                boolean useOut = returnedVars.contains(name) && sig.outRegion() >= 0 && !openVecRegions.contains(sig.outRegion()) && depth == 0;
                int r;
                if (explicitArena) {
                    if (openVecRegions.contains(sig.arenaRegion())) {
                        throw new CompileException("Line " + stmt.line() + ": GvmArena already has an open ArrayList");
                    }
                    r = sig.arenaRegion();
                } else if (useOut) {
                    r = sig.outRegion();
                } else {
                    r = pickFreeScratchRegion(stmt.line(), null);
                    ensureMarked(r);
                }
                ValueType vt = resolveType(listType, r, false);
                int lidx = allocLocal(vt);
                VarInfo vi = new VarInfo(name, lidx, vt, depth, r);
                vi.isOpenVec = true;
                if (vt.elemKind() == TypeKind.I64) {
                    emit(Op.VEC_OPEN_I64, r);
                    vi.vecElemKind = TypeKind.I64;
                } else if (vt.elemKind() == TypeKind.F64) {
                    emit(Op.VEC_OPEN_F64, r);
                    vi.vecElemKind = TypeKind.F64;
                } else {
                    emit(Op.VEC_OPEN_STRUCT, r, vt.structIdx());
                    vi.vecElemKind = TypeKind.STRUCT;
                    vi.vecStructIdx = vt.structIdx();
                }
                emit(Op.STORE_LOCAL, lidx);
                openVecRegions.add(r);
                scopes.get(depth).put(name, vi);
                return;
            }

            if (stmt.typ() != null && stmt.init() == null) {
                ValueType vt = resolveType(stmt.typ(), -1, false);
                int lidx = allocLocal(vt);
                switch (vt.kind()) {
                    case I32 -> emit(Op.PUSH_I32, 0);
                    case I64 -> emit(Op.PUSH_I64, 0);
                    case F64 -> emit(Op.PUSH_F64, Double.doubleToRawLongBits(0.0));
                    case BOOL -> emit(Op.PUSH_BOOL, 0);
                    default -> {
                        if (vt.isRefStr()) {
                            emit(Op.PUSH_STR_LIT, internString(""));
                            vt = ValueType.refStr(-1);
                        } else {
                            throw new CompileException("Line " + stmt.line() + ": default init not supported for " + stmt.typ().name());
                        }
                    }
                }
                emit(Op.STORE_LOCAL, lidx);
                scopes.get(depth).put(name, new VarInfo(name, lidx, vt, depth, -1));
                return;
            }

            int targetR = (returnedVars.contains(name) && sig.outRegion() >= 0 && depth == 0) ? sig.outRegion() : -1;
            ValueType expected = stmt.typ() != null ? resolveType(stmt.typ(), -1, false) : null;
            ValueType vt = expected != null
                    ? compileExprExpected(stmt.init(), expected, targetR, null)
                    : compileExpr(stmt.init(), targetR, null);
            if (expected != null) {
                vt = packToUnionIfNeeded(vt, expected, stmt.line(), targetR, null);
            }
            int lidx = allocLocal(vt);
            emit(Op.STORE_LOCAL, lidx);
            scopes.get(depth).put(name, new VarInfo(name, lidx, vt, depth, vt.isRef() ? vt.region() : -1));
        }

        private void compileAssign(AssignStmt stmt) {
            Expr target = stmt.target();
            if (target instanceof IdentExpr id && lookupOptional(id.name()) == null) {
                if (findThisField(id.name()) != null) {
                    target = new FieldExpr(new ThisExpr(id.line()), id.name(), id.line());
                }
            }
            if (target instanceof IdentExpr id) {
                VarInfo var = lookup(id.name(), stmt.line());
                if (stmt.op().equals("+=") || stmt.op().equals("-=")) {
                    emit(Op.LOAD_LOCAL, var.localIdx);
                    ValueType vt = compileExprExpected(stmt.value(), var.vtype, -1, null);
                    if (var.vtype.kind() == TypeKind.I32 && vt.kind() == TypeKind.I32) {
                        emit(stmt.op().equals("+=") ? Op.I32_ADD : Op.I32_SUB);
                    } else if (var.vtype.kind() == TypeKind.I64 && vt.kind() == TypeKind.I64) {
                        emit(stmt.op().equals("+=") ? Op.ADD : Op.SUB);
                    } else if (var.vtype.kind() == TypeKind.F64 && vt.kind() == TypeKind.F64) {
                        emit(stmt.op().equals("+=") ? Op.FADD : Op.FSUB);
                    } else {
                        throw new CompileException("Line " + stmt.line() + ": " + stmt.op() + " type mismatch");
                    }
                    emit(Op.STORE_LOCAL, var.localIdx);
                    return;
                }
                ValueType vt = compileExprExpected(stmt.value(), var.vtype, var.region, null);
                vt = packToUnionIfNeeded(vt, var.vtype, stmt.line(), var.region, null);
                if (vt.isRef() && vt.region() >= 0) {
                    if (var.scopeDepth < scopes.size() - 1 && regionMarkDepth[vt.region()] > 0) {
                        throw new CompileException(
                                "Line " + stmt.line() + ": lifetime escape violation: cannot assign reference from inner "
                                        + "marked region r" + vt.region() + " to outer variable '" + var.name + "' (zero-GC mode)"
                        );
                    }
                    if (var.vtype.isRef() && var.vtype.region() >= 0 && var.vtype.region() != vt.region()) {
                        throw new CompileException("Line " + stmt.line() + ": region mismatch assigning to '" + var.name + "'");
                    }
                }
                emit(Op.STORE_LOCAL, var.localIdx);
                return;
            }
            if (target instanceof FieldExpr fe) {
                ValueType objT = compileExpr(fe.target(), -1, null);
                if (!objT.isRefStruct()) throw new CompileException("Line " + stmt.line() + ": field assignment requires value class ref");
                StructDef sd = structs.get(objT.structIdx());
                int fidx = sd.fieldIndex(fe.field());
                FieldDef fdef = sd.fields.get(fidx);
                if (fdef.vtype.kind() == TypeKind.STRUCT) {
                    emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset);
                    int tmpR = pickFreeScratchRegion(stmt.line(), Set.of(objT.region()));
                    emit(Op.MARK, tmpR);
                    regionMarkDepth[tmpR]++;
                    ValueType rhsT = compileExpr(stmt.value(), tmpR, Set.of(objT.region()));
                    if (!rhsT.isRefStruct() || rhsT.structIdx() != fdef.vtype.structIdx()) {
                        throw new CompileException("Line " + stmt.line() + ": nested value class assignment mismatch");
                    }
                    emit(Op.COPY_STRUCT, fdef.vtype.structIdx());
                    emit(Op.RESET, tmpR);
                    regionMarkDepth[tmpR]--;
                    return;
                }
                if (stmt.op().equals("+=") || stmt.op().equals("-=")) {
                    emit(Op.DUP);
                    emit(Op.GET_FIELD, fidx, fdef.offset);
                    compileExprExpected(stmt.value(), fdef.vtype, -1, null);
                    if (fdef.vtype.kind() == TypeKind.F64) emit(stmt.op().equals("+=") ? Op.FADD : Op.FSUB);
                    else emit(stmt.op().equals("+=") ? Op.ADD : Op.SUB);
                    emit(Op.SET_FIELD, fidx, fdef.offset);
                } else {
                    compileExprExpected(stmt.value(), fdef.vtype, -1, null);
                    emit(Op.SET_FIELD, fidx, fdef.offset);
                }
                return;
            }
            throw new CompileException("Line " + stmt.line() + ": unsupported assignment target");
        }

        private void compileIncDec(IncDecStmt stmt) {
            if (!(stmt.target() instanceof IdentExpr id)) {
                throw new CompileException("Line " + stmt.line() + ": ++/-- only supported on variables");
            }
            VarInfo v = lookup(id.name(), stmt.line());
            emit(Op.LOAD_LOCAL, v.localIdx);
            if (v.vtype.kind() == TypeKind.I32) {
                emit(Op.PUSH_I32, 1);
                emit(stmt.op().equals("++") ? Op.I32_ADD : Op.I32_SUB);
            } else {
                emit(Op.PUSH_I64, 1);
                emit(stmt.op().equals("++") ? Op.ADD : Op.SUB);
            }
            emit(Op.STORE_LOCAL, v.localIdx);
        }

        private void compileReturn(ReturnStmt stmt) {
            if (stmt.value() == null) {
                if (!sig.returnTypes().isEmpty()) throw new CompileException("Line " + stmt.line() + ": missing return value");
                emitFinallyBlocks(0);
                emitAllResetsForReturn(null);
                emit(Op.RET_VOID);
                return;
            }
            if (sig.returnTypes().isEmpty()) throw new CompileException("Line " + stmt.line() + ": cannot return value from void method");

            VarInfo preserve = null;
            int targetR = sig.outRegion();
            if (stmt.value() instanceof IdentExpr id) {
                VarInfo v = lookupOptional(id.name());
                if (v != null && v.isOpenVec) {
                    if (v.region != sig.outRegion()) {
                        throw new CompileException("Line " + stmt.line() + ": cannot return local list '" + v.name + "'");
                    }
                    closeVarVecIfOpen(v);
                    preserve = v;
                }
            }
            ValueType expectedRt = sig.returnTypes().get(0);
            ValueType vt = compileExprExpected(stmt.value(), expectedRt, targetR, null);
            vt = packToUnionIfNeeded(vt, expectedRt, stmt.line(), targetR, null);
            // If returning a value-class reference from another region (e.g. a field or arena element),
            // copy its inline bytes directly into caller-owned r_out so it never dangles after RESET.
            if (vt.isRefStruct() && expectedRt.isRefStruct()
                    && vt.structIdx() == expectedRt.structIdx()
                    && sig.outRegion() >= 0 && vt.region() != sig.outRegion()) {
                int srcTmp = allocLocal(vt);
                emit(Op.STORE_LOCAL, srcTmp);
                emit(Op.ALLOC_STRUCT, sig.outRegion(), vt.structIdx());
                emit(Op.DUP);
                emit(Op.LOAD_LOCAL, srcTmp);
                emit(Op.COPY_STRUCT, vt.structIdx());
                vt = ValueType.refStruct(sig.outRegion(), vt.structIdx());
            }
            if (vt.isRef() && vt.region() >= 0 && regionMarkDepth[vt.region()] > 0) {
                throw new CompileException("Line " + stmt.line() + ": cannot return dangling reference from marked region");
            }
            if (!finallyStack.isEmpty()) {
                int tmp = allocLocal(vt);
                emit(Op.STORE_LOCAL, tmp);
                emitFinallyBlocks(0);
                emit(Op.LOAD_LOCAL, tmp);
            }
            emitAllResetsForReturn(preserve);
            emit(Op.RET);
        }

        private boolean hasPendingCleanupAbove(int scopeDepth, int finallyDepth) {
            if (finallyStack.size() > finallyDepth) return true;
            for (int d = scopes.size() - 1; d > scopeDepth; d--) {
                for (VarInfo v : scopes.get(d).values()) {
                    if (v.isOpenVec) return true;
                }
                if (!scopeMarks.get(d).isEmpty()) return true;
            }
            return false;
        }

        private Op invertIntCmpOp(Op op) {
            return switch (op) {
                case EQ -> Op.NEQ;
                case NEQ -> Op.EQ;
                case LT -> Op.GE;
                case LE -> Op.GT;
                case GT -> Op.LE;
                case GE -> Op.LT;
                case I32_EQ -> Op.I32_NEQ;
                case I32_NEQ -> Op.I32_EQ;
                case I32_LT -> Op.I32_GE;
                case I32_LE -> Op.I32_GT;
                case I32_GT -> Op.I32_LE;
                case I32_GE -> Op.I32_LT;
                default -> null;
            };
        }

        private void emitCondJumpFalse(Expr cond, List<Integer> falseJumps, int line) {
            if (cond instanceof UnaryExpr ue && ue.op().equals("!")) {
                emitCondJumpTrue(ue.operand(), falseJumps, ue.line());
                return;
            }
            if (cond instanceof BinaryExpr be && be.op().equals("&&")) {
                emitCondJumpFalse(be.left(), falseJumps, be.line());
                emitCondJumpFalse(be.right(), falseJumps, be.line());
                return;
            }
            if (cond instanceof BinaryExpr be && be.op().equals("||")) {
                List<Integer> fallJumps = new ArrayList<>();
                emitCondJumpTrue(be.left(), fallJumps, be.line());
                emitCondJumpFalse(be.right(), falseJumps, be.line());
                int fallPc = code.size();
                for (int fj : fallJumps) code.get(fj).arg0 = fallPc;
                return;
            }
            ValueType ct = compileExpr(cond, -1, null);
            if (ct.kind() != TypeKind.BOOL) throw new CompileException("Line " + line + ": condition must be boolean");
            falseJumps.add(emit(Op.JMP_IF_FALSE, 0));
        }

        private void emitCondJumpTrue(Expr cond, List<Integer> trueJumps, int line) {
            if (cond instanceof UnaryExpr ue && ue.op().equals("!")) {
                emitCondJumpFalse(ue.operand(), trueJumps, ue.line());
                return;
            }
            if (cond instanceof BinaryExpr be && be.op().equals("||")) {
                emitCondJumpTrue(be.left(), trueJumps, be.line());
                emitCondJumpTrue(be.right(), trueJumps, be.line());
                return;
            }
            if (cond instanceof BinaryExpr be && be.op().equals("&&")) {
                List<Integer> skipJumps = new ArrayList<>();
                emitCondJumpFalse(be.left(), skipJumps, be.line());
                emitCondJumpTrue(be.right(), trueJumps, be.line());
                int skipPc = code.size();
                for (int sj : skipJumps) code.get(sj).arg0 = skipPc;
                return;
            }
            int startPc = code.size();
            ValueType ct = compileExpr(cond, -1, null);
            if (ct.kind() != TypeKind.BOOL) throw new CompileException("Line " + line + ": condition must be boolean");
            if (code.size() > startPc) {
                int lastPc = code.size() - 1;
                Instruction last = code.get(lastPc);
                Op inv = invertIntCmpOp(last.op);
                if (inv != null) {
                    boolean targeted = false;
                    for (int k = startPc; k < lastPc; k++) {
                        Instruction ki = code.get(k);
                        if ((ki.op == Op.JMP || ki.op == Op.JMP_IF_FALSE) && ki.arg0 == lastPc) {
                            targeted = true;
                            break;
                        }
                    }
                    if (!targeted) {
                        code.set(lastPc, new Instruction(inv, last.arg0, last.arg1, null));
                        trueJumps.add(emit(Op.JMP_IF_FALSE, 0));
                        return;
                    }
                }
            }
            emit(Op.NOT);
            trueJumps.add(emit(Op.JMP_IF_FALSE, 0));
        }

        private void compileIf(IfStmt stmt) {
            // Fast path: `if (cond) break;` or `if (cond) continue;` with no pending resets/finally blocks
            if (stmt.elseBody().isEmpty() && stmt.thenBody().size() == 1) {
                Stmt single = stmt.thenBody().get(0);
                if (single instanceof BreakStmt && !breakStack.isEmpty()) {
                    BreakCtx ctx = breakStack.get(breakStack.size() - 1);
                    if (!hasPendingCleanupAbove(ctx.scopeDepth, ctx.finallyDepth)) {
                        emitCondJumpTrue(stmt.cond(), ctx.breakJumps, stmt.line());
                        return;
                    }
                } else if (single instanceof ContinueStmt) {
                    BreakCtx loopCtx = null;
                    for (int i = breakStack.size() - 1; i >= 0; i--) {
                        if (breakStack.get(i).isLoop) { loopCtx = breakStack.get(i); break; }
                    }
                    if (loopCtx != null && !hasPendingCleanupAbove(loopCtx.scopeDepth, loopCtx.finallyDepth)) {
                        emitCondJumpTrue(stmt.cond(), loopCtx.continueJumps, stmt.line());
                        return;
                    }
                }
            }
            List<Integer> falseJumps = new ArrayList<>();
            emitCondJumpFalse(stmt.cond(), falseJumps, stmt.line());
            pushScope();
            for (Stmt s : stmt.thenBody()) compileStmt(s);
            popScope();
            if (!stmt.elseBody().isEmpty()) {
                int jmpEnd = isFallthroughReachable() ? emit(Op.JMP, 0) : -1;
                int elsePc = code.size();
                for (int fj : falseJumps) code.get(fj).arg0 = elsePc;
                pushScope();
                for (Stmt s : stmt.elseBody()) compileStmt(s);
                popScope();
                if (jmpEnd >= 0) code.get(jmpEnd).arg0 = code.size();
            } else {
                int endPc = code.size();
                for (int fj : falseJumps) code.get(fj).arg0 = endPc;
            }
        }

        private void compileWhile(WhileStmt stmt) {
            pushScope();
            int loopDepth = scopes.size() - 1;
            int loopStart = code.size();
            List<Integer> exitJumps = new ArrayList<>();
            emitCondJumpFalse(stmt.cond(), exitJumps, stmt.line());

            BreakCtx ctx = new BreakCtx(loopDepth, finallyStack.size(), true);
            breakStack.add(ctx);
            pushScope();
            for (Stmt s : stmt.body()) compileStmt(s);
            popScope();
            breakStack.remove(breakStack.size() - 1);

            int contPc = code.size();
            for (int cj : ctx.continueJumps) code.get(cj).arg0 = contPc;
            emit(Op.JMP, loopStart);

            int exitPc = code.size();
            for (int ej : exitJumps) code.get(ej).arg0 = exitPc;
            for (int bj : ctx.breakJumps) code.get(bj).arg0 = exitPc;
            popScope();
        }

        private void compileFor(ForStmt stmt) {
            pushScope();
            int loopDepth = scopes.size() - 1;
            if (stmt.init() != null) compileStmt(stmt.init());
            int loopStart = code.size();
            List<Integer> exitJumps = new ArrayList<>();
            if (stmt.cond() != null) {
                emitCondJumpFalse(stmt.cond(), exitJumps, stmt.line());
            }
            BreakCtx ctx = new BreakCtx(loopDepth, finallyStack.size(), true);
            breakStack.add(ctx);
            pushScope();
            for (Stmt s : stmt.body()) compileStmt(s);
            popScope();
            breakStack.remove(breakStack.size() - 1);

            int contPc = code.size();
            for (int cj : ctx.continueJumps) code.get(cj).arg0 = contPc;
            if (stmt.post() != null) compileStmt(stmt.post());
            emit(Op.JMP, loopStart);

            int exitPc = code.size();
            for (int ej : exitJumps) code.get(ej).arg0 = exitPc;
            for (int bj : ctx.breakJumps) code.get(bj).arg0 = exitPc;
            popScope();
        }

        private void compileForEach(ForEachStmt stmt) {
            pushScope();
            int loopDepth = scopes.size() - 1;
            ValueType iterT = compileExpr(stmt.iterable(), -1, null);
            if (!iterT.isRefVec()) throw new CompileException("Line " + stmt.line() + ": for-each requires ArrayList");
            int vecLoc = allocLocal(iterT);
            emit(Op.STORE_LOCAL, vecLoc);
            int idxLoc = allocLocal(ValueType.i32());
            emit(Op.PUSH_I32, 0);
            emit(Op.STORE_LOCAL, idxLoc);

            int loopStart = code.size();
            emit(Op.LOAD_LOCAL, idxLoc);
            emit(Op.LOAD_LOCAL, vecLoc);
            emit(Op.VEC_LEN);
            emit(Op.I64_TO_I32);
            emit(Op.I32_LT);
            int jmpExit = emit(Op.JMP_IF_FALSE, 0);

            BreakCtx ctx = new BreakCtx(loopDepth, finallyStack.size(), true);
            breakStack.add(ctx);
            pushScope();
            int bodyDepth = scopes.size() - 1;
            emit(Op.LOAD_LOCAL, vecLoc);
            emit(Op.LOAD_LOCAL, idxLoc);
            ValueType elemT;
            if (iterT.elemKind() == TypeKind.I64) {
                emit(Op.VEC_GET_I64);
                elemT = ValueType.i64();
            } else if (iterT.elemKind() == TypeKind.F64) {
                emit(Op.VEC_GET_F64);
                elemT = ValueType.f64();
            } else {
                emit(Op.VEC_GET_ELEM_REF, iterT.structIdx());
                elemT = ValueType.refStruct(iterT.region(), iterT.structIdx());
            }
            int vloc = allocLocal(elemT);
            emit(Op.STORE_LOCAL, vloc);
            scopes.get(bodyDepth).put(stmt.varName(), new VarInfo(stmt.varName(), vloc, elemT, bodyDepth, elemT.isRef() ? elemT.region() : -1));

            for (Stmt s : stmt.body()) compileStmt(s);
            popScope();
            breakStack.remove(breakStack.size() - 1);

            int contPc = code.size();
            for (int cj : ctx.continueJumps) code.get(cj).arg0 = contPc;
            emit(Op.LOAD_LOCAL, idxLoc);
            emit(Op.PUSH_I32, 1);
            emit(Op.I32_ADD);
            emit(Op.STORE_LOCAL, idxLoc);
            emit(Op.JMP, loopStart);

            int exitPc = code.size();
            code.get(jmpExit).arg0 = exitPc;
            for (int bj : ctx.breakJumps) code.get(bj).arg0 = exitPc;
            popScope();
        }

        private void compileSwitch(SwitchStmt stmt) {
            ValueType valT = compileExpr(stmt.expr(), -1, null);
            int tmp = allocLocal(valT);
            emit(Op.STORE_LOCAL, tmp);

            BreakCtx swCtx = new BreakCtx(scopes.size() - 1, finallyStack.size(), false);
            breakStack.add(swCtx);
            List<Integer> endJumps = new ArrayList<>();
            SwitchCase defCase = null;

            for (SwitchCase c : stmt.cases()) {
                if (c.exprs().isEmpty()) { defCase = c; continue; }
                List<Integer> bodyJumps = new ArrayList<>();
                for (Expr ce : c.exprs()) {
                    emit(Op.LOAD_LOCAL, tmp);
                    ValueType ct = compileExprExpected(ce, valT, -1, null);
                    if (valT.isRefStr() && ct.isRefStr()) emit(Op.STR_EQ);
                    else if (valT.kind() == TypeKind.F64) emit(Op.FEQ);
                    else if (valT.kind() == TypeKind.I32) emit(Op.I32_EQ);
                    else emit(Op.EQ);
                    int skip = emit(Op.JMP_IF_FALSE, 0);
                    bodyJumps.add(emit(Op.JMP, 0));
                    code.get(skip).arg0 = code.size();
                }
                int nextCase = emit(Op.JMP, 0);
                int bodyPc = code.size();
                for (int bj : bodyJumps) code.get(bj).arg0 = bodyPc;
                pushScope();
                for (Stmt s : c.body()) compileStmt(s);
                popScope();
                if (isFallthroughReachable()) endJumps.add(emit(Op.JMP, 0));
                code.get(nextCase).arg0 = code.size();
            }

            if (defCase != null) {
                pushScope();
                for (Stmt s : defCase.body()) compileStmt(s);
                popScope();
            }

            breakStack.remove(breakStack.size() - 1);
            int endPc = code.size();
            for (int ej : endJumps) code.get(ej).arg0 = endPc;
            for (int bj : swCtx.breakJumps) code.get(bj).arg0 = endPc;
        }

        private void compileTryFinally(TryFinallyStmt stmt) {
            finallyStack.add(stmt.finallyBody());
            pushScope();
            for (Stmt s : stmt.tryBody()) compileStmt(s);
            popScope();
            finallyStack.remove(finallyStack.size() - 1);
            if (isFallthroughReachable()) {
                pushScope();
                for (Stmt s : stmt.finallyBody()) compileStmt(s);
                popScope();
            }
        }

        private void compileBreak(BreakStmt stmt) {
            if (breakStack.isEmpty()) throw new CompileException("Line " + stmt.line() + ": break outside loop/switch");
            BreakCtx ctx = breakStack.get(breakStack.size() - 1);
            emitFinallyBlocks(ctx.finallyDepth);
            emitResetsAboveDepth(ctx.scopeDepth);
            ctx.breakJumps.add(emit(Op.JMP, 0));
        }

        private void compileContinue(ContinueStmt stmt) {
            BreakCtx loopCtx = null;
            for (int i = breakStack.size() - 1; i >= 0; i--) {
                if (breakStack.get(i).isLoop) { loopCtx = breakStack.get(i); break; }
            }
            if (loopCtx == null) throw new CompileException("Line " + stmt.line() + ": continue outside loop");
            emitFinallyBlocks(loopCtx.finallyDepth);
            emitResetsAboveDepth(loopCtx.scopeDepth);
            loopCtx.continueJumps.add(emit(Op.JMP, 0));
        }

        private boolean isIntLitInRange(Expr e) {
            if (e instanceof IntLit il) {
                return il.value() >= Integer.MIN_VALUE && il.value() <= Integer.MAX_VALUE;
            }
            if (e instanceof UnaryExpr ue && ue.op().equals("-") && ue.operand() instanceof IntLit il) {
                long v = -il.value();
                return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
            }
            return false;
        }

        private TypeKind inferNumericKind(Expr e) {
            if (e instanceof IntLit) return null; // flexible literal (i32 or i64)
            if (e instanceof FloatLit) return TypeKind.F64;
            if (e instanceof BoolLit) return TypeKind.BOOL;
            if (e instanceof IdentExpr id) {
                VarInfo v = lookupOptional(id.name());
                if (v != null) return v.vtype.kind();
                ThisField tf = findThisField(id.name());
                if (tf != null) return tf.sd().fields.get(tf.fieldIdx()).vtype.kind();
                return TypeKind.I64;
            }
            if (e instanceof CastExpr ce) {
                if (ce.targetType().equals("int")) return TypeKind.I32;
                if (ce.targetType().equals("double")) return TypeKind.F64;
                return TypeKind.I64;
            }
            if (e instanceof UnaryExpr ue) {
                if (ue.op().equals("!")) return TypeKind.BOOL;
                return inferNumericKind(ue.operand());
            }
            if (e instanceof BinaryExpr be) {
                switch (be.op()) {
                    case "&&", "||", "==", "!=", "<", "<=", ">", ">=" -> { return TypeKind.BOOL; }
                    default -> {}
                }
                TypeKind lk = inferNumericKind(be.left());
                TypeKind rk = inferNumericKind(be.right());
                if (lk == TypeKind.F64 || rk == TypeKind.F64) return TypeKind.F64;
                if (lk == TypeKind.I64 || rk == TypeKind.I64) return TypeKind.I64;
                if (lk == TypeKind.I32 || rk == TypeKind.I32) return TypeKind.I32;
                return null;
            }
            if (e instanceof CallExpr ce) {
                String mangled = staticMethods.get(item.ownerClass() + "#" + ce.callee());
                if (mangled == null) mangled = unqualifiedFuncs.get(ce.callee());
                if (mangled != null && funcSigs.containsKey(mangled)) {
                    FuncSig fs = funcSigs.get(mangled);
                    if (!fs.returnTypes().isEmpty()) return fs.returnTypes().get(0).kind();
                }
                return TypeKind.I64;
            }
            if (e instanceof MethodCallExpr mc) {
                if (mc.target() instanceof IdentExpr id && id.name().equals("Math")) return TypeKind.F64;
                if (mc.target() instanceof IdentExpr id && lookupOptional(id.name()) == null
                        && staticMethods.containsKey(id.name() + "#" + mc.method())) {
                    FuncSig fs = funcSigs.get(staticMethods.get(id.name() + "#" + mc.method()));
                    if (!fs.returnTypes().isEmpty()) return fs.returnTypes().get(0).kind();
                }
                if (mc.method().equals("size") || mc.method().equals("length")) return TypeKind.I64;
                if (mc.method().equals("get") && mc.target() instanceof IdentExpr id) {
                    VarInfo v = lookupOptional(id.name());
                    if (v != null && v.vtype.isRefVec()) return v.vtype.elemKind();
                }
                return TypeKind.I64;
            }
            return TypeKind.I64;
        }

        private ValueType compileExprExpected(Expr expr, ValueType expected, int targetR, Set<Integer> avoid) {
            if (expected != null && expected.kind() == TypeKind.I32) {
                if (expr instanceof IntLit il && il.value() >= Integer.MIN_VALUE && il.value() <= Integer.MAX_VALUE) {
                    emit(Op.PUSH_I32, (int) il.value());
                    return ValueType.i32();
                }
                if (expr instanceof UnaryExpr ue && ue.op().equals("-") && ue.operand() instanceof IntLit il) {
                    long v = -il.value();
                    if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) {
                        emit(Op.PUSH_I32, (int) v);
                        return ValueType.i32();
                    }
                }
                ValueType vt = compileExpr(expr, targetR, avoid);
                if (vt.kind() == TypeKind.I64) {
                    emit(Op.I64_TO_I32);
                    return ValueType.i32();
                }
                return vt;
            }
            ValueType vt = compileExpr(expr, targetR, avoid);
            if (expected != null) {
                if (expected.kind() == TypeKind.I64 && vt.kind() == TypeKind.I32) {
                    emit(Op.I32_TO_I64);
                    return ValueType.i64();
                }
                if (expected.kind() == TypeKind.F64 && vt.kind() == TypeKind.I32) {
                    emit(Op.I32_TO_F64);
                    return ValueType.f64();
                }
                if (expected.kind() == TypeKind.F64 && vt.kind() == TypeKind.I64) {
                    emit(Op.I64_TO_F64);
                    return ValueType.f64();
                }
            }
            return vt;
        }

        private ValueType compileExpr(Expr expr, int targetR, Set<Integer> avoid) {
            if (expr instanceof IntLit il) { emit(Op.PUSH_I64, il.value()); return ValueType.i64(); }
            if (expr instanceof FloatLit fl) { emit(Op.PUSH_F64, Double.doubleToRawLongBits(fl.value())); return ValueType.f64(); }
            if (expr instanceof BoolLit bl) { emit(Op.PUSH_BOOL, bl.value() ? 1 : 0); return ValueType.boolType(); }
            if (expr instanceof StrLit sl) { emit(Op.PUSH_STR_LIT, internString(sl.value())); return ValueType.refStr(-1); }
            if (expr instanceof ThisExpr te) {
                if (!item.isInstance()) throw new CompileException("Line " + te.line() + ": 'this' in static context");
                VarInfo tv = scopes.get(0).get("this");
                emit(Op.LOAD_LOCAL, tv.localIdx);
                return tv.vtype;
            }
            if (expr instanceof IdentExpr id) {
                VarInfo v = lookupOptional(id.name());
                if (v != null) { emit(Op.LOAD_LOCAL, v.localIdx); return v.vtype; }
                ThisField tf = findThisField(id.name());
                if (tf != null) {
                    FieldDef fdef = tf.sd().fields.get(tf.fieldIdx());
                    emit(Op.LOAD_LOCAL, tf.thisVar().localIdx);
                    if (fdef.vtype.kind() == TypeKind.STRUCT) {
                        emit(Op.GET_SUBSTRUCT_REF, tf.fieldIdx(), fdef.offset);
                        return ValueType.refStruct(tf.thisVar().region, fdef.vtype.structIdx());
                    }
                    emit(Op.GET_FIELD, tf.fieldIdx(), fdef.offset);
                    return fdef.vtype;
                }
                throw new CompileException("Line " + id.line() + ": undefined variable '" + id.name() + "'");
            }
            if (expr instanceof UnaryExpr ue) {
                ValueType vt = compileExpr(ue.operand(), -1, avoid);
                if (ue.op().equals("-")) {
                    if (vt.kind() == TypeKind.F64) { emit(Op.FNEG); return ValueType.f64(); }
                    if (vt.kind() == TypeKind.I32) { emit(Op.I32_NEG); return ValueType.i32(); }
                    emit(Op.NEG);
                    return ValueType.i64();
                }
                if (ue.op().equals("!")) { emit(Op.NOT); return ValueType.boolType(); }
                throw new CompileException("Line " + ue.line() + ": unsupported unary op " + ue.op());
            }
            if (expr instanceof CastExpr ce) {
                ValueType vt = compileExpr(ce.operand(), -1, avoid);
                if (ce.targetType().equals("double")) {
                    if (vt.kind() == TypeKind.I32) emit(Op.I32_TO_F64);
                    else if (vt.kind() == TypeKind.I64) emit(Op.I64_TO_F64);
                    return ValueType.f64();
                }
                if (ce.targetType().equals("int")) {
                    if (vt.kind() == TypeKind.F64) emit(Op.F64_TO_I32);
                    else if (vt.kind() == TypeKind.I64) emit(Op.I64_TO_I32);
                    return ValueType.i32();
                }
                if (vt.kind() == TypeKind.F64) emit(Op.F64_TO_I64);
                else if (vt.kind() == TypeKind.I32) emit(Op.I32_TO_I64);
                return ValueType.i64();
            }
            if (expr instanceof BinaryExpr be) {
                if (be.op().equals("&&")) {
                    compileExpr(be.left(), -1, avoid);
                    emit(Op.DUP);
                    int jEnd = emit(Op.JMP_IF_FALSE, 0);
                    emit(Op.POP);
                    compileExpr(be.right(), -1, avoid);
                    code.get(jEnd).arg0 = code.size();
                    return ValueType.boolType();
                }
                if (be.op().equals("||")) {
                    compileExpr(be.left(), -1, avoid);
                    emit(Op.DUP);
                    emit(Op.NOT);
                    int jEnd = emit(Op.JMP_IF_FALSE, 0);
                    emit(Op.POP);
                    compileExpr(be.right(), -1, avoid);
                    code.get(jEnd).arg0 = code.size();
                    return ValueType.boolType();
                }
                TypeKind lkHint = inferNumericKind(be.left());
                TypeKind rkHint = inferNumericKind(be.right());
                boolean useI32 = (lkHint == TypeKind.I32 && (rkHint == TypeKind.I32 || (rkHint == null && isIntLitInRange(be.right()))))
                        || (rkHint == TypeKind.I32 && (lkHint == TypeKind.I32 || (lkHint == null && isIntLitInRange(be.left()))));
                ValueType targetPairType = null;
                if (useI32) {
                    targetPairType = ValueType.i32();
                } else if (lkHint == TypeKind.F64 || rkHint == TypeKind.F64) {
                    targetPairType = ValueType.f64();
                } else if (lkHint == TypeKind.I32 || rkHint == TypeKind.I32) {
                    targetPairType = ValueType.i64();
                }
                ValueType lt = targetPairType != null
                        ? compileExprExpected(be.left(), targetPairType, -1, avoid)
                        : compileExpr(be.left(), -1, avoid);
                ValueType rt = targetPairType != null
                        ? compileExprExpected(be.right(), targetPairType, -1, avoid)
                        : compileExpr(be.right(), -1, avoid);
                if (lt.isRefStr() && rt.isRefStr()) {
                    if (be.op().equals("+")) {
                        boolean useT = targetR >= 0 && !openVecRegions.contains(targetR) && (avoid == null || !avoid.contains(targetR));
                        int r = useT ? targetR : pickFreeScratchRegion(be.line(), avoid);
                        ensureMarked(r);
                        emit(Op.STR_CONCAT, r);
                        return ValueType.refStr(r);
                    }
                    if (be.op().equals("==")) { emit(Op.STR_EQ); return ValueType.boolType(); }
                    if (be.op().equals("!=")) { emit(Op.STR_EQ); emit(Op.NOT); return ValueType.boolType(); }
                    throw new CompileException("Line " + be.line() + ": unsupported String op " + be.op());
                }
                if (lt.kind() == TypeKind.F64 && rt.kind() == TypeKind.F64) {
                    return switch (be.op()) {
                        case "+" -> { emit(Op.FADD); yield ValueType.f64(); }
                        case "-" -> { emit(Op.FSUB); yield ValueType.f64(); }
                        case "*" -> { emit(Op.FMUL); yield ValueType.f64(); }
                        case "/" -> { emit(Op.FDIV); yield ValueType.f64(); }
                        case "==" -> { emit(Op.FEQ); yield ValueType.boolType(); }
                        case "!=" -> { emit(Op.FNEQ); yield ValueType.boolType(); }
                        case "<" -> { emit(Op.FLT); yield ValueType.boolType(); }
                        case "<=" -> { emit(Op.FLE); yield ValueType.boolType(); }
                        case ">" -> { emit(Op.FGT); yield ValueType.boolType(); }
                        case ">=" -> { emit(Op.FGE); yield ValueType.boolType(); }
                        default -> throw new CompileException("Line " + be.line() + ": unsupported double op " + be.op());
                    };
                }
                if (lt.kind() == TypeKind.I32 && rt.kind() == TypeKind.I32) {
                    return switch (be.op()) {
                        case "+" -> { emit(Op.I32_ADD); yield ValueType.i32(); }
                        case "-" -> { emit(Op.I32_SUB); yield ValueType.i32(); }
                        case "*" -> { emit(Op.I32_MUL); yield ValueType.i32(); }
                        case "/" -> { emit(Op.I32_DIV); yield ValueType.i32(); }
                        case "%" -> { emit(Op.I32_MOD); yield ValueType.i32(); }
                        case "&" -> { emit(Op.I32_BAND); yield ValueType.i32(); }
                        case "|" -> { emit(Op.I32_BOR); yield ValueType.i32(); }
                        case "^" -> { emit(Op.I32_BXOR); yield ValueType.i32(); }
                        case "<<" -> { emit(Op.I32_SHL); yield ValueType.i32(); }
                        case ">>" -> { emit(Op.I32_SHR); yield ValueType.i32(); }
                        case ">>>" -> { emit(Op.I32_USHR); yield ValueType.i32(); }
                        case "==" -> { emit(Op.I32_EQ); yield ValueType.boolType(); }
                        case "!=" -> { emit(Op.I32_NEQ); yield ValueType.boolType(); }
                        case "<" -> { emit(Op.I32_LT); yield ValueType.boolType(); }
                        case "<=" -> { emit(Op.I32_LE); yield ValueType.boolType(); }
                        case ">" -> { emit(Op.I32_GT); yield ValueType.boolType(); }
                        case ">=" -> { emit(Op.I32_GE); yield ValueType.boolType(); }
                        default -> throw new CompileException("Line " + be.line() + ": unsupported int op " + be.op());
                    };
                }
                return switch (be.op()) {
                    case "+" -> { emit(Op.ADD); yield ValueType.i64(); }
                    case "-" -> { emit(Op.SUB); yield ValueType.i64(); }
                    case "*" -> { emit(Op.MUL); yield ValueType.i64(); }
                    case "/" -> { emit(Op.DIV); yield ValueType.i64(); }
                    case "%" -> { emit(Op.MOD); yield ValueType.i64(); }
                    case "&" -> { emit(Op.BAND); yield ValueType.i64(); }
                    case "|" -> { emit(Op.BOR); yield ValueType.i64(); }
                    case "^" -> { emit(Op.BXOR); yield ValueType.i64(); }
                    case "<<" -> { emit(Op.SHL); yield ValueType.i64(); }
                    case ">>" -> { emit(Op.SHR); yield ValueType.i64(); }
                    case ">>>" -> { emit(Op.USHR); yield ValueType.i64(); }
                    case "==" -> { emit(Op.EQ); yield ValueType.boolType(); }
                    case "!=" -> { emit(Op.NEQ); yield ValueType.boolType(); }
                    case "<" -> { emit(Op.LT); yield ValueType.boolType(); }
                    case "<=" -> { emit(Op.LE); yield ValueType.boolType(); }
                    case ">" -> { emit(Op.GT); yield ValueType.boolType(); }
                    case ">=" -> { emit(Op.GE); yield ValueType.boolType(); }
                    default -> throw new CompileException("Line " + be.line() + ": unsupported op " + be.op());
                };
            }
            if (expr instanceof NewExpr ne) return compileNew(ne, targetR, avoid);
            if (expr instanceof FieldExpr fe) {
                ValueType objT = compileExpr(fe.target(), -1, avoid);
                if (!objT.isRefStruct()) throw new CompileException("Line " + fe.line() + ": field access requires value class ref");
                StructDef sd = structs.get(objT.structIdx());
                int fidx = sd.fieldIndex(fe.field());
                FieldDef fdef = sd.fields.get(fidx);
                if (fdef.vtype.kind() == TypeKind.STRUCT) {
                    emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset);
                    return ValueType.refStruct(objT.region(), fdef.vtype.structIdx());
                }
                emit(Op.GET_FIELD, fidx, fdef.offset);
                return fdef.vtype;
            }
            if (expr instanceof MethodCallExpr mc) return compileMethodCall(mc, targetR, avoid);
            if (expr instanceof CallExpr ce) return compileCall(ce, targetR, avoid);
            throw new CompileException("Line " + expr.line() + ": unsupported expression");
        }

        private int[] findTrivialCtorFieldMap(String cname, int argCount) {
            ClassDecl cd = classDecls.get(cname);
            Integer sidxObj = structMap.get(cname);
            if (cd == null || sidxObj == null) return null;
            StructDef sd = structs.get(sidxObj);
            if (argCount != sd.fields.size()) return null;

            String ctorKey = cname + "#" + argCount;
            if (!constructors.containsKey(ctorKey)) {
                // Record or default positional field init
                int[] identity = new int[sd.fields.size()];
                for (int i = 0; i < identity.length; i++) identity[i] = i;
                return identity;
            }
            ConstructorDecl match = null;
            for (ConstructorDecl ctor : cd.constructors()) {
                if (ctor.params().size() == argCount) {
                    match = ctor;
                    break;
                }
            }
            if (match == null || match.body().size() != sd.fields.size()) return null;

            Map<String, Integer> paramIdx = new HashMap<>();
            for (int i = 0; i < match.params().size(); i++) {
                paramIdx.put(match.params().get(i).name(), i);
            }
            int[] fieldToArg = new int[sd.fields.size()];
            Arrays.fill(fieldToArg, -1);
            for (Stmt s : match.body()) {
                if (!(s instanceof AssignStmt as) || !as.op().equals("=")) return null;
                if (!(as.value() instanceof IdentExpr rhs)) return null;
                Integer pIdx = paramIdx.get(rhs.name());
                if (pIdx == null) return null;
                String fname = null;
                if (as.target() instanceof FieldExpr fe && fe.target() instanceof ThisExpr) {
                    fname = fe.field();
                } else if (as.target() instanceof IdentExpr lhs && !paramIdx.containsKey(lhs.name())) {
                    fname = lhs.name();
                }
                if (fname == null) return null;
                int fidx = -1;
                for (int fi = 0; fi < sd.fields.size(); fi++) {
                    if (sd.fields.get(fi).name.equals(fname)) { fidx = fi; break; }
                }
                if (fidx < 0 || fieldToArg[fidx] != -1) return null;
                fieldToArg[fidx] = pIdx;
            }
            for (int v : fieldToArg) if (v < 0) return null;
            return fieldToArg;
        }

        private boolean exprMentionsVar(Expr e, String name) {
            if (e instanceof IdentExpr id) return id.name().equals(name);
            if (e instanceof UnaryExpr ue) return exprMentionsVar(ue.operand(), name);
            if (e instanceof CastExpr ce) return exprMentionsVar(ce.operand(), name);
            if (e instanceof BinaryExpr be) return exprMentionsVar(be.left(), name) || exprMentionsVar(be.right(), name);
            if (e instanceof FieldExpr fe) return exprMentionsVar(fe.target(), name);
            if (e instanceof CallExpr ce) {
                for (Expr a : ce.args()) if (exprMentionsVar(a, name)) return true;
                return false;
            }
            if (e instanceof MethodCallExpr mc) {
                if (exprMentionsVar(mc.target(), name)) return true;
                for (Expr a : mc.args()) if (exprMentionsVar(a, name)) return true;
                return false;
            }
            if (e instanceof NewExpr ne) {
                for (Expr a : ne.args()) if (exprMentionsVar(a, name)) return true;
                return false;
            }
            return false;
        }

        /**
         * Initializes all fields of the struct ref currently on top of the stack IN PLACE.
         * Leaves the struct ref on top of the stack. Recursively inlines nested trivial NewExprs.
         */
        private void emitInlineStructInit(StructDef sd, int[] fieldToArg, List<Expr> args, int dstRegion, Set<Integer> av) {
            Set<Integer> childAvoid = av.contains(dstRegion) ? av : addRegionToSet(av, dstRegion);
            for (int fidx = 0; fidx < sd.fields.size(); fidx++) {
                FieldDef fdef = sd.fields.get(fidx);
                Expr argExpr = args.get(fieldToArg[fidx]);
                emit(Op.DUP);
                if (fdef.vtype.kind() == TypeKind.STRUCT) {
                    emit(Op.GET_SUBSTRUCT_REF, fidx, fdef.offset);
                    StructDef subSd = structs.get(fdef.vtype.structIdx());
                    if (argExpr instanceof NewExpr subNe
                            && structMap.containsKey(subNe.typ().name())
                            && structMap.get(subNe.typ().name()) == fdef.vtype.structIdx()) {
                        int[] subMap = findTrivialCtorFieldMap(subNe.typ().name(), subNe.args().size());
                        if (subMap != null) {
                            emitInlineStructInit(subSd, subMap, subNe.args(), dstRegion, childAvoid);
                            emit(Op.POP);
                            continue;
                        }
                    }
                    pushScope();
                    compileExpr(argExpr, -1, childAvoid);
                    emit(Op.COPY_STRUCT, fdef.vtype.structIdx());
                    popScope();
                } else {
                    ValueType vt = compileExprExpected(argExpr, fdef.vtype, -1, childAvoid);
                    if (fdef.vtype.kind() == TypeKind.UNION) {
                        packToUnionIfNeeded(vt, fdef.vtype, argExpr.line(), -1, childAvoid);
                    }
                    emit(Op.SET_FIELD, fidx, fdef.offset);
                }
            }
        }

        private ValueType compileNew(NewExpr expr, int targetR, Set<Integer> avoid) {
            Set<Integer> av = avoid == null ? Set.of() : avoid;
            if (expr.typ().isMap()) {
                int cap = 64;
                if (expr.args().size() == 1 && expr.args().get(0) instanceof IntLit il) cap = (int) il.value();
                int r;
                if (targetR >= 0 && !openVecRegions.contains(targetR) && !av.contains(targetR)) r = targetR;
                else { r = pickFreeScratchRegion(expr.line(), av); ensureMarked(r); }
                emit(Op.MAP_NEW, r, cap);
                return ValueType.refMapI64(r);
            }
            String cname = expr.typ().name();
            if (!structMap.containsKey(cname)) throw new CompileException("Line " + expr.line() + ": unknown class '" + cname + "'");
            int sidx = structMap.get(cname);
            StructDef sd = structs.get(sidx);
            int r;
            if (targetR >= 0 && !openVecRegions.contains(targetR) && !av.contains(targetR)) r = targetR;
            else { r = pickFreeScratchRegion(expr.line(), av); ensureMarked(r); }

            int[] trivialMap = findTrivialCtorFieldMap(cname, expr.args().size());
            ValueType objVt = ValueType.refStruct(r, sidx);
            if (trivialMap != null) {
                emit(sd.fields.isEmpty() ? Op.ALLOC_STRUCT : Op.ALLOC_STRUCT_RAW, r, sidx);
                emitInlineStructInit(sd, trivialMap, expr.args(), r, av);
                return objVt;
            }
            emit(Op.ALLOC_STRUCT, r, sidx);

            String ctorKey = cname + "#" + expr.args().size();
            if (constructors.containsKey(ctorKey)) {
                FuncSig ctorSig = funcSigs.get(constructors.get(ctorKey));
                int objLoc = allocLocal(objVt);
                emit(Op.STORE_LOCAL, objLoc);

                pushScope();
                emit(Op.LOAD_LOCAL, objLoc);
                List<ValueType> argTypes = new ArrayList<>();
                argTypes.add(objVt);
                Set<Integer> childAvoid = av.contains(r) ? av : addRegionToSet(av, r);
                for (int i = 0; i < expr.args().size(); i++) {
                    ValueType expectedPt = ctorSig.paramTypes().get(i + 1);
                    ValueType at = compileExprExpected(expr.args().get(i), expectedPt, -1, childAvoid);
                    at = packToUnionIfNeeded(at, expectedPt, expr.line(), -1, childAvoid);
                    argTypes.add(at);
                }
                emitInvoke(ctorSig, argTypes, expr.line(), -1, childAvoid);
                popScope();

                emit(Op.LOAD_LOCAL, objLoc);
                return objVt;
            }
            if (expr.args().isEmpty()) return objVt;
            throw new CompileException("Line " + expr.line() + ": no matching constructor for " + cname);
        }

        private ValueType emitInvoke(FuncSig callee, List<ValueType> argTypes, int line, int targetR, Set<Integer> avoid) {
            Set<Integer> av = avoid == null ? Set.of() : avoid;
            int[] rmap = new int[callee.numRegions()];
            Set<Integer> used = new HashSet<>();
            for (int i = 0; i < argTypes.size(); i++) {
                ValueType at = argTypes.get(i);
                ValueType exp = callee.paramTypes().get(i);
                if (exp.isRef() && exp.region() >= 0) {
                    int bound = at.region() >= 0 ? at.region() : pickFreeScratchRegion(line, av);
                    rmap[exp.region()] = bound;
                    used.add(bound);
                }
            }
            int outCallerR = -1;
            if (callee.outRegion() >= 0) {
                if (targetR >= 0 && !openVecRegions.contains(targetR) && !av.contains(targetR)) {
                    outCallerR = targetR;
                } else {
                    Set<Integer> uav = new HashSet<>(used);
                    uav.addAll(av);
                    outCallerR = pickFreeScratchRegion(line, uav);
                    ensureMarked(outCallerR);
                }
                rmap[callee.outRegion()] = outCallerR;
                used.add(outCallerR);
            }
            List<Integer> freePool = new ArrayList<>();
            for (int r : sig.scratchRegions()) {
                if (!openVecRegions.contains(r) && r != outCallerR && !av.contains(r)) freePool.add(r);
            }
            if (freePool.isEmpty()) {
                for (int r : sig.scratchRegions()) {
                    if (!openVecRegions.contains(r) && r != outCallerR) freePool.add(r);
                }
            }
            if (freePool.isEmpty() && !callee.scratchRegions().isEmpty()) {
                throw new CompileException("Line " + line + ": no free Data Stack for callee '" + callee.name() + "'");
            }
            for (int i = 0; i < callee.scratchRegions().size(); i++) {
                rmap[callee.scratchRegions().get(i)] = freePool.get(i % freePool.size());
            }
            emit(Op.INVOKE, callee.index(), 0, rmap);
            if (callee.returnTypes().isEmpty()) return ValueType.voidType();
            ValueType rt = callee.returnTypes().get(0);
            return (rt.isRef() && rt.region() >= 0) ? rt.withRegion(outCallerR) : rt;
        }

        private ValueType compileCall(CallExpr expr, int targetR, Set<Integer> avoid) {
            if (item.isInstance() && methods.containsKey(item.ownerClass() + "#" + expr.callee())) {
                return compileMethodCall(new MethodCallExpr(new ThisExpr(expr.line()), expr.callee(), List.of(), expr.args(), expr.line()), targetR, avoid);
            }
            String mangled = staticMethods.get(item.ownerClass() + "#" + expr.callee());
            if (mangled == null) mangled = unqualifiedFuncs.get(expr.callee());
            if (mangled == null || !funcSigs.containsKey(mangled)) {
                throw new CompileException("Line " + expr.line() + ": undefined method '" + expr.callee() + "'");
            }
            FuncSig callee = funcSigs.get(mangled);
            if (expr.args().size() != callee.paramTypes().size()) {
                throw new CompileException("Line " + expr.line() + ": wrong arg count for " + expr.callee());
            }
            List<ValueType> argTypes = new ArrayList<>();
            for (int i = 0; i < expr.args().size(); i++) {
                ValueType expectedPt = callee.paramTypes().get(i);
                ValueType at = compileExprExpected(expr.args().get(i), expectedPt, -1, avoid);
                at = packToUnionIfNeeded(at, expectedPt, expr.line(), -1, avoid);
                argTypes.add(at);
            }
            return emitInvoke(callee, argTypes, expr.line(), targetR, avoid);
        }

        private ValueType compileMethodCall(MethodCallExpr expr, int targetR, Set<Integer> avoid) {
            // System.out.println(x)
            if (expr.target() instanceof FieldExpr fe
                    && fe.target() instanceof IdentExpr id
                    && id.name().equals("System")
                    && fe.field().equals("out")
                    && expr.method().equals("println")) {
                ValueType vt = compileExpr(expr.args().get(0), -1, avoid);
                if (vt.kind() == TypeKind.I32) emit(Op.PRINT_I32);
                else if (vt.kind() == TypeKind.I64) emit(Op.PRINT_I64);
                else if (vt.kind() == TypeKind.F64) emit(Op.PRINT_F64);
                else if (vt.kind() == TypeKind.BOOL) emit(Op.PRINT_BOOL);
                else if (vt.isRefStr()) emit(Op.PRINT_STR);
                else if (vt.isRef() && vt.elemKind() == TypeKind.I64) emit(Op.PRINT_VEC_I64);
                else throw new CompileException("Line " + expr.line() + ": System.out.println does not support " + vt);
                return ValueType.voidType();
            }

            // Math.sqrt / Math.sin / Math.cos / Math.abs (double)
            if (expr.target() instanceof IdentExpr id
                    && id.name().equals("Math")
                    && expr.args().size() == 1
                    && (expr.method().equals("sqrt") || expr.method().equals("sin")
                        || expr.method().equals("cos") || expr.method().equals("abs"))) {
                ValueType vt = compileExpr(expr.args().get(0), -1, avoid);
                if (vt.kind() == TypeKind.I32) emit(Op.I32_TO_F64);
                else if (vt.kind() == TypeKind.I64) emit(Op.I64_TO_F64);
                else if (vt.kind() != TypeKind.F64) throw new CompileException("Line " + expr.line() + ": Math." + expr.method() + " expects numeric argument");
                switch (expr.method()) {
                    case "sqrt" -> emit(Op.FSQRT);
                    case "sin" -> emit(Op.FSIN);
                    case "cos" -> emit(Op.FCOS);
                    case "abs" -> emit(Op.FABS);
                }
                return ValueType.f64();
            }

            // Static method call: ClassName.method(...)
            if (expr.target() instanceof IdentExpr id && lookupOptional(id.name()) == null
                    && staticMethods.containsKey(id.name() + "#" + expr.method())) {
                FuncSig callee = funcSigs.get(staticMethods.get(id.name() + "#" + expr.method()));
                List<ValueType> argTypes = new ArrayList<>();
                for (int i = 0; i < expr.args().size(); i++) {
                    ValueType expectedPt = callee.paramTypes().get(i);
                    ValueType at = compileExprExpected(expr.args().get(i), expectedPt, -1, avoid);
                    at = packToUnionIfNeeded(at, expectedPt, expr.line(), -1, avoid);
                    argTypes.add(at);
                }
                return emitInvoke(callee, argTypes, expr.line(), targetR, avoid);
            }

            // ArrayList.add(val) on open Data Stack tip (or resumed GvmArena tip)
            if (expr.method().equals("add") && expr.target() instanceof IdentExpr id) {
                VarInfo var = lookupOptional(id.name());
                if (var != null && var.vtype.isRefVec()) {
                    boolean resumedArena = false;
                    if (!var.isOpenVec) {
                        if (sig.arenaRegion() >= 0 && var.region == sig.arenaRegion() && !openVecRegions.contains(var.region)) {
                            emit(Op.LOAD_LOCAL, var.localIdx);
                            if (var.vecElemKind == TypeKind.I64) emit(Op.VEC_RESUME_I64, var.region);
                            else if (var.vecElemKind == TypeKind.F64) emit(Op.VEC_RESUME_F64, var.region);
                            else emit(Op.VEC_RESUME_STRUCT, var.region, var.vecStructIdx);
                            openVecRegions.add(var.region);
                            resumedArena = true;
                        } else {
                            throw new CompileException("Line " + expr.line() + ": cannot add to '" + var.name + "'—ArrayList does not own an open Data Stack tip");
                        }
                    }
                    Expr arg = expr.args().get(0);
                    if (var.vecElemKind == TypeKind.I64) {
                        ValueType vt = compileExprExpected(arg, ValueType.i64(), -1, avoid);
                        if (vt.kind() != TypeKind.I64) throw new CompileException("Line " + expr.line() + ": add expects long/int");
                        emit(Op.VEC_PUSH_I64, var.region);
                    } else if (var.vecElemKind == TypeKind.F64) {
                        ValueType vt = compileExprExpected(arg, ValueType.f64(), -1, avoid);
                        if (vt.kind() != TypeKind.F64) throw new CompileException("Line " + expr.line() + ": add expects double");
                        emit(Op.VEC_PUSH_F64, var.region);
                    } else {
                        Set<Integer> av = new HashSet<>(avoid == null ? Set.of() : avoid);
                        av.add(var.region);
                        // Optimization #1: Emplace-at-tip directly onto var.region (zero temp alloc, zero copy, zero MARK/RESET!)
                        if (arg instanceof NewExpr ne
                                && structMap.containsKey(ne.typ().name())
                                && structMap.get(ne.typ().name()) == var.vecStructIdx
                                && !exprMentionsVar(arg, var.name)) {
                            StructDef sd = structs.get(var.vecStructIdx);
                            int[] trivialMap = findTrivialCtorFieldMap(ne.typ().name(), ne.args().size());
                            if (trivialMap != null) {
                                emit(Op.VEC_EMPLACE_STRUCT, var.region, var.vecStructIdx);
                                emitInlineStructInit(sd, trivialMap, ne.args(), var.region, av);
                                emit(Op.POP);
                            } else {
                                // Non-trivial constructor: still emplace directly at tip & run ctor on emplaced ref
                                emit(Op.VEC_EMPLACE_STRUCT, var.region, var.vecStructIdx);
                                ValueType objVt = ValueType.refStruct(var.region, var.vecStructIdx);
                                String ctorKey = ne.typ().name() + "#" + ne.args().size();
                                if (constructors.containsKey(ctorKey)) {
                                    FuncSig ctorSig = funcSigs.get(constructors.get(ctorKey));
                                    int objLoc = allocLocal(objVt);
                                    emit(Op.STORE_LOCAL, objLoc);
                                    pushScope();
                                    emit(Op.LOAD_LOCAL, objLoc);
                                    List<ValueType> argTypes = new ArrayList<>();
                                    argTypes.add(objVt);
                                    for (int i = 0; i < ne.args().size(); i++) {
                                        ValueType expectedPt = ctorSig.paramTypes().get(i + 1);
                                        ValueType at = compileExprExpected(ne.args().get(i), expectedPt, -1, av);
                                        at = packToUnionIfNeeded(at, expectedPt, ne.line(), -1, av);
                                        argTypes.add(at);
                                    }
                                    emitInvoke(ctorSig, argTypes, ne.line(), -1, av);
                                    popScope();
                                } else {
                                    emit(Op.POP);
                                }
                            }
                        } else {
                            // Lazy scope: only emits MARK/RESET if `arg` actually allocates a temporary!
                            pushScope();
                            ValueType vt = compileExpr(arg, -1, av);
                            if (!vt.isRefStruct() || vt.structIdx() != var.vecStructIdx) {
                                throw new CompileException("Line " + expr.line() + ": add element type mismatch");
                            }
                            emit(Op.VEC_PUSH_STRUCT, var.region, var.vecStructIdx);
                            popScope();
                        }
                    }
                    if (resumedArena) {
                        emit(Op.VEC_CLOSE, var.region);
                        openVecRegions.remove(var.region);
                    }
                    return ValueType.voidType();
                }
            }

            ValueType recvT = compileExpr(expr.target(), -1, avoid);

            // ArrayList / List
            if (recvT.isRefVec()) {
                return switch (expr.method()) {
                    case "size" -> { emit(Op.VEC_LEN); yield ValueType.i64(); }
                    case "get" -> {
                        Expr idxExpr = expr.args().get(0);
                        if (idxExpr instanceof IntLit il && il.value() >= 0 && il.value() <= Integer.MAX_VALUE) {
                            emit(Op.PUSH_I32, (int) il.value());
                        } else {
                            compileExpr(idxExpr, -1, avoid);
                        }
                        if (recvT.elemKind() == TypeKind.I64) { emit(Op.VEC_GET_I64); yield ValueType.i64(); }
                        if (recvT.elemKind() == TypeKind.F64) { emit(Op.VEC_GET_F64); yield ValueType.f64(); }
                        emit(Op.VEC_GET_ELEM_REF, recvT.structIdx());
                        yield ValueType.refStruct(recvT.region(), recvT.structIdx());
                    }
                    case "set" -> {
                        Expr idxExpr = expr.args().get(0);
                        if (idxExpr instanceof IntLit il && il.value() >= 0 && il.value() <= Integer.MAX_VALUE) {
                            emit(Op.PUSH_I32, (int) il.value());
                        } else {
                            compileExpr(idxExpr, -1, avoid);
                        }
                        if (recvT.elemKind() == TypeKind.I64) {
                            compileExprExpected(expr.args().get(1), ValueType.i64(), -1, avoid);
                            emit(Op.VEC_SET_I64);
                        } else if (recvT.elemKind() == TypeKind.F64) {
                            compileExprExpected(expr.args().get(1), ValueType.f64(), -1, avoid);
                            emit(Op.VEC_SET_F64);
                        } else {
                            emit(Op.VEC_GET_ELEM_REF, recvT.structIdx());
                            Set<Integer> av = new HashSet<>(avoid == null ? Set.of() : avoid);
                            av.add(recvT.region());
                            int tmpR = pickFreeScratchRegion(expr.line(), av);
                            emit(Op.MARK, tmpR);
                            regionMarkDepth[tmpR]++;
                            compileExpr(expr.args().get(1), tmpR, av);
                            emit(Op.COPY_STRUCT, recvT.structIdx());
                            emit(Op.RESET, tmpR);
                            regionMarkDepth[tmpR]--;
                        }
                        yield ValueType.voidType();
                    }
                    default -> throw new CompileException("Line " + expr.line() + ": unsupported ArrayList method '" + expr.method() + "'");
                };
            }

            // String
            if (recvT.isRefStr()) {
                return switch (expr.method()) {
                    case "length" -> { emit(Op.STR_LEN); yield ValueType.i64(); }
                    case "equals" -> { compileExpr(expr.args().get(0), -1, avoid); emit(Op.STR_EQ); yield ValueType.boolType(); }
                    default -> throw new CompileException("Line " + expr.line() + ": unsupported String method '" + expr.method() + "'");
                };
            }

            // HashMap
            if (recvT.isRefMap()) {
                return switch (expr.method()) {
                    case "put" -> {
                        compileExprExpected(expr.args().get(0), ValueType.i64(), -1, avoid);
                        compileExprExpected(expr.args().get(1), ValueType.i64(), -1, avoid);
                        emit(Op.MAP_SET);
                        yield ValueType.voidType();
                    }
                    case "get" -> { compileExprExpected(expr.args().get(0), ValueType.i64(), -1, avoid); emit(Op.MAP_GET); yield ValueType.i64(); }
                    case "size" -> { emit(Op.MAP_LEN); yield ValueType.i64(); }
                    case "remove" -> { compileExprExpected(expr.args().get(0), ValueType.i64(), -1, avoid); emit(Op.MAP_DELETE); yield ValueType.voidType(); }
                    default -> throw new CompileException("Line " + expr.line() + ": unsupported HashMap method '" + expr.method() + "'");
                };
            }

            // Value class method or record accessor
            if (recvT.isRefStruct()) {
                String sname = structs.get(recvT.structIdx()).name;
                String mkey = sname + "#" + expr.method();
                if (methods.containsKey(mkey)) {
                    FuncSig callee = funcSigs.get(methods.get(mkey));
                    List<ValueType> argTypes = new ArrayList<>();
                    argTypes.add(recvT);
                    for (int i = 0; i < expr.args().size(); i++) {
                        ValueType expectedPt = callee.paramTypes().get(i + 1);
                        ValueType at = compileExprExpected(expr.args().get(i), expectedPt, -1, avoid);
                        at = packToUnionIfNeeded(at, expectedPt, expr.line(), -1, avoid);
                        argTypes.add(at);
                    }
                    return emitInvoke(callee, argTypes, expr.line(), targetR, avoid);
                }
                ClassDecl cd = classDecls.get(sname);
                if (cd != null && cd.isRecord() && expr.args().isEmpty()) {
                    StructDef sd = structs.get(recvT.structIdx());
                    for (int i = 0; i < sd.fields.size(); i++) {
                        FieldDef fdef = sd.fields.get(i);
                        if (fdef.name.equals(expr.method())) {
                            if (fdef.vtype.kind() == TypeKind.STRUCT) {
                                emit(Op.GET_SUBSTRUCT_REF, i, fdef.offset);
                                return ValueType.refStruct(recvT.region(), fdef.vtype.structIdx());
                            }
                            emit(Op.GET_FIELD, i, fdef.offset);
                            return fdef.vtype;
                        }
                    }
                }
                throw new CompileException("Line " + expr.line() + ": class '" + sname + "' has no method '" + expr.method() + "'");
            }

            // Closed interface (sealed interface) inline tagged union dispatch
            if (recvT.isRefUnion()) {
                UnionDef ud = unions.get(recvT.structIdx());
                if (ud.implStructs.isEmpty()) throw new CompileException("Line " + expr.line() + ": interface '" + ud.name + "' has no implementors");
                int uLoc = allocLocal(recvT);
                emit(Op.STORE_LOCAL, uLoc);

                List<int[]> argLocs = new ArrayList<>();
                List<ValueType> argVts = new ArrayList<>();
                for (Expr ae : expr.args()) {
                    ValueType at = compileExpr(ae, -1, avoid);
                    int aloc = allocLocal(at);
                    emit(Op.STORE_LOCAL, aloc);
                    argLocs.add(new int[]{aloc});
                    argVts.add(at);
                }

                List<Integer> endJumps = new ArrayList<>();
                ValueType resT = ValueType.voidType();
                for (int tag = 0; tag < ud.implStructs.size(); tag++) {
                    int sidx = ud.implStructs.get(tag);
                    String sname = structs.get(sidx).name;
                    FuncSig callee = funcSigs.get(methods.get(sname + "#" + expr.method()));
                    boolean isLast = tag == ud.implStructs.size() - 1;
                    int skipJmp = -1;
                    if (!isLast) {
                        emit(Op.LOAD_LOCAL, uLoc);
                        emit(Op.UNION_TAG);
                        emit(Op.PUSH_I64, tag);
                        emit(Op.EQ);
                        skipJmp = emit(Op.JMP_IF_FALSE, 0);
                    }
                    emit(Op.LOAD_LOCAL, uLoc);
                    emit(Op.UNION_UNPACK, sidx);
                    List<ValueType> callArgs = new ArrayList<>();
                    callArgs.add(ValueType.refStruct(recvT.region(), sidx));
                    for (int i = 0; i < argLocs.size(); i++) {
                        emit(Op.LOAD_LOCAL, argLocs.get(i)[0]);
                        callArgs.add(argVts.get(i));
                    }
                    resT = emitInvoke(callee, callArgs, expr.line(), targetR, avoid);
                    if (!isLast) {
                        endJumps.add(emit(Op.JMP, 0));
                        code.get(skipJmp).arg0 = code.size();
                    }
                }
                int endPc = code.size();
                for (int ej : endJumps) code.get(ej).arg0 = endPc;
                return resT;
            }

            throw new CompileException("Line " + expr.line() + ": cannot call method '" + expr.method() + "' on " + recvT);
        }
    }
}
