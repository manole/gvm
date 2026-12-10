package gvm.compiler;

import java.io.IOException;
import java.lang.classfile.*;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.instruction.*;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Automatic Escape Analysis, Inter-Procedural Helper Rewriter & Zero-GC Scope Injector for
 * regular Java (.class) callers of `.jless` {@code GvmManaged} data structures, built directly
 * on JDK 25's {@code java.lang.classfile} API.
 *
 * Capabilities:
 * 1. Intra-procedural scalar replacement + pooled arena injection:
 *    Non-escaping local collections (`RBTree t = RBTree.create();`) are scalar-replaced into
 *    `(GvmArena, long handle)` with O(1) pooled acquire/reset + `finally` release (0 B JVM heap).
 * 2. Inter-procedural borrow-safe helper rewriting:
 *    Static helper methods taking `GvmManaged` parameters (e.g. `populate(RBTree, long)`) that do
 *    not let the parameter escape receive a synthesized `populate$gvm(GvmArena, long, long)` overload,
 *    keeping callers at 0 B heap even across arbitrary helper call chains.
 * 3. `@ZeroGc` strict enforcement:
 *    Any method or class annotated with {@code @gvm.runtime.ZeroGc} fails optimization with a
 *    {@link ZeroGcViolationException} if any `GvmManaged` allocation escapes instead of being pooled.
 * 4. Transparent `Arena.ofAuto()` fallback for non-`@ZeroGc` escaping collections, plus zero-escape
 *    rewriting for `offHeapBytes()` and `toString()`.
 */
public final class GvmScopeOptimizer {
    private static final String MANAGED_INTERNAL = "gvm/runtime/GvmManaged";
    private static final String ZERO_GC_ANN_DESC = "Lgvm/runtime/ZeroGc;";
    private static final ClassDesc CD_ARENA = ClassDesc.of("gvm.runtime.GvmArena");
    private static final ClassDesc CD_RUNTIME = ClassDesc.of("gvm.runtime.GvmRuntime");
    private static final MethodTypeDesc MTD_ACQUIRE_POOLED = MethodTypeDesc.of(CD_ARENA);
    private static final MethodTypeDesc MTD_RELEASE_POOLED = MethodTypeDesc.of(ConstantDescs.CD_void, CD_ARENA);
    private static final MethodTypeDesc MTD_RESET = MethodTypeDesc.of(ConstantDescs.CD_void);
    private static final MethodTypeDesc MTD_USED_BYTES = MethodTypeDesc.of(ConstantDescs.CD_long);
    private static final MethodTypeDesc MTD_FORMAT_MANAGED =
            MethodTypeDesc.of(ConstantDescs.CD_String, CD_ARENA, ConstantDescs.CD_String);

    private static final int TAG_OTHER = -1;

    public static final class ZeroGcViolationException extends RuntimeException {
        public ZeroGcViolationException(String message) {
            super(message);
        }
    }

    private enum OpKind { STATIC_BRIDGE, OFF_HEAP_BYTES, TO_STRING }

    private record InstanceOp(OpKind kind, String targetName, MethodTypeDesc staticMtd) {}

    private record FactoryInfo(String targetName, MethodTypeDesc staticMtd) {}

    private record ManagedClassInfo(
            String internalName,
            Map<String, FactoryInfo> factories,
            Map<String, InstanceOp> instanceOps
    ) {}

    private record HelperInfo(
            String ownerInternal,
            String origName,
            String origDesc,
            MethodTypeDesc origMtd,
            String synthName,
            MethodTypeDesc synthMtd,
            Set<Integer> borrowedParamIndices,
            Map<Integer, String> paramIndexToManagedOwner
    ) {
        String key() { return ownerInternal + "." + origName + origDesc; }
    }

    public record Stats(
            int classesScanned,
            int classesOptimized,
            int localsScalarReplaced,
            int localsKeptAuto,
            int helpersSynthesized
    ) {}

    private static final class Candidate {
        final int id;
        final int slot;
        final String owner;
        final ManagedClassInfo info;
        final boolean isBorrowedParam;
        final int paramIndex; // >= 0 if borrowed param
        final int createIdx;  // >= 0 if local creation
        final int storeIdx;   // >= 0 if local creation
        final InvokeInstruction createInv;
        final String staticCreateName;
        final MethodTypeDesc staticCreateMtd;
        boolean escaped = false;
        String escapeReason = null;
        int arenaSlot = -1;
        int handleSlot = -1;

        // Local creation candidate
        Candidate(int id, int slot, String owner, ManagedClassInfo info, int createIdx, int storeIdx,
                  InvokeInstruction createInv, String staticCreateName, MethodTypeDesc staticCreateMtd) {
            this.id = id;
            this.slot = slot;
            this.owner = owner;
            this.info = info;
            this.isBorrowedParam = false;
            this.paramIndex = -1;
            this.createIdx = createIdx;
            this.storeIdx = storeIdx;
            this.createInv = createInv;
            this.staticCreateName = staticCreateName;
            this.staticCreateMtd = staticCreateMtd;
        }

        // Borrowed parameter candidate (for static helper analysis)
        Candidate(int id, int slot, int paramIndex, String owner, ManagedClassInfo info) {
            this.id = id;
            this.slot = slot;
            this.owner = owner;
            this.info = info;
            this.isBorrowedParam = true;
            this.paramIndex = paramIndex;
            this.createIdx = -1;
            this.storeIdx = -1;
            this.createInv = null;
            this.staticCreateName = null;
            this.staticCreateMtd = null;
        }

        void escape(String reason) {
            if (!escaped) {
                escaped = true;
                escapeReason = reason;
            }
        }
    }

    private record HelperCallSite(int instrIdx, HelperInfo helper) {}

    private record AnalysisResult(
            List<Candidate> safeLocals,
            List<Candidate> escapedLocals,
            List<Candidate> safeBorrowedParams,
            Set<Integer> safeSlots,
            Map<Integer, Candidate> createIdxToCand,
            Map<Integer, Candidate> storeIdxToCand,
            Map<Integer, Candidate> loadIdxToCand,
            Map<Integer, Candidate> invokeIdxToCand,
            Map<Integer, HelperCallSite> helperCallSites
    ) {}

    private record ClassRecord(Path path, ClassModel model, String internalName) {}

    public static Stats optimizeDirectory(Path classesDir, boolean verbose) throws IOException {
        return optimizeDirectories(List.of(classesDir), verbose);
    }

    public static Stats optimizeDirectories(List<Path> dirs, boolean verbose) throws IOException {
        List<Path> classFiles = new ArrayList<>();
        Map<String, Path> classPathByInternal = new HashMap<>();
        for (Path d : dirs) {
            if (!Files.exists(d)) continue;
            try (Stream<Path> walk = Files.walk(d)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".class"))
                        .sorted()
                        .forEach(p -> {
                            classFiles.add(p);
                            String rel = d.relativize(p).toString().replace('\\', '/');
                            if (rel.endsWith(".class")) {
                                classPathByInternal.putIfAbsent(rel.substring(0, rel.length() - 6), p);
                            }
                        });
            }
        }

        ClassHierarchyResolver resolver = ClassHierarchyResolver.ofResourceParsing(
                internalName -> {
                    Path p = classPathByInternal.get(internalName);
                    if (p != null) {
                        try {
                            return Files.newInputStream(p);
                        } catch (IOException ignored) {}
                    }
                    return null;
                }
        ).orElse(ClassHierarchyResolver.defaultResolver()).cached();

        ClassFile cf = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));

        // Pass 1: Parse all classes & discover GvmManaged classes
        Map<String, ManagedClassInfo> managedClasses = new HashMap<>();
        List<ClassRecord> callerClasses = new ArrayList<>();

        for (Path p : classFiles) {
            byte[] bytes = Files.readAllBytes(p);
            ClassModel cm = cf.parse(bytes);
            String thisName = cm.thisClass().asInternalName();
            boolean isManaged = false;
            for (var iface : cm.interfaces()) {
                if (iface.asInternalName().equals(MANAGED_INTERNAL)) {
                    isManaged = true;
                    break;
                }
            }
            if (isManaged) {
                managedClasses.put(thisName, extractManagedInfo(cm));
            } else if (!thisName.startsWith("gvm/runtime/")) {
                callerClasses.add(new ClassRecord(p, cm, thisName));
            }
        }

        if (managedClasses.isEmpty()) {
            return new Stats(classFiles.size(), 0, 0, 0, 0);
        }

        // Pass 2A: Inter-procedural fixed-point discovery of borrow-safe static helpers
        Map<String, HelperInfo> borrowHelpers = new LinkedHashMap<>();
        Map<String, AnalysisResult> helperAnalyses = new HashMap<>();
        boolean discoveredNew;
        do {
            discoveredNew = false;
            for (ClassRecord cr : callerClasses) {
                for (MethodModel mm : cr.model().methods()) {
                    if (mm.code().isEmpty()) continue;
                    if ((mm.flags().flagsMask() & ClassFile.ACC_STATIC) == 0) continue;
                    String mname = mm.methodName().stringValue();
                    if (mname.endsWith("$gvm") || mname.equals("<clinit>")) continue;

                    String fullKey = cr.internalName() + "." + mname + mm.methodType().stringValue();
                    HelperInfo existingHi = borrowHelpers.get(fullKey);

                    MethodTypeDesc mtd = mm.methodTypeSymbol();
                    Map<Integer, String> managedParamOwners = new LinkedHashMap<>();
                    for (int pi = 0; pi < mtd.parameterCount(); pi++) {
                        ClassDesc pcd = mtd.parameterType(pi);
                        if (pcd.isClassOrInterface()) {
                            String pInt = internalNameOf(pcd);
                            if (managedClasses.containsKey(pInt)) {
                                managedParamOwners.put(pi, pInt);
                            }
                        }
                    }
                    if (managedParamOwners.isEmpty()) continue;
                    if (existingHi != null && existingHi.borrowedParamIndices().size() == managedParamOwners.size()) continue;

                    AnalysisResult res = analyzeMethod(mm, managedClasses, borrowHelpers, true);
                    if (!res.safeBorrowedParams().isEmpty()) {
                        Set<Integer> safeIndices = new LinkedHashSet<>();
                        for (Candidate bc : res.safeBorrowedParams()) {
                            safeIndices.add(bc.paramIndex);
                        }
                        if (existingHi != null && existingHi.borrowedParamIndices().equals(safeIndices)) continue;
                        List<ClassDesc> synthParams = new ArrayList<>();
                        for (int pi = 0; pi < mtd.parameterCount(); pi++) {
                            if (safeIndices.contains(pi)) {
                                synthParams.add(CD_ARENA);
                                synthParams.add(ConstantDescs.CD_long);
                            } else {
                                synthParams.add(mtd.parameterType(pi));
                            }
                        }
                        MethodTypeDesc synthMtd = MethodTypeDesc.of(mtd.returnType(), synthParams);
                        HelperInfo hi = new HelperInfo(
                                cr.internalName(),
                                mname,
                                mm.methodType().stringValue(),
                                mtd,
                                mname + "$gvm",
                                synthMtd,
                                safeIndices,
                                managedParamOwners
                        );
                        borrowHelpers.put(fullKey, hi);
                        helperAnalyses.put(fullKey, res);
                        discoveredNew = true;
                    }
                }
            }
        } while (discoveredNew);

        // Pass 2B: Analyze all caller methods, enforce @ZeroGc, and determine which helpers are actually invoked
        Map<String, Map<String, AnalysisResult>> perClassMethodRewrites = new HashMap<>();
        Set<String> usedHelperKeys = new LinkedHashSet<>();
        int totalReplaced = 0;
        int totalKeptAuto = 0;

        for (ClassRecord cr : callerClasses) {
            boolean classZeroGc = hasZeroGcAnnotation(cr.model());
            Map<String, AnalysisResult> classRewrites = new HashMap<>();

            for (MethodModel mm : cr.model().methods()) {
                if (mm.code().isEmpty()) continue;
                String mname = mm.methodName().stringValue();
                if (mname.endsWith("$gvm")) continue;

                boolean methodZeroGc = classZeroGc || hasZeroGcAnnotation(mm);
                AnalysisResult res = analyzeMethod(mm, managedClasses, borrowHelpers, false);

                if (methodZeroGc && !res.escapedLocals().isEmpty()) {
                    StringBuilder msg = new StringBuilder();
                    msg.append("@ZeroGc violation in ")
                            .append(cr.internalName().replace('/', '.'))
                            .append('.').append(mname).append(':');
                    for (Candidate c : res.escapedLocals()) {
                        msg.append("\n  - ").append(simpleName(c.owner))
                                .append(" escaped (").append(c.escapeReason != null ? c.escapeReason : "unknown").append(")");
                    }
                    throw new ZeroGcViolationException(msg.toString());
                }

                if (!res.safeLocals().isEmpty() || !res.escapedLocals().isEmpty()) {
                    if (verbose) {
                        for (Candidate c : res.safeLocals()) {
                            System.out.println("[GvmScopeOptimizer] " + cr.internalName().replace('/', '.') + "."
                                    + mname + ": local " + simpleName(c.owner)
                                    + " -> scalar-replaced + pooled zero-GC arena (0 B heap)"
                                    + (methodZeroGc ? " [@ZeroGc verified]" : ""));
                        }
                        for (Candidate c : res.escapedLocals()) {
                            System.out.println("[GvmScopeOptimizer] " + cr.internalName().replace('/', '.') + "."
                                    + mname + ": escaping " + simpleName(c.owner)
                                    + " (" + (c.escapeReason != null ? c.escapeReason : "escaped")
                                    + ") -> kept Arena.ofAuto() off-heap");
                        }
                    }
                    totalReplaced += res.safeLocals().size();
                    totalKeptAuto += res.escapedLocals().size();
                }

                if (!res.safeLocals().isEmpty()) {
                    String mkey = mname + mm.methodType().stringValue();
                    classRewrites.put(mkey, res);
                    for (HelperCallSite hcs : res.helperCallSites().values()) {
                        collectTransitiveHelpers(hcs.helper().key(), helperAnalyses, usedHelperKeys);
                    }
                }
            }

            if (!classRewrites.isEmpty()) {
                perClassMethodRewrites.put(cr.internalName(), classRewrites);
            }
        }

        // Pass 3: Rewrite caller classes & synthesize referenced `$gvm` helper overloads
        int classesOptimized = 0;
        int helpersSynthesized = 0;

        for (ClassRecord cr : callerClasses) {
            Map<String, AnalysisResult> rewrites = perClassMethodRewrites.getOrDefault(cr.internalName(), Map.of());
            List<MethodModel> helpersToSynth = new ArrayList<>();
            for (MethodModel mm : cr.model().methods()) {
                String fullKey = cr.internalName() + "." + mm.methodName().stringValue() + mm.methodType().stringValue();
                if (usedHelperKeys.contains(fullKey)) {
                    helpersToSynth.add(mm);
                }
            }

            if (rewrites.isEmpty() && helpersToSynth.isEmpty()) continue;

            byte[] transformed = cf.transformClass(cr.model(), new ClassTransform() {
                @Override
                public void accept(ClassBuilder cb, ClassElement ce) {
                    if (ce instanceof MethodModel mm) {
                        String mkey = mm.methodName().stringValue() + mm.methodType().stringValue();
                        AnalysisResult res = rewrites.get(mkey);
                        if (res != null && mm.code().isPresent()) {
                            cb.transformMethod(mm, (mb, me) -> {
                                if (me instanceof CodeModel codeModel) {
                                    mb.transformCode(codeModel, createLocalScopeTransform(res));
                                } else {
                                    mb.with(me);
                                }
                            });
                            return;
                        }
                    }
                    cb.with(ce);
                }

                @Override
                public void atEnd(ClassBuilder cb) {
                    for (MethodModel origHelper : helpersToSynth) {
                        String fullKey = cr.internalName() + "." + origHelper.methodName().stringValue()
                                + origHelper.methodType().stringValue();
                        HelperInfo hi = borrowHelpers.get(fullKey);
                        AnalysisResult hRes = helperAnalyses.get(fullKey);
                        int flags = (origHelper.flags().flagsMask()
                                & (ClassFile.ACC_PUBLIC | ClassFile.ACC_PRIVATE | ClassFile.ACC_PROTECTED))
                                | ClassFile.ACC_STATIC | ClassFile.ACC_SYNTHETIC;
                        cb.withMethod(hi.synthName(), hi.synthMtd(), flags, mb -> {
                            mb.transformCode(origHelper.code().orElseThrow(),
                                    createBorrowedHelperTransform(origHelper, hi, hRes));
                        });
                    }
                }
            });

            if (verbose) {
                for (MethodModel h : helpersToSynth) {
                    String fullKey = cr.internalName() + "." + h.methodName().stringValue() + h.methodType().stringValue();
                    HelperInfo hi = borrowHelpers.get(fullKey);
                    System.out.println("[GvmScopeOptimizer] " + cr.internalName().replace('/', '.') + "."
                            + hi.synthName() + ": synthesized inter-procedural borrow-safe overload");
                }
            }
            helpersSynthesized += helpersToSynth.size();
            Files.write(cr.path(), transformed);
            classesOptimized++;
        }

        return new Stats(classFiles.size(), classesOptimized, totalReplaced, totalKeptAuto, helpersSynthesized);
    }

    private static void collectTransitiveHelpers(
            String helperKey,
            Map<String, AnalysisResult> helperAnalyses,
            Set<String> used
    ) {
        if (!used.add(helperKey)) return;
        AnalysisResult res = helperAnalyses.get(helperKey);
        if (res != null) {
            for (HelperCallSite hcs : res.helperCallSites().values()) {
                collectTransitiveHelpers(hcs.helper().key(), helperAnalyses, used);
            }
        }
    }

    private static boolean hasZeroGcAnnotation(AttributedElement elem) {
        for (Attribute<?> attr : elem.attributes()) {
            if (attr instanceof RuntimeInvisibleAnnotationsAttribute ria) {
                for (Annotation a : ria.annotations()) {
                    if (a.className().stringValue().equals(ZERO_GC_ANN_DESC)) return true;
                }
            } else if (attr instanceof RuntimeVisibleAnnotationsAttribute rva) {
                for (Annotation a : rva.annotations()) {
                    if (a.className().stringValue().equals(ZERO_GC_ANN_DESC)) return true;
                }
            }
        }
        return false;
    }

    private static String internalNameOf(ClassDesc cd) {
        String desc = cd.descriptorString();
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1);
        }
        return desc;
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

        Map<String, FactoryInfo> factories = new HashMap<>();
        Map<String, InstanceOp> instanceOps = new HashMap<>();

        for (MethodModel mm : cm.methods()) {
            String name = mm.methodName().stringValue();
            if (name.startsWith("_gvm$") || name.endsWith("$pooled") || name.equals("<init>") || name.equals("<clinit>")) continue;
            MethodTypeDesc mtd = mm.methodTypeSymbol();
            boolean isStatic = (mm.flags().flagsMask() & ClassFile.ACC_STATIC) != 0;

            if (isStatic && mtd.returnType().equals(selfCd)) {
                List<ClassDesc> arenaParams = new ArrayList<>();
                arenaParams.add(CD_ARENA);
                arenaParams.addAll(mtd.parameterList());
                MethodTypeDesc staticArenaMtd = MethodTypeDesc.of(ConstantDescs.CD_long, arenaParams);
                if (staticMethods.contains(name + staticArenaMtd.descriptorString())) {
                    String targetName = staticMethods.contains(name + "$pooled" + staticArenaMtd.descriptorString())
                            ? name + "$pooled" : name;
                    factories.put(name + mtd.descriptorString(), new FactoryInfo(targetName, staticArenaMtd));
                }
            } else if (!isStatic) {
                if (name.equals("offHeapBytes") && mtd.descriptorString().equals("()J")) {
                    instanceOps.put(name + mtd.descriptorString(), new InstanceOp(OpKind.OFF_HEAP_BYTES, null, null));
                    continue;
                }
                if (name.equals("toString") && mtd.descriptorString().equals("()Ljava/lang/String;")) {
                    instanceOps.put(name + mtd.descriptorString(), new InstanceOp(OpKind.TO_STRING, null, null));
                    continue;
                }
                List<ClassDesc> arenaParams = new ArrayList<>();
                arenaParams.add(CD_ARENA);
                arenaParams.add(ConstantDescs.CD_long);
                arenaParams.addAll(mtd.parameterList());
                MethodTypeDesc staticArenaMtd = MethodTypeDesc.of(mtd.returnType(), arenaParams);
                if (staticMethods.contains(name + staticArenaMtd.descriptorString())) {
                    String targetName = staticMethods.contains(name + "$pooled" + staticArenaMtd.descriptorString())
                            ? name + "$pooled" : name;
                    instanceOps.put(name + mtd.descriptorString(),
                            new InstanceOp(OpKind.STATIC_BRIDGE, targetName, staticArenaMtd));
                }
            }
        }

        return new ManagedClassInfo(internalName, factories, instanceOps);
    }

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
            MethodModel mm,
            Map<String, ManagedClassInfo> managedClasses,
            Map<String, HelperInfo> borrowHelpers,
            boolean includeBorrowedParams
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

        List<Candidate> allCandidates = new ArrayList<>();
        int maxSlots = paramSlots;
        for (CodeElement el : elems) {
            if (el instanceof LoadInstruction ld) maxSlots = Math.max(maxSlots, ld.slot() + (isCat2(ld.typeKind()) ? 2 : 1));
            else if (el instanceof StoreInstruction st) maxSlots = Math.max(maxSlots, st.slot() + (isCat2(st.typeKind()) ? 2 : 1));
            else if (el instanceof IncrementInstruction inc) maxSlots = Math.max(maxSlots, inc.slot() + 1);
        }

        // Optional borrowed-parameter candidates for static helpers
        if (includeBorrowedParams && (mm.flags().flagsMask() & ClassFile.ACC_STATIC) != 0) {
            MethodTypeDesc mtd = mm.methodTypeSymbol();
            int curSlot = 0;
            for (int pi = 0; pi < mtd.parameterCount(); pi++) {
                ClassDesc pcd = mtd.parameterType(pi);
                if (pcd.isClassOrInterface()) {
                    String pInt = internalNameOf(pcd);
                    ManagedClassInfo info = managedClasses.get(pInt);
                    if (info != null) {
                        Candidate bc = new Candidate(allCandidates.size(), curSlot, pi, pInt, info);
                        allCandidates.add(bc);
                    }
                }
                curSlot += isCat2(pcd) ? 2 : 1;
            }
        }

        // Local `C x = C.create(...)` candidates
        for (int i = 0; i < n; i++) {
            if (elems.get(i) instanceof InvokeInstruction inv && inv.opcode() == Opcode.INVOKESTATIC) {
                String owner = inv.owner().asInternalName();
                ManagedClassInfo info = managedClasses.get(owner);
                if (info == null) continue;
                String sig = inv.name().stringValue() + inv.type().stringValue();
                FactoryInfo fi = info.factories().get(sig);
                if (fi == null) continue;

                int j = i + 1;
                while (j < n && (elems.get(j) instanceof LineNumber
                        || elems.get(j) instanceof LocalVariable
                        || elems.get(j) instanceof LocalVariableType)) {
                    j++;
                }
                if (j < n && elems.get(j) instanceof StoreInstruction st && st.typeKind() == TypeKind.REFERENCE) {
                    int slot = st.slot();
                    Candidate c = new Candidate(allCandidates.size(), slot, owner, info, i, j, inv,
                            fi.targetName(), fi.staticMtd());
                    if (slot < paramSlots) {
                        c.escape("overwrites parameter slot");
                    }
                    allCandidates.add(c);
                } else {
                    Candidate c = new Candidate(allCandidates.size(), -1, owner, info, i, -1, inv,
                            fi.targetName(), fi.staticMtd());
                    c.escape("unstored factory result (e.g. returned or passed directly)");
                    allCandidates.add(c);
                }
            }
        }

        if (allCandidates.isEmpty()) {
            return new AnalysisResult(List.of(), List.of(), List.of(), Set.of(),
                    Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }

        // Stabilize live-range escape analysis (exact per-instruction local-slot & operand-stack tags)
        Map<Integer, Candidate> loadIdxToCand = new HashMap<>();
        Map<Integer, Candidate> invokeIdxToCand = new HashMap<>();
        Map<Integer, HelperCallSite> helperCallSites = new HashMap<>();

        while (true) {
            int escapedBefore = countEscaped(allCandidates);
            loadIdxToCand.clear();
            invokeIdxToCand.clear();
            helperCallSites.clear();

            Map<Integer, Candidate> createIdxMap = new HashMap<>();
            Map<Integer, Candidate> storeIdxMap = new HashMap<>();
            for (Candidate c : allCandidates) {
                if (!c.escaped && !c.isBorrowedParam) {
                    createIdxMap.put(c.createIdx, c);
                    storeIdxMap.put(c.storeIdx, c);
                }
            }

            runAbstractStackSimulation(
                    elems, maxSlots, labelToIdx, catches, allCandidates,
                    createIdxMap, storeIdxMap, borrowHelpers,
                    loadIdxToCand, invokeIdxToCand, helperCallSites
            );

            if (countEscaped(allCandidates) == escapedBefore) {
                break;
            }
        }

        List<Candidate> safeLocals = new ArrayList<>();
        List<Candidate> escapedLocals = new ArrayList<>();
        List<Candidate> safeBorrowed = new ArrayList<>();
        Set<Integer> safeSlots = new HashSet<>();
        Map<Integer, Candidate> safeCreate = new HashMap<>();
        Map<Integer, Candidate> safeStore = new HashMap<>();
        Map<Integer, Candidate> safeLoad = new HashMap<>();
        Map<Integer, Candidate> safeInvoke = new HashMap<>();

        for (Candidate c : allCandidates) {
            if (c.isBorrowedParam) {
                if (!c.escaped) {
                    safeBorrowed.add(c);
                    safeSlots.add(c.slot);
                }
            } else if (!c.escaped) {
                safeLocals.add(c);
                safeSlots.add(c.slot);
                safeCreate.put(c.createIdx, c);
                safeStore.put(c.storeIdx, c);
            } else {
                escapedLocals.add(c);
            }
        }
        for (var e : loadIdxToCand.entrySet()) {
            if (!e.getValue().escaped) safeLoad.put(e.getKey(), e.getValue());
        }
        for (var e : invokeIdxToCand.entrySet()) {
            if (!e.getValue().escaped) safeInvoke.put(e.getKey(), e.getValue());
        }

        return new AnalysisResult(safeLocals, escapedLocals, safeBorrowed, safeSlots,
                safeCreate, safeStore, safeLoad, safeInvoke, helperCallSites);
    }

    private static int countEscaped(List<Candidate> cands) {
        int cnt = 0;
        for (Candidate c : cands) if (c.escaped) cnt++;
        return cnt;
    }

    private static void runAbstractStackSimulation(
            List<CodeElement> elems,
            int maxSlots,
            Map<Label, Integer> labelToIdx,
            List<ExceptionCatch> catches,
            List<Candidate> allCandidates,
            Map<Integer, Candidate> createIdxMap,
            Map<Integer, Candidate> storeIdxMap,
            Map<String, HelperInfo> borrowHelpers,
            Map<Integer, Candidate> loadIdxToCand,
            Map<Integer, Candidate> invokeIdxToCand,
            Map<Integer, HelperCallSite> helperCallSites
    ) {
        int n = elems.size();
        int[][] inStack = new int[n][];
        int[][] inLocals = new int[n][];
        ArrayDeque<Integer> worklist = new ArrayDeque<>();

        int[] initLocals = new int[maxSlots + 2];
        Arrays.fill(initLocals, TAG_OTHER);
        for (Candidate c : allCandidates) {
            if (c.isBorrowedParam && !c.escaped) {
                initLocals[c.slot] = c.id;
            }
        }
        inStack[0] = new int[0];
        inLocals[0] = initLocals;
        worklist.add(0);

        // Pre-resolve exception handler ranges
        int[][] catchRanges = new int[catches.size()][3];
        for (int ci = 0; ci < catches.size(); ci++) {
            ExceptionCatch ec = catches.get(ci);
            catchRanges[ci][0] = labelToIdx.getOrDefault(ec.tryStart(), 0);
            catchRanges[ci][1] = labelToIdx.getOrDefault(ec.tryEnd(), n);
            catchRanges[ci][2] = labelToIdx.getOrDefault(ec.handler(), -1);
        }

        boolean simulationAborted = false;

        while (!worklist.isEmpty()) {
            int idx = worklist.poll();
            int[] st = inStack[idx];
            int[] locs = inLocals[idx];
            if (st == null || locs == null) continue;

            // Propagate current locals into any active catch handler covering idx
            for (int[] cr : catchRanges) {
                if (cr[2] >= 0 && idx >= cr[0] && idx < cr[1]) {
                    propagate(inStack, inLocals, cr[2], new int[]{TAG_OTHER}, locs, allCandidates, worklist);
                }
            }

            CodeElement el = elems.get(idx);
            if (!(el instanceof Instruction ins)) {
                if (idx + 1 < n) {
                    propagate(inStack, inLocals, idx + 1, st, locs, allCandidates, worklist);
                }
                continue;
            }

            List<Integer> stk = new ArrayList<>(st.length + 4);
            for (int v : st) stk.add(v);
            int[] outLocals = locs.clone();

            boolean fallsThrough = true;
            List<Integer> branchTargets = new ArrayList<>();

            try {
                if (ins instanceof LoadInstruction ld) {
                    if (ld.typeKind() == TypeKind.REFERENCE) {
                        int tag = outLocals[ld.slot()];
                        Candidate lc = (tag >= 0) ? allCandidates.get(tag) : null;
                        Candidate prev = loadIdxToCand.get(idx);
                        if (lc != null && !lc.escaped) {
                            if (prev != null && prev != lc) {
                                prev.escape("local slot merged across branches");
                                lc.escape("local slot merged across branches");
                                stk.add(TAG_OTHER);
                            } else {
                                loadIdxToCand.put(idx, lc);
                                stk.add(lc.id);
                            }
                        } else {
                            if (prev != null) {
                                prev.escape("local slot merged with non-candidate value");
                            }
                            stk.add(TAG_OTHER);
                        }
                    } else {
                        pushOther(stk, isCat2(ld.typeKind()) ? 2 : 1);
                    }
                } else if (ins instanceof StoreInstruction store) {
                    int count = isCat2(store.typeKind()) ? 2 : 1;
                    Candidate expected = storeIdxMap.get(idx);
                    if (expected != null && count == 1) {
                        int popped = popOne(stk);
                        if (popped != expected.id && popped >= 0) {
                            markEscaped(allCandidates, popped, "copied to another local variable");
                        }
                        outLocals[store.slot()] = expected.id;
                    } else {
                        popAndEscape(stk, count, allCandidates, "copied to another local variable");
                        outLocals[store.slot()] = TAG_OTHER;
                        if (count == 2 && store.slot() + 1 < outLocals.length) {
                            outLocals[store.slot() + 1] = TAG_OTHER;
                        }
                    }
                } else if (ins instanceof InvokeInstruction inv) {
                    MethodTypeDesc mtd = inv.typeSymbol();
                    String calleeKey = inv.owner().asInternalName() + "." + inv.name().stringValue() + inv.type().stringValue();
                    HelperInfo helper = (inv.opcode() == Opcode.INVOKESTATIC) ? borrowHelpers.get(calleeKey) : null;

                    int pCount = mtd.parameterCount();
                    int[] argTags = new int[pCount];
                    for (int pi = pCount - 1; pi >= 0; pi--) {
                        if (isCat2(mtd.parameterType(pi))) {
                            int t2 = popOne(stk);
                            int t1 = popOne(stk);
                            markEscaped(allCandidates, t1, "passed to " + inv.name().stringValue());
                            markEscaped(allCandidates, t2, "passed to " + inv.name().stringValue());
                            argTags[pi] = TAG_OTHER;
                        } else {
                            argTags[pi] = popOne(stk);
                        }
                    }

                    boolean rewriteAsHelper = false;
                    if (helper != null) {
                        boolean allBorrowedMatch = true;
                        for (int bpi : helper.borrowedParamIndices()) {
                            int tag = argTags[bpi];
                            Candidate bc = tag >= 0 ? allCandidates.get(tag) : null;
                            if (bc == null || bc.escaped
                                    || !bc.owner.equals(helper.paramIndexToManagedOwner().get(bpi))) {
                                allBorrowedMatch = false;
                                break;
                            }
                        }
                        if (allBorrowedMatch) {
                            rewriteAsHelper = true;
                            helperCallSites.put(idx, new HelperCallSite(idx, helper));
                            for (int pi = 0; pi < pCount; pi++) {
                                if (!helper.borrowedParamIndices().contains(pi)) {
                                    markEscaped(allCandidates, argTags[pi], "passed to " + inv.name().stringValue());
                                }
                            }
                        }
                    }

                    if (!rewriteAsHelper) {
                        for (int pi = 0; pi < pCount; pi++) {
                            markEscaped(allCandidates, argTags[pi],
                                    "passed to non-borrowing method " + simpleName(inv.owner().asInternalName())
                                            + "." + inv.name().stringValue());
                        }
                    }

                    Candidate createCand = createIdxMap.get(idx);
                    if (createCand != null) {
                        stk.add(createCand.id);
                    } else {
                        if (inv.opcode() != Opcode.INVOKESTATIC) {
                            int recv = popOne(stk);
                            if (recv >= 0) {
                                Candidate rc = allCandidates.get(recv);
                                String sig = inv.name().stringValue() + inv.type().stringValue();
                                if (rc != null && !rc.escaped
                                        && inv.opcode() == Opcode.INVOKEVIRTUAL
                                        && inv.owner().asInternalName().equals(rc.owner)
                                        && rc.info.instanceOps().containsKey(sig)) {
                                    invokeIdxToCand.put(idx, rc);
                                } else {
                                    markEscaped(allCandidates, recv, "called unsupported method " + inv.name().stringValue());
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
                    popAndEscape(stk, argSlots, allCandidates, "captured by lambda / invokedynamic");
                    if (!mtd.returnType().equals(ConstantDescs.CD_void)) {
                        pushOther(stk, isCat2(mtd.returnType()) ? 2 : 1);
                    }
                } else if (ins instanceof FieldInstruction fi) {
                    int fSlots = isCat2(fi.typeSymbol()) ? 2 : 1;
                    switch (fi.opcode()) {
                        case GETSTATIC -> pushOther(stk, fSlots);
                        case PUTSTATIC -> popAndEscape(stk, fSlots, allCandidates, "stored into static field " + fi.name().stringValue());
                        case GETFIELD -> {
                            popAndEscape(stk, 1, allCandidates, "field access " + fi.name().stringValue());
                            pushOther(stk, fSlots);
                        }
                        case PUTFIELD -> popAndEscape(stk, fSlots + 1, allCandidates, "stored into field " + fi.name().stringValue());
                        default -> simulationAborted = true;
                    }
                } else if (ins instanceof ConstantInstruction ci) {
                    pushOther(stk, isCat2(ci.typeKind()) ? 2 : 1);
                } else if (ins instanceof OperatorInstruction op) {
                    int[] delta = operatorPopPush(op.opcode());
                    popAndEscape(stk, delta[0], allCandidates, "operator " + op.opcode());
                    pushOther(stk, delta[1]);
                } else if (ins instanceof ConvertInstruction cv) {
                    popAndEscape(stk, isCat2(cv.fromType()) ? 2 : 1, allCandidates, "type conversion");
                    pushOther(stk, isCat2(cv.toType()) ? 2 : 1);
                } else if (ins instanceof StackInstruction si) {
                    switch (si.opcode()) {
                        case POP -> popAndEscape(stk, 1, allCandidates, "discarded on stack (POP)");
                        case POP2 -> popAndEscape(stk, 2, allCandidates, "discarded on stack (POP2)");
                        case DUP -> {
                            int v1 = popOne(stk);
                            markEscaped(allCandidates, v1, "duplicated on stack (DUP)");
                            pushOther(stk, 2);
                        }
                        case DUP_X1 -> { popAndEscape(stk, 2, allCandidates, "DUP_X1"); pushOther(stk, 3); }
                        case DUP_X2 -> { popAndEscape(stk, 3, allCandidates, "DUP_X2"); pushOther(stk, 4); }
                        case DUP2 -> { popAndEscape(stk, 2, allCandidates, "DUP2"); pushOther(stk, 4); }
                        case DUP2_X1 -> { popAndEscape(stk, 3, allCandidates, "DUP2_X1"); pushOther(stk, 5); }
                        case DUP2_X2 -> { popAndEscape(stk, 4, allCandidates, "DUP2_X2"); pushOther(stk, 6); }
                        case SWAP -> { popAndEscape(stk, 2, allCandidates, "SWAP"); pushOther(stk, 2); }
                        default -> simulationAborted = true;
                    }
                } else if (ins instanceof BranchInstruction br) {
                    int pops = branchPops(br.opcode());
                    popAndEscape(stk, pops, allCandidates, "reference comparison (" + br.opcode() + ")");
                    Integer tIdx = labelToIdx.get(br.target());
                    if (tIdx != null) branchTargets.add(tIdx);
                    if (br.opcode() == Opcode.GOTO || br.opcode() == Opcode.GOTO_W) {
                        fallsThrough = false;
                    }
                } else if (ins instanceof TableSwitchInstruction ts) {
                    popAndEscape(stk, 1, allCandidates, "tableswitch");
                    fallsThrough = false;
                    addLabelTarget(labelToIdx, ts.defaultTarget(), branchTargets);
                    for (SwitchCase sc : ts.cases()) addLabelTarget(labelToIdx, sc.target(), branchTargets);
                } else if (ins instanceof LookupSwitchInstruction ls) {
                    popAndEscape(stk, 1, allCandidates, "lookupswitch");
                    fallsThrough = false;
                    addLabelTarget(labelToIdx, ls.defaultTarget(), branchTargets);
                    for (SwitchCase sc : ls.cases()) addLabelTarget(labelToIdx, sc.target(), branchTargets);
                } else if (ins instanceof ReturnInstruction) {
                    for (int v : stk) markEscaped(allCandidates, v, "returned from method (ARETURN)");
                    fallsThrough = false;
                } else if (ins instanceof ThrowInstruction) {
                    for (int v : stk) markEscaped(allCandidates, v, "thrown (ATHROW)");
                    fallsThrough = false;
                } else if (ins instanceof ArrayLoadInstruction al) {
                    popAndEscape(stk, 2, allCandidates, "array load");
                    pushOther(stk, isCat2(al.typeKind()) ? 2 : 1);
                } else if (ins instanceof ArrayStoreInstruction as) {
                    popAndEscape(stk, 2 + (isCat2(as.typeKind()) ? 2 : 1), allCandidates, "stored into array (AASTORE)");
                } else if (ins instanceof NewObjectInstruction) {
                    pushOther(stk, 1);
                } else if (ins instanceof NewPrimitiveArrayInstruction || ins instanceof NewReferenceArrayInstruction) {
                    popAndEscape(stk, 1, allCandidates, "newarray");
                    pushOther(stk, 1);
                } else if (ins instanceof NewMultiArrayInstruction nma) {
                    popAndEscape(stk, nma.dimensions(), allCandidates, "multianewarray");
                    pushOther(stk, 1);
                } else if (ins instanceof TypeCheckInstruction tc) {
                    popAndEscape(stk, 1, allCandidates, tc.opcode().toString());
                    pushOther(stk, 1);
                } else if (ins instanceof IncrementInstruction || ins instanceof NopInstruction) {
                    // no stack effect
                } else if (ins instanceof MonitorInstruction) {
                    popAndEscape(stk, 1, allCandidates, "synchronized monitor");
                } else {
                    simulationAborted = true;
                }
            } catch (RuntimeException ex) {
                simulationAborted = true;
            }

            if (simulationAborted) {
                for (Candidate c : allCandidates) c.escape("unsupported bytecode pattern");
                break;
            }

            int[] out = new int[stk.size()];
            for (int k = 0; k < stk.size(); k++) out[k] = stk.get(k);

            if (fallsThrough && idx + 1 < n) {
                propagate(inStack, inLocals, idx + 1, out, outLocals, allCandidates, worklist);
            }
            for (int tgt : branchTargets) {
                propagate(inStack, inLocals, tgt, out, outLocals, allCandidates, worklist);
            }
        }
    }

    private static void addLabelTarget(Map<Label, Integer> map, Label l, List<Integer> out) {
        Integer idx = map.get(l);
        if (idx != null) out.add(idx);
    }

    private static void propagate(
            int[][] inStack,
            int[][] inLocals,
            int targetIdx,
            int[] incomingStack,
            int[] incomingLocals,
            List<Candidate> allCandidates,
            ArrayDeque<Integer> worklist
    ) {
        int[] existingStack = inStack[targetIdx];
        int[] existingLocals = inLocals[targetIdx];
        if (existingStack == null || existingLocals == null) {
            inStack[targetIdx] = incomingStack.clone();
            inLocals[targetIdx] = incomingLocals.clone();
            worklist.add(targetIdx);
            return;
        }
        boolean changed = false;
        if (existingStack.length != incomingStack.length) {
            for (int v : existingStack) markEscaped(allCandidates, v, "stack height mismatch at merge");
            for (int v : incomingStack) markEscaped(allCandidates, v, "stack height mismatch at merge");
        } else {
            for (int i = 0; i < existingStack.length; i++) {
                if (existingStack[i] != incomingStack[i]) {
                    markEscaped(allCandidates, existingStack[i], "merged across control-flow branch");
                    markEscaped(allCandidates, incomingStack[i], "merged across control-flow branch");
                    if (existingStack[i] != TAG_OTHER) {
                        existingStack[i] = TAG_OTHER;
                        changed = true;
                    }
                }
            }
        }
        for (int i = 0; i < existingLocals.length; i++) {
            if (existingLocals[i] != incomingLocals[i] && existingLocals[i] != TAG_OTHER) {
                existingLocals[i] = TAG_OTHER;
                changed = true;
            }
        }
        if (changed) {
            worklist.add(targetIdx);
        }
    }

    private static void markEscaped(List<Candidate> allCandidates, int tag, String reason) {
        if (tag >= 0) {
            allCandidates.get(tag).escape(reason);
        }
    }

    private static int popOne(List<Integer> stk) {
        return stk.remove(stk.size() - 1);
    }

    private static void popAndEscape(List<Integer> stk, int count, List<Candidate> allCandidates, String reason) {
        for (int i = 0; i < count; i++) {
            markEscaped(allCandidates, popOne(stk), reason);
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

    // Rewrites a regular caller method that owns local non-escaping GvmManaged variables
    private static CodeTransform createLocalScopeTransform(AnalysisResult res) {
        return new CodeTransform() {
            int idx = 0;
            int excSlot;
            Label tryStart;
            Label tryEnd;
            Label catchHandler;

            @Override
            public void atStart(CodeBuilder cb) {
                for (Candidate c : res.safeLocals()) {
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

                if (el instanceof LocalVariable lv && res.safeSlots().contains(lv.slot())) return;
                if (el instanceof LocalVariableType lvt && res.safeSlots().contains(lvt.slot())) return;

                Candidate createCand = res.createIdxToCand().get(i);
                if (createCand != null) {
                    emitLocalCreate(cb, createCand);
                    return;
                }
                if (res.storeIdxToCand().containsKey(i)) return;

                Candidate loadCand = res.loadIdxToCand().get(i);
                if (loadCand != null) {
                    cb.aload(loadCand.arenaSlot);
                    cb.lload(loadCand.handleSlot);
                    return;
                }

                Candidate invCand = res.invokeIdxToCand().get(i);
                if (invCand != null && el instanceof InvokeInstruction inv) {
                    emitInstanceOpRewrite(cb, invCand, inv);
                    return;
                }

                HelperCallSite hcs = res.helperCallSites().get(i);
                if (hcs != null) {
                    cb.invokestatic(
                            ClassDesc.ofInternalName(hcs.helper().ownerInternal()),
                            hcs.helper().synthName(),
                            hcs.helper().synthMtd()
                    );
                    return;
                }

                if (el instanceof ReturnInstruction) {
                    emitReleaseAll(cb, res.safeLocals());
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
                emitReleaseAll(cb, res.safeLocals());
                cb.aload(excSlot);
                cb.athrow();
                cb.exceptionCatchAll(tryStart, tryEnd, catchHandler);
            }
        };
    }

    // Synthesizes a borrow-safe `$gvm` static helper overload (with remapped parameter & local slots)
    private static CodeTransform createBorrowedHelperTransform(
            MethodModel origHelper,
            HelperInfo hi,
            AnalysisResult res
    ) {
        MethodTypeDesc origMtd = hi.origMtd();
        CodeModel origCode = origHelper.code().orElseThrow();
        int origParamSlots = paramSlotCount(origHelper);
        int shift = hi.borrowedParamIndices().size() * 2;

        // Build exact oldSlot -> newSlot mapping for non-borrowed parameters & all body locals
        int maxOrigSlot = origParamSlots;
        for (CodeElement el : origCode.elementList()) {
            if (el instanceof LoadInstruction ld) maxOrigSlot = Math.max(maxOrigSlot, ld.slot() + (isCat2(ld.typeKind()) ? 2 : 1));
            else if (el instanceof StoreInstruction st) maxOrigSlot = Math.max(maxOrigSlot, st.slot() + (isCat2(st.typeKind()) ? 2 : 1));
            else if (el instanceof IncrementInstruction inc) maxOrigSlot = Math.max(maxOrigSlot, inc.slot() + 1);
        }

        int[] slotMap = new int[maxOrigSlot + 4];
        Map<Integer, Integer> borrowedArenaSlot = new HashMap<>();
        Map<Integer, Integer> borrowedHandleSlot = new HashMap<>();

        int oldSlot = 0;
        int newSlot = 0;
        for (int pi = 0; pi < origMtd.parameterCount(); pi++) {
            int w = isCat2(origMtd.parameterType(pi)) ? 2 : 1;
            if (hi.borrowedParamIndices().contains(pi)) {
                borrowedArenaSlot.put(oldSlot, newSlot);
                borrowedHandleSlot.put(oldSlot, newSlot + 1);
                newSlot += 3;
            } else {
                slotMap[oldSlot] = newSlot;
                newSlot += w;
            }
            oldSlot += w;
        }
        for (int s = origParamSlots; s < slotMap.length; s++) {
            slotMap[s] = s + shift;
        }
        final int[] nextFresh = { maxOrigSlot + shift + 2 };

        return new CodeTransform() {
            int idx = 0;
            int excSlot = -1;
            Label tryStart;
            Label tryEnd;
            Label catchHandler;
            final boolean hasLocals = !res.safeLocals().isEmpty();

            @Override
            public void atStart(CodeBuilder cb) {
                for (Candidate bc : res.safeBorrowedParams()) {
                    bc.arenaSlot = borrowedArenaSlot.get(bc.slot);
                    bc.handleSlot = borrowedHandleSlot.get(bc.slot);
                }
                if (hasLocals) {
                    for (Candidate lc : res.safeLocals()) {
                        lc.arenaSlot = nextFresh[0]++;
                        lc.handleSlot = nextFresh[0];
                        nextFresh[0] += 2;
                        cb.aconst_null();
                        cb.astore(lc.arenaSlot);
                        cb.lconst_0();
                        cb.lstore(lc.handleSlot);
                    }
                    excSlot = nextFresh[0]++;
                    tryStart = cb.newLabel();
                    tryEnd = cb.newLabel();
                    catchHandler = cb.newLabel();
                    cb.labelBinding(tryStart);
                }
            }

            @Override
            public void accept(CodeBuilder cb, CodeElement el) {
                int i = idx++;

                if (el instanceof LocalVariable || el instanceof LocalVariableType) return;

                Candidate createCand = res.createIdxToCand().get(i);
                if (createCand != null) {
                    emitLocalCreateExplicit(cb, createCand, nextFresh);
                    return;
                }
                if (res.storeIdxToCand().containsKey(i)) return;

                Candidate loadCand = res.loadIdxToCand().get(i);
                if (loadCand != null) {
                    cb.aload(loadCand.arenaSlot);
                    cb.lload(loadCand.handleSlot);
                    return;
                }
                if (el instanceof LoadInstruction ld) {
                    cb.loadLocal(ld.typeKind(), slotMap[ld.slot()]);
                    return;
                }

                if (el instanceof StoreInstruction st) {
                    cb.storeLocal(st.typeKind(), slotMap[st.slot()]);
                    return;
                }

                if (el instanceof IncrementInstruction inc) {
                    cb.iinc(slotMap[inc.slot()], inc.constant());
                    return;
                }

                Candidate invCand = res.invokeIdxToCand().get(i);
                if (invCand != null && el instanceof InvokeInstruction inv) {
                    emitInstanceOpRewrite(cb, invCand, inv);
                    return;
                }

                HelperCallSite hcs = res.helperCallSites().get(i);
                if (hcs != null) {
                    cb.invokestatic(
                            ClassDesc.ofInternalName(hcs.helper().ownerInternal()),
                            hcs.helper().synthName(),
                            hcs.helper().synthMtd()
                    );
                    return;
                }

                if (hasLocals && el instanceof ReturnInstruction) {
                    emitReleaseAll(cb, res.safeLocals());
                    cb.with(el);
                    return;
                }

                cb.with(el);
            }

            @Override
            public void atEnd(CodeBuilder cb) {
                if (hasLocals) {
                    cb.labelBinding(tryEnd);
                    cb.labelBinding(catchHandler);
                    cb.astore(excSlot);
                    emitReleaseAll(cb, res.safeLocals());
                    cb.aload(excSlot);
                    cb.athrow();
                    cb.exceptionCatchAll(tryStart, tryEnd, catchHandler);
                }
            }
        };
    }

    private static void emitLocalCreate(CodeBuilder cb, Candidate createCand) {
        MethodTypeDesc factoryMtd = createCand.createInv.typeSymbol();
        List<ClassDesc> params = factoryMtd.parameterList();
        int[] tmpSlots = new int[params.size()];
        for (int p = 0; p < params.size(); p++) {
            tmpSlots[p] = cb.allocateLocal(TypeKind.from(params.get(p)));
        }
        emitLocalCreateBody(cb, createCand, params, tmpSlots);
    }

    private static void emitLocalCreateExplicit(CodeBuilder cb, Candidate createCand, int[] nextFresh) {
        MethodTypeDesc factoryMtd = createCand.createInv.typeSymbol();
        List<ClassDesc> params = factoryMtd.parameterList();
        int[] tmpSlots = new int[params.size()];
        int cur = nextFresh[0];
        for (int p = 0; p < params.size(); p++) {
            tmpSlots[p] = cur;
            cur += isCat2(params.get(p)) ? 2 : 1;
        }
        nextFresh[0] = cur;
        emitLocalCreateBody(cb, createCand, params, tmpSlots);
    }

    private static void emitLocalCreateBody(CodeBuilder cb, Candidate createCand, List<ClassDesc> params, int[] tmpSlots) {
        for (int p = params.size() - 1; p >= 0; p--) {
            cb.storeLocal(TypeKind.from(params.get(p)), tmpSlots[p]);
        }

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

        cb.aload(createCand.arenaSlot);
        for (int p = 0; p < params.size(); p++) {
            cb.loadLocal(TypeKind.from(params.get(p)), tmpSlots[p]);
        }
        cb.invokestatic(
                ClassDesc.ofInternalName(createCand.owner),
                createCand.staticCreateName,
                createCand.staticCreateMtd
        );
        cb.lstore(createCand.handleSlot);
    }

    private static void emitInstanceOpRewrite(CodeBuilder cb, Candidate invCand, InvokeInstruction inv) {
        String sig = inv.name().stringValue() + inv.type().stringValue();
        InstanceOp op = invCand.info.instanceOps().get(sig);
        switch (op.kind()) {
            case OFF_HEAP_BYTES -> {
                cb.pop2();
                cb.invokevirtual(CD_ARENA, "usedBytes", MTD_USED_BYTES);
            }
            case TO_STRING -> {
                cb.pop2();
                cb.ldc(simpleName(invCand.owner));
                cb.invokestatic(CD_RUNTIME, "formatManaged", MTD_FORMAT_MANAGED);
            }
            case STATIC_BRIDGE -> cb.invokestatic(
                    ClassDesc.ofInternalName(invCand.owner),
                    op.targetName(),
                    op.staticMtd()
            );
        }
    }

    private static void emitReleaseAll(CodeBuilder cb, List<Candidate> safeLocals) {
        for (Candidate c : safeLocals) {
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
                + s.localsKeptAuto() + " escaping Arena.ofAuto(), "
                + s.helpersSynthesized() + " borrow-safe helpers synthesized)");
    }
}
