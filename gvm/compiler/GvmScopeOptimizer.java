package gvm.compiler;

import java.io.IOException;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Automatic Escape Analysis & Zero-GC Scope Injector for regular Java (.class) callers of
 * `.jless` {@code GvmManaged} data structures, built directly on JDK 25's {@code java.lang.classfile} API.
 *
 * For every local allocation of a `.jless` managed class (e.g. {@code RBTree t = RBTree.create();}):
 * - Runs intra-procedural fixed-point abstract operand-stack escape analysis.
 * - If {@code t} NEVER escapes the method (no field/array store, return, throw, lambda capture,
 *   or pass to an unknown method):
 *     1. Scalar-replaces the wrapper object into a local {@code (GvmArena, long handle)} pair.
 *     2. Injects automatic O(1) pooled arena acquire/reset + release on every normal & exceptional exit.
 *     3. Rewrites {@code t.op(...)} -> {@code RBTree.op($arena, $handle, ...)}.
 *     Result: 0 B JVM heap allocation, 0 GC pauses, deterministic O(1) teardown, zero boilerplate.
 * - If {@code t} DOES escape (e.g. returned to caller, stored in a field or List, passed to another thread):
 *     Leaves the allocation untouched so it uses {@code GvmArena.openAuto()} ({@code Arena.ofAuto()}),
 *     keeping 100% of elements off-heap while the JVM GC automatically frees the arena when unreachable.
 */
public final class GvmScopeOptimizer {
    private static final String MANAGED_INTERNAL = "gvm/runtime/GvmManaged";
    private static final ClassDesc CD_ARENA = ClassDesc.of("gvm.runtime.GvmArena");
    private static final MethodTypeDesc MTD_ACQUIRE_POOLED = MethodTypeDesc.of(CD_ARENA);
    private static final MethodTypeDesc MTD_RELEASE_POOLED = MethodTypeDesc.of(ConstantDescs.CD_void, CD_ARENA);
    private static final MethodTypeDesc MTD_RESET = MethodTypeDesc.of(ConstantDescs.CD_void);
    private static final MethodTypeDesc MTD_USED_BYTES = MethodTypeDesc.of(ConstantDescs.CD_long);

    private static final int TAG_OTHER = -1;

    private record ManagedClassInfo(
            String internalName,
            Map<String, MethodTypeDesc> factories,      // "name+desc" -> static arena factory MTD
            Map<String, MethodTypeDesc> instanceOps     // "name+desc" -> static arena op MTD (or null for offHeapBytes)
    ) {}

    public record Stats(int classesScanned, int classesOptimized, int localsScalarReplaced, int localsKeptAuto) {}

    private static final class Candidate {
        final int slot;
        final String owner;
        final ManagedClassInfo info;
        final int createIdx;
        final int storeIdx;
        final InvokeInstruction createInv;
        final MethodTypeDesc staticCreateMtd;
        boolean escaped = false;
        int arenaSlot = -1;
        int handleSlot = -1;

        Candidate(int slot, String owner, ManagedClassInfo info, int createIdx, int storeIdx,
                  InvokeInstruction createInv, MethodTypeDesc staticCreateMtd) {
            this.slot = slot;
            this.owner = owner;
            this.info = info;
            this.createIdx = createIdx;
            this.storeIdx = storeIdx;
            this.createInv = createInv;
            this.staticCreateMtd = staticCreateMtd;
        }
    }

    public static Stats optimizeDirectory(Path classesDir, boolean verbose) throws IOException {
        return optimizeDirectories(List.of(classesDir), verbose);
    }

    public static Stats optimizeDirectories(List<Path> dirs, boolean verbose) throws IOException {
        List<Path> classFiles = new ArrayList<>();
        for (Path d : dirs) {
            if (!Files.exists(d)) continue;
            try (Stream<Path> walk = Files.walk(d)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".class"))
                        .sorted()
                        .forEach(classFiles::add);
            }
        }

        ClassHierarchyResolver resolver = ClassHierarchyResolver.ofResourceParsing(
                internalName -> {
                    for (Path d : dirs) {
                        Path p = d.resolve(internalName + ".class");
                        if (Files.isRegularFile(p)) {
                            try {
                                return Files.newInputStream(p);
                            } catch (IOException ignored) {}
                        }
                    }
                    return null;
                }
        ).orElse(ClassHierarchyResolver.defaultResolver());

        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));

        // Pass 1: Discover all GvmManaged .jless classes and their static arena bridges
        Map<String, ManagedClassInfo> managedClasses = new HashMap<>();
        for (Path p : classFiles) {
            byte[] bytes = Files.readAllBytes(p);
            ClassModel cm = cf.parse(bytes);
            boolean isManaged = false;
            for (var iface : cm.interfaces()) {
                if (iface.asInternalName().equals(MANAGED_INTERNAL)) {
                    isManaged = true;
                    break;
                }
            }
            if (isManaged) {
                managedClasses.put(cm.thisClass().asInternalName(), extractManagedInfo(cm));
            }
        }

        if (managedClasses.isEmpty()) {
            return new Stats(classFiles.size(), 0, 0, 0);
        }

        // Pass 2: Analyze & transform all non-managed Java caller classes
        int classesOptimized = 0;
        int totalReplaced = 0;
        int totalKeptAuto = 0;

        for (Path p : classFiles) {
            byte[] bytes = Files.readAllBytes(p);
            ClassModel cm = cf.parse(bytes);
            String thisName = cm.thisClass().asInternalName();
            if (managedClasses.containsKey(thisName) || thisName.startsWith("gvm/runtime/")) {
                continue;
            }

            Map<String, AnalysisResult> methodAnalyses = new HashMap<>();
            boolean anyOptimizedInClass = false;

            for (MethodModel mm : cm.methods()) {
                if (mm.code().isEmpty()) continue;
                AnalysisResult res = analyzeMethod(cm, mm, managedClasses);
                if (!res.safeCandidates.isEmpty() || !res.escapedCandidates.isEmpty()) {
                    if (verbose) {
                        for (Candidate c : res.safeCandidates) {
                            System.out.println("[GvmScopeOptimizer] " + thisName.replace('/', '.') + "."
                                    + mm.methodName().stringValue() + ": local " + simpleName(c.owner)
                                    + " -> scalar-replaced + pooled zero-GC arena (0 B heap)");
                        }
                        for (Candidate c : res.escapedCandidates) {
                            System.out.println("[GvmScopeOptimizer] " + thisName.replace('/', '.') + "."
                                    + mm.methodName().stringValue() + ": escaping " + simpleName(c.owner)
                                    + " -> kept Arena.ofAuto() off-heap");
                        }
                    }
                    totalReplaced += res.safeCandidates.size();
                    totalKeptAuto += res.escapedCandidates.size();
                }
                if (!res.safeCandidates.isEmpty()) {
                    String mkey = mm.methodName().stringValue() + mm.methodType().stringValue();
                    methodAnalyses.put(mkey, res);
                    anyOptimizedInClass = true;
                }
            }

            if (anyOptimizedInClass) {
                byte[] transformed = cf.transformClass(cm, (classBuilder, classElement) -> {
                    if (classElement instanceof MethodModel mm) {
                        String mkey = mm.methodName().stringValue() + mm.methodType().stringValue();
                        AnalysisResult res = methodAnalyses.get(mkey);
                        if (res != null && mm.code().isPresent()) {
                            classBuilder.transformMethod(mm, (mb, me) -> {
                                if (me instanceof CodeModel codeModel) {
                                    mb.transformCode(codeModel, createScopeTransform(res));
                                } else {
                                    mb.with(me);
                                }
                            });
                            return;
                        }
                    }
                    classBuilder.with(classElement);
                });
                Files.write(p, transformed);
                classesOptimized++;
            }
        }

        return new Stats(classFiles.size(), classesOptimized, totalReplaced, totalKeptAuto);
    }

    private static String simpleName(String internalName) {
        int slash = internalName.lastIndexOf('/');
        return slash >= 0 ? internalName.substring(slash + 1) : internalName;
    }

    private static ManagedClassInfo extractManagedInfo(ClassModel cm) {
        String internalName = cm.thisClass().asInternalName();
        ClassDesc selfCd = ClassDesc.ofInternalName(internalName);

        Set<String> staticMethods = new HashSet<>();
        for (MethodModel mm : cm.methods()) {
            if ((mm.flags().flagsMask() & ClassFile.ACC_STATIC) != 0) {
                staticMethods.add(mm.methodName().stringValue() + mm.methodType().stringValue());
            }
        }

        Map<String, MethodTypeDesc> factories = new HashMap<>();
        Map<String, MethodTypeDesc> instanceOps = new HashMap<>();

        for (MethodModel mm : cm.methods()) {
            String name = mm.methodName().stringValue();
            if (name.startsWith("_gvm$") || name.equals("<init>") || name.equals("<clinit>")) continue;
            MethodTypeDesc mtd = mm.methodTypeSymbol();
            boolean isStatic = (mm.flags().flagsMask() & ClassFile.ACC_STATIC) != 0;

            if (isStatic && mtd.returnType().equals(selfCd)) {
                // Static factory: create(p0, ...) -> Self; check matching create(GvmArena, p0, ...) -> J
                List<ClassDesc> arenaParams = new ArrayList<>();
                arenaParams.add(CD_ARENA);
                arenaParams.addAll(mtd.parameterList());
                MethodTypeDesc staticArenaMtd = MethodTypeDesc.of(ConstantDescs.CD_long, arenaParams);
                if (staticMethods.contains(name + staticArenaMtd.descriptorString())) {
                    factories.put(name + mtd.descriptorString(), staticArenaMtd);
                }
            } else if (!isStatic) {
                if (name.equals("offHeapBytes") && mtd.descriptorString().equals("()J")) {
                    instanceOps.put(name + mtd.descriptorString(), null); // special marker
                    continue;
                }
                // Instance op: op(p1, ...) -> R; check matching static op(GvmArena, long, p1, ...) -> R
                List<ClassDesc> arenaParams = new ArrayList<>();
                arenaParams.add(CD_ARENA);
                arenaParams.add(ConstantDescs.CD_long);
                arenaParams.addAll(mtd.parameterList());
                MethodTypeDesc staticArenaMtd = MethodTypeDesc.of(mtd.returnType(), arenaParams);
                if (staticMethods.contains(name + staticArenaMtd.descriptorString())) {
                    instanceOps.put(name + mtd.descriptorString(), staticArenaMtd);
                }
            }
        }

        return new ManagedClassInfo(internalName, factories, instanceOps);
    }

    private record AnalysisResult(
            List<Candidate> safeCandidates,
            List<Candidate> escapedCandidates,
            Map<Integer, Candidate> safeBySlot,
            Map<Integer, Candidate> createIdxToCand,
            Map<Integer, Candidate> storeIdxToCand,
            Map<Integer, Candidate> invokeIdxToCand
    ) {}

    private static int paramSlotCount(MethodModel mm) {
        int slots = (mm.flags().flagsMask() & ClassFile.ACC_STATIC) != 0 ? 0 : 1;
        for (ClassDesc p : mm.methodTypeSymbol().parameterList()) {
            slots += isCat2(p) ? 2 : 1;
        }
        return slots;
    }

    private static boolean isCat2(ClassDesc cd) {
        return cd.equals(ConstantDescs.CD_long) || cd.equals(ConstantDescs.CD_double);
    }

    private static boolean isCat2(TypeKind tk) {
        return tk == TypeKind.LONG || tk == TypeKind.DOUBLE;
    }

    private static AnalysisResult analyzeMethod(
            ClassModel cm,
            MethodModel mm,
            Map<String, ManagedClassInfo> managedClasses
    ) {
        CodeModel code = mm.code().orElseThrow();
        List<CodeElement> elems = code.elementList();
        int n = elems.size();
        int paramSlots = paramSlotCount(mm);

        Map<Label, Integer> labelToIdx = new HashMap<>();
        List<ExceptionCatch> catches = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            CodeElement el = elems.get(i);
            if (el instanceof LabelTarget lt) {
                labelToIdx.put(lt.label(), i);
            } else if (el instanceof ExceptionCatch ec) {
                catches.add(ec);
            }
        }

        // Step 1: Identify candidate `C x = C.create(...)` sites
        List<Candidate> allCandidates = new ArrayList<>();
        Map<Integer, Candidate> bySlot = new HashMap<>();
        Set<Integer> disqualifiedSlots = new HashSet<>();

        for (int i = 0; i < n; i++) {
            if (elems.get(i) instanceof InvokeInstruction inv && inv.opcode() == Opcode.INVOKESTATIC) {
                String owner = inv.owner().asInternalName();
                ManagedClassInfo info = managedClasses.get(owner);
                if (info == null) continue;
                String sig = inv.name().stringValue() + inv.type().stringValue();
                MethodTypeDesc staticCreateMtd = info.factories().get(sig);
                if (staticCreateMtd == null) continue;

                // Look for immediate ASTORE after skipping benign debug pseudo-elements
                int j = i + 1;
                while (j < n && (elems.get(j) instanceof LineNumber
                        || elems.get(j) instanceof LocalVariable
                        || elems.get(j) instanceof LocalVariableType)) {
                    j++;
                }
                if (j < n && elems.get(j) instanceof StoreInstruction st && st.typeKind() == TypeKind.REFERENCE) {
                    int slot = st.slot();
                    if (slot < paramSlots || bySlot.containsKey(slot)) {
                        disqualifiedSlots.add(slot);
                        if (bySlot.containsKey(slot)) bySlot.get(slot).escaped = true;
                        Candidate c = new Candidate(slot, owner, info, i, j, inv, staticCreateMtd);
                        c.escaped = true;
                        allCandidates.add(c);
                    } else {
                        Candidate c = new Candidate(slot, owner, info, i, j, inv, staticCreateMtd);
                        bySlot.put(slot, c);
                        allCandidates.add(c);
                    }
                } else {
                    // Unstored factory result (e.g. `return RBTree.create();`) -> escaped
                    Candidate c = new Candidate(-1, owner, info, i, -1, inv, staticCreateMtd);
                    c.escaped = true;
                    allCandidates.add(c);
                }
            }
        }

        if (allCandidates.isEmpty()) {
            return new AnalysisResult(List.of(), List.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }

        // Disqualify any candidate slot written by any other StoreInstruction anywhere in the method
        for (int i = 0; i < n; i++) {
            if (elems.get(i) instanceof StoreInstruction st) {
                Candidate c = bySlot.get(st.slot());
                if (c != null && i != c.storeIdx) {
                    c.escaped = true;
                    disqualifiedSlots.add(st.slot());
                }
            }
        }
        for (int s : disqualifiedSlots) {
            Candidate c = bySlot.get(s);
            if (c != null) c.escaped = true;
        }

        Map<Integer, Candidate> createIdxMap = new HashMap<>();
        Map<Integer, Candidate> storeIdxMap = new HashMap<>();
        for (Candidate c : bySlot.values()) {
            if (!c.escaped) {
                createIdxMap.put(c.createIdx, c);
                storeIdxMap.put(c.storeIdx, c);
            }
        }

        // Step 2: Fixed-point abstract operand-stack simulation to verify zero escape
        int[][] inStack = new int[n][];
        ArrayDeque<Integer> worklist = new ArrayDeque<>();
        inStack[0] = new int[0];
        worklist.add(0);

        for (ExceptionCatch ec : catches) {
            Integer hIdx = labelToIdx.get(ec.handler());
            if (hIdx != null) {
                int[] excStack = new int[]{TAG_OTHER};
                if (inStack[hIdx] == null) {
                    inStack[hIdx] = excStack;
                    worklist.add(hIdx);
                }
            }
        }

        Map<Integer, Candidate> invokeIdxToCand = new HashMap<>();
        boolean simulationAborted = false;

        while (!worklist.isEmpty()) {
            int idx = worklist.poll();
            int[] st = inStack[idx];
            if (st == null) continue;
            CodeElement el = elems.get(idx);

            if (!(el instanceof Instruction ins)) {
                if (idx + 1 < n) {
                    propagate(inStack, idx + 1, st, bySlot, worklist);
                }
                continue;
            }

            List<Integer> stk = new ArrayList<>(st.length + 4);
            for (int v : st) stk.add(v);

            boolean fallsThrough = true;
            List<Integer> branchTargets = new ArrayList<>();

            try {
                if (ins instanceof LoadInstruction ld) {
                    if (ld.typeKind() == TypeKind.REFERENCE && bySlot.containsKey(ld.slot()) && !bySlot.get(ld.slot()).escaped) {
                        stk.add(ld.slot());
                    } else {
                        pushOther(stk, isCat2(ld.typeKind()) ? 2 : 1);
                    }
                } else if (ins instanceof StoreInstruction store) {
                    int count = isCat2(store.typeKind()) ? 2 : 1;
                    Candidate expected = storeIdxMap.get(idx);
                    if (expected != null && count == 1) {
                        int popped = popOne(stk);
                        if (popped != expected.slot && popped >= 0) {
                            markEscaped(bySlot, popped);
                        }
                    } else {
                        popAndEscape(stk, count, bySlot);
                    }
                } else if (ins instanceof InvokeInstruction inv) {
                    MethodTypeDesc mtd = inv.typeSymbol();
                    int argSlots = 0;
                    for (ClassDesc p : mtd.parameterList()) argSlots += isCat2(p) ? 2 : 1;
                    popAndEscape(stk, argSlots, bySlot);

                    Candidate createCand = createIdxMap.get(idx);
                    if (createCand != null) {
                        stk.add(createCand.slot);
                    } else {
                        if (inv.opcode() != Opcode.INVOKESTATIC) {
                            int recv = popOne(stk);
                            if (recv >= 0) {
                                Candidate rc = bySlot.get(recv);
                                String sig = inv.name().stringValue() + inv.type().stringValue();
                                if (rc != null && !rc.escaped
                                        && inv.opcode() == Opcode.INVOKEVIRTUAL
                                        && inv.owner().asInternalName().equals(rc.owner)
                                        && rc.info.instanceOps().containsKey(sig)) {
                                    invokeIdxToCand.put(idx, rc);
                                } else {
                                    markEscaped(bySlot, recv);
                                }
                            }
                        }
                        if (!mtd.returnType().equals(ConstantDescs.CD_void)) {
                            pushOther(stk, isCat2(mtd.returnType()) ? 2 : 1);
                        }
                    }
                } else if (ins instanceof InvokeDynamicInstruction indy) {
                    MethodTypeDesc mtd = indy.typeSymbol();
                    int argSlots = 0;
                    for (ClassDesc p : mtd.parameterList()) argSlots += isCat2(p) ? 2 : 1;
                    popAndEscape(stk, argSlots, bySlot);
                    if (!mtd.returnType().equals(ConstantDescs.CD_void)) {
                        pushOther(stk, isCat2(mtd.returnType()) ? 2 : 1);
                    }
                } else if (ins instanceof FieldInstruction fi) {
                    int fSlots = isCat2(fi.typeSymbol()) ? 2 : 1;
                    switch (fi.opcode()) {
                        case GETSTATIC -> pushOther(stk, fSlots);
                        case PUTSTATIC -> popAndEscape(stk, fSlots, bySlot);
                        case GETFIELD -> {
                            popAndEscape(stk, 1, bySlot);
                            pushOther(stk, fSlots);
                        }
                        case PUTFIELD -> popAndEscape(stk, fSlots + 1, bySlot);
                        default -> simulationAborted = true;
                    }
                } else if (ins instanceof ConstantInstruction ci) {
                    pushOther(stk, isCat2(ci.typeKind()) ? 2 : 1);
                } else if (ins instanceof OperatorInstruction op) {
                    int[] delta = operatorPopPush(op.opcode());
                    popAndEscape(stk, delta[0], bySlot);
                    pushOther(stk, delta[1]);
                } else if (ins instanceof ConvertInstruction cv) {
                    popAndEscape(stk, isCat2(cv.fromType()) ? 2 : 1, bySlot);
                    pushOther(stk, isCat2(cv.toType()) ? 2 : 1);
                } else if (ins instanceof StackInstruction si) {
                    // Conservatively mark any candidate touched by stack manipulation as escaped
                    switch (si.opcode()) {
                        case POP -> popAndEscape(stk, 1, bySlot);
                        case POP2 -> popAndEscape(stk, 2, bySlot);
                        case DUP -> {
                            int v1 = popOne(stk);
                            markEscaped(bySlot, v1);
                            pushOther(stk, 2);
                        }
                        case DUP_X1 -> {
                            popAndEscape(stk, 2, bySlot);
                            pushOther(stk, 3);
                        }
                        case DUP_X2 -> {
                            popAndEscape(stk, 3, bySlot);
                            pushOther(stk, 4);
                        }
                        case DUP2 -> {
                            popAndEscape(stk, 2, bySlot);
                            pushOther(stk, 4);
                        }
                        case DUP2_X1 -> {
                            popAndEscape(stk, 3, bySlot);
                            pushOther(stk, 5);
                        }
                        case DUP2_X2 -> {
                            popAndEscape(stk, 4, bySlot);
                            pushOther(stk, 6);
                        }
                        case SWAP -> {
                            popAndEscape(stk, 2, bySlot);
                            pushOther(stk, 2);
                        }
                        default -> simulationAborted = true;
                    }
                } else if (ins instanceof BranchInstruction br) {
                    int pops = branchPops(br.opcode());
                    popAndEscape(stk, pops, bySlot);
                    Integer tIdx = labelToIdx.get(br.target());
                    if (tIdx != null) branchTargets.add(tIdx);
                    if (br.opcode() == Opcode.GOTO || br.opcode() == Opcode.GOTO_W) {
                        fallsThrough = false;
                    }
                } else if (ins instanceof TableSwitchInstruction ts) {
                    popAndEscape(stk, 1, bySlot);
                    fallsThrough = false;
                    addLabelTarget(labelToIdx, ts.defaultTarget(), branchTargets);
                    for (SwitchCase sc : ts.cases()) addLabelTarget(labelToIdx, sc.target(), branchTargets);
                } else if (ins instanceof LookupSwitchInstruction ls) {
                    popAndEscape(stk, 1, bySlot);
                    fallsThrough = false;
                    addLabelTarget(labelToIdx, ls.defaultTarget(), branchTargets);
                    for (SwitchCase sc : ls.cases()) addLabelTarget(labelToIdx, sc.target(), branchTargets);
                } else if (ins instanceof ReturnInstruction ret) {
                    for (int v : stk) markEscaped(bySlot, v);
                    fallsThrough = false;
                } else if (ins instanceof ThrowInstruction) {
                    for (int v : stk) markEscaped(bySlot, v);
                    fallsThrough = false;
                } else if (ins instanceof ArrayLoadInstruction al) {
                    popAndEscape(stk, 2, bySlot);
                    pushOther(stk, isCat2(al.typeKind()) ? 2 : 1);
                } else if (ins instanceof ArrayStoreInstruction as) {
                    popAndEscape(stk, 2 + (isCat2(as.typeKind()) ? 2 : 1), bySlot);
                } else if (ins instanceof NewObjectInstruction) {
                    pushOther(stk, 1);
                } else if (ins instanceof NewPrimitiveArrayInstruction || ins instanceof NewReferenceArrayInstruction) {
                    popAndEscape(stk, 1, bySlot);
                    pushOther(stk, 1);
                } else if (ins instanceof NewMultiArrayInstruction nma) {
                    popAndEscape(stk, nma.dimensions(), bySlot);
                    pushOther(stk, 1);
                } else if (ins instanceof TypeCheckInstruction) {
                    popAndEscape(stk, 1, bySlot);
                    pushOther(stk, 1);
                } else if (ins instanceof IncrementInstruction || ins instanceof NopInstruction) {
                    // no stack effect
                } else if (ins instanceof MonitorInstruction) {
                    popAndEscape(stk, 1, bySlot);
                } else {
                    simulationAborted = true;
                }
            } catch (RuntimeException ex) {
                simulationAborted = true;
            }

            if (simulationAborted) {
                for (Candidate c : allCandidates) c.escaped = true;
                break;
            }

            int[] out = new int[stk.size()];
            for (int k = 0; k < stk.size(); k++) out[k] = stk.get(k);

            if (fallsThrough && idx + 1 < n) {
                propagate(inStack, idx + 1, out, bySlot, worklist);
            }
            for (int tgt : branchTargets) {
                propagate(inStack, tgt, out, bySlot, worklist);
            }
        }

        List<Candidate> safe = new ArrayList<>();
        List<Candidate> escaped = new ArrayList<>();
        Map<Integer, Candidate> safeBySlot = new HashMap<>();
        Map<Integer, Candidate> safeCreate = new HashMap<>();
        Map<Integer, Candidate> safeStore = new HashMap<>();
        Map<Integer, Candidate> safeInvoke = new HashMap<>();

        for (Candidate c : allCandidates) {
            if (!c.escaped) {
                safe.add(c);
                safeBySlot.put(c.slot, c);
                safeCreate.put(c.createIdx, c);
                safeStore.put(c.storeIdx, c);
            } else {
                escaped.add(c);
            }
        }
        for (var e : invokeIdxToCand.entrySet()) {
            if (!e.getValue().escaped) {
                safeInvoke.put(e.getKey(), e.getValue());
            }
        }

        return new AnalysisResult(safe, escaped, safeBySlot, safeCreate, safeStore, safeInvoke);
    }

    private static void addLabelTarget(Map<Label, Integer> map, Label l, List<Integer> out) {
        Integer idx = map.get(l);
        if (idx != null) out.add(idx);
    }

    private static void propagate(
            int[][] inStack,
            int targetIdx,
            int[] incoming,
            Map<Integer, Candidate> bySlot,
            ArrayDeque<Integer> worklist
    ) {
        int[] existing = inStack[targetIdx];
        if (existing == null) {
            inStack[targetIdx] = incoming.clone();
            worklist.add(targetIdx);
            return;
        }
        if (existing.length != incoming.length) {
            // Stack height mismatch should not occur in valid bytecode; conservatively escape any candidate
            for (int v : existing) markEscaped(bySlot, v);
            for (int v : incoming) markEscaped(bySlot, v);
            return;
        }
        boolean changed = false;
        for (int i = 0; i < existing.length; i++) {
            if (existing[i] != incoming[i]) {
                markEscaped(bySlot, existing[i]);
                markEscaped(bySlot, incoming[i]);
                if (existing[i] != TAG_OTHER) {
                    existing[i] = TAG_OTHER;
                    changed = true;
                }
            }
        }
        if (changed) {
            worklist.add(targetIdx);
        }
    }

    private static void markEscaped(Map<Integer, Candidate> bySlot, int tag) {
        if (tag >= 0) {
            Candidate c = bySlot.get(tag);
            if (c != null) c.escaped = true;
        }
    }

    private static int popOne(List<Integer> stk) {
        return stk.remove(stk.size() - 1);
    }

    private static void popAndEscape(List<Integer> stk, int count, Map<Integer, Candidate> bySlot) {
        for (int i = 0; i < count; i++) {
            markEscaped(bySlot, popOne(stk));
        }
    }

    private static void pushOther(List<Integer> stk, int count) {
        for (int i = 0; i < count; i++) stk.add(TAG_OTHER);
    }

    private static int branchPops(Opcode op) {
        return switch (op) {
            case GOTO, GOTO_W -> 0;
            case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL -> 1;
            case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE,
                 IF_ACMPEQ, IF_ACMPNE -> 2;
            default -> throw new IllegalStateException("Unexpected branch opcode: " + op);
        };
    }

    private static int[] operatorPopPush(Opcode op) {
        return switch (op) {
            case INEG, FNEG -> new int[]{1, 1};
            case LNEG, DNEG -> new int[]{2, 2};
            case ARRAYLENGTH -> new int[]{1, 1};
            case IADD, ISUB, IMUL, IDIV, IREM, ISHL, ISHR, IUSHR, IAND, IOR, IXOR,
                 FADD, FSUB, FMUL, FDIV, FREM, FCMPL, FCMPG -> new int[]{2, 1};
            case LSHL, LSHR, LUSHR -> new int[]{3, 2};
            case LADD, LSUB, LMUL, LDIV, LREM, LAND, LOR, LXOR,
                 DADD, DSUB, DMUL, DDIV, DREM -> new int[]{4, 2};
            case LCMP, DCMPL, DCMPG -> new int[]{4, 1};
            default -> throw new IllegalStateException("Unexpected operator opcode: " + op);
        };
    }

    private static CodeTransform createScopeTransform(AnalysisResult res) {
        return new CodeTransform() {
            int idx = 0;
            int excSlot;
            Label tryStart;
            Label tryEnd;
            Label catchHandler;

            @Override
            public void atStart(CodeBuilder cb) {
                for (Candidate c : res.safeCandidates) {
                    c.arenaSlot = cb.allocateLocal(TypeKind.REFERENCE);
                    c.handleSlot = cb.allocateLocal(TypeKind.LONG);
                    cb.aconst_null();
                    cb.astore(c.arenaSlot);
                    cb.lconst_0();
                    cb.lstore(c.handleSlot);
                }
                excSlot = cb.allocateLocal(TypeKind.REFERENCE);
                tryStart = cb.newLabel();
                tryEnd = cb.newLabel();
                catchHandler = cb.newLabel();
                cb.labelBinding(tryStart);
            }

            @Override
            public void accept(CodeBuilder cb, CodeElement el) {
                int i = idx++;

                // Drop debug LocalVariable entries for scalar-replaced local slots
                if (el instanceof LocalVariable lv && res.safeBySlot.containsKey(lv.slot())) {
                    return;
                }
                if (el instanceof LocalVariableType lvt && res.safeBySlot.containsKey(lvt.slot())) {
                    return;
                }

                // Rewrite `C.create(args)` -> acquire/reset pooled arena + `C.create($arena, args)` -> `LSTORE $handle`
                Candidate createCand = res.createIdxToCand.get(i);
                if (createCand != null) {
                    MethodTypeDesc factoryMtd = createCand.createInv.typeSymbol();
                    List<ClassDesc> params = factoryMtd.parameterList();
                    int[] tmpSlots = new int[params.size()];
                    for (int p = 0; p < params.size(); p++) {
                        tmpSlots[p] = cb.allocateLocal(TypeKind.from(params.get(p)));
                    }
                    // Spill arguments (reverse order from operand stack)
                    for (int p = params.size() - 1; p >= 0; p--) {
                        cb.storeLocal(TypeKind.from(params.get(p)), tmpSlots[p]);
                    }

                    // Acquire pooled arena once (or reset O(1) if re-entered in a loop)
                    Label reuseLabel = cb.newLabel();
                    Label readyLabel = cb.newLabel();
                    cb.aload(createCand.arenaSlot);
                    cb.ifnonnull(reuseLabel);
                    cb.invokestatic(CD_ARENA, "acquirePooled", MTD_ACQUIRE_POOLED);
                    cb.astore(createCand.arenaSlot);
                    cb.goto_(readyLabel);
                    cb.labelBinding(reuseLabel);
                    cb.aload(createCand.arenaSlot);
                    cb.invokevirtual(CD_ARENA, "reset", MTD_RESET);
                    cb.labelBinding(readyLabel);

                    // Push ($arena, origArgs...) and invoke static arena creator
                    cb.aload(createCand.arenaSlot);
                    for (int p = 0; p < params.size(); p++) {
                        cb.loadLocal(TypeKind.from(params.get(p)), tmpSlots[p]);
                    }
                    cb.invokestatic(
                            ClassDesc.ofInternalName(createCand.owner),
                            createCand.createInv.name().stringValue(),
                            createCand.staticCreateMtd
                    );
                    cb.lstore(createCand.handleSlot);
                    return;
                }

                // Skip original `ASTORE c.slot` (handle already stored in c.handleSlot)
                if (res.storeIdxToCand.containsKey(i)) {
                    return;
                }

                // Rewrite `ALOAD c.slot` -> `ALOAD $arena; LLOAD $handle`
                if (el instanceof LoadInstruction ld && ld.typeKind() == TypeKind.REFERENCE) {
                    Candidate loadCand = res.safeBySlot.get(ld.slot());
                    if (loadCand != null) {
                        cb.aload(loadCand.arenaSlot);
                        cb.lload(loadCand.handleSlot);
                        return;
                    }
                }

                // Rewrite `INVOKEVIRTUAL C.op(...)` -> `INVOKESTATIC C.op(GvmArena, long, ...)`
                Candidate invCand = res.invokeIdxToCand.get(i);
                if (invCand != null && el instanceof InvokeInstruction inv) {
                    String sig = inv.name().stringValue() + inv.type().stringValue();
                    MethodTypeDesc staticOpMtd = invCand.info.instanceOps().get(sig);
                    if (staticOpMtd == null) {
                        // offHeapBytes()J -> pop handle, call arena.usedBytes()
                        cb.pop2();
                        cb.invokevirtual(CD_ARENA, "usedBytes", MTD_USED_BYTES);
                    } else {
                        cb.invokestatic(
                                ClassDesc.ofInternalName(invCand.owner),
                                inv.name().stringValue(),
                                staticOpMtd
                        );
                    }
                    return;
                }

                // Release all pooled arenas cleanly right before every return instruction
                if (el instanceof ReturnInstruction) {
                    emitReleaseAll(cb, res.safeCandidates);
                    cb.with(el);
                    return;
                }

                cb.with(el);
            }

            @Override
            public void atEnd(CodeBuilder cb) {
                cb.labelBinding(tryEnd);
                cb.labelBinding(catchHandler);
                cb.astore(excSlot);
                emitReleaseAll(cb, res.safeCandidates);
                cb.aload(excSlot);
                cb.athrow();
                cb.exceptionCatchAll(tryStart, tryEnd, catchHandler);
            }
        };
    }

    private static void emitReleaseAll(CodeBuilder cb, List<Candidate> safeCandidates) {
        for (Candidate c : safeCandidates) {
            Label skip = cb.newLabel();
            cb.aload(c.arenaSlot);
            cb.ifnull(skip);
            cb.aload(c.arenaSlot);
            cb.invokestatic(CD_ARENA, "releasePooled", MTD_RELEASE_POOLED);
            cb.aconst_null();
            cb.astore(c.arenaSlot);
            cb.labelBinding(skip);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: GvmScopeOptimizer <classes_dir>... [--quiet]");
            System.exit(1);
        }
        List<Path> dirs = new ArrayList<>();
        boolean verbose = true;
        for (String a : args) {
            if (a.equals("--quiet") || a.equals("-q")) {
                verbose = false;
            } else {
                dirs.add(Path.of(a));
            }
        }
        if (dirs.isEmpty()) {
            System.err.println("Missing <classes_dir>");
            System.exit(1);
        }
        Stats s = optimizeDirectories(dirs, verbose);
        System.out.println("GvmScopeOptimizer: scanned " + s.classesScanned() + " classes, optimized "
                + s.classesOptimized() + " classes (" + s.localsScalarReplaced() + " local zero-GC pooled, "
                + s.localsKeptAuto() + " escaping Arena.ofAuto())");
    }
}
