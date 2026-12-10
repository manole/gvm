package gvm.compiler;

import gvm.compiler.Bytecode.*;
import gvm.compiler.Bytecode.Module;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-Java CLI compiler for zero-GC .jless source files or source directories -> verified JVM .class bytecode.
 *
 * Features:
 * - Auto-derives JVM internal class name from `package ...;` declarations + filename stem
 * - Accepts individual `.jless` files OR directories (compiles all `*.jless` recursively)
 * - Optional `--emit-stubs <dir>` to generate `.java` API stubs for IDE autocomplete / two-phase builds
 *
 * Usage:
 *   java -cp <build> gvm.compiler.JlessCompiler <file.jless | src_dir>... -d <out_dir> [--emit-stubs <stub_dir>] [--class-name <Name>]
 */
public final class JlessCompiler {
    private static final Pattern PACKAGE_PATTERN =
            Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][A-Za-z0-9_.]*)\\s*;");

    public static String extractPackageName(String src) {
        Matcher m = PACKAGE_PATTERN.matcher(src);
        return m.find() ? m.group(1) : "";
    }

    public static Path compileFile(Path sourcePath, Path outDir, String explicitClassName) throws IOException {
        return compileFile(sourcePath, outDir, explicitClassName, null);
    }

    public static Path compileFile(
            Path sourcePath,
            Path outDir,
            String explicitClassName,
            Path stubsDir
    ) throws IOException {
        String src = Files.readString(sourcePath);
        Module mod = Codegen.compile(src, false);
        String stem = stripExtension(sourcePath.getFileName().toString());
        String pkg = extractPackageName(src);
        String internalName;
        if (explicitClassName != null) {
            internalName = explicitClassName.replace('.', '/');
        } else if (!pkg.isEmpty()) {
            internalName = pkg.replace('.', '/') + "/" + stem;
        } else {
            internalName = stem;
        }

        Path outPath = JvmClassEmitter.emitClassFile(mod, internalName, outDir);
        if (stubsDir != null) {
            emitJavaStub(mod, pkg, stem, stubsDir);
        }
        return outPath;
    }

    public static List<Path> compileDirectory(Path srcRoot, Path outDir, Path stubsDir) throws IOException {
        List<Path> jlessFiles;
        try (Stream<Path> walk = Files.walk(srcRoot)) {
            jlessFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".jless"))
                    .sorted()
                    .toList();
        }
        List<Path> outputs = new ArrayList<>();
        for (Path f : jlessFiles) {
            outputs.add(compileFile(f, outDir, null, stubsDir));
        }
        return outputs;
    }

    private static String javaBridgeType(ValueType vt) {
        if (vt.kind() == TypeKind.VOID) return "void";
        if (vt.kind() == TypeKind.I32) return "int";
        if (vt.kind() == TypeKind.I64) return "long";
        if (vt.kind() == TypeKind.F64) return "double";
        if (vt.kind() == TypeKind.BOOL) return "boolean";
        if (vt.isRef() && vt.elemKind() == TypeKind.I64 && vt.structIdx() == -1) return "long[]";
        if (vt.isRefStr()) return "String";
        return null;
    }

    private static void emitJavaStub(Module mod, String pkg, String simpleName, Path stubsDir) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("// Auto-generated Java API stub for zero-GC .jless class (for IDE / two-phase builds)\n");
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        boolean hasManaged = false;
        String prefix = simpleName + "__";
        for (FunctionDef fn : mod.functions) {
            if (fn.name.startsWith(prefix) && !fn.name.substring(prefix.length()).startsWith("init_")
                    && fn.arenaRegion >= 0 && fn.returnTypes.size() == 1 && fn.returnTypes.get(0).isRef()) {
                boolean anyRefParam = false;
                for (ValueType pt : fn.paramTypes) if (pt.isRef()) anyRefParam = true;
                if (!anyRefParam) { hasManaged = true; break; }
            }
        }
        sb.append("public final class ").append(simpleName)
                .append(hasManaged ? " implements gvm.runtime.GvmManaged {\n" : " {\n");
        if (hasManaged) {
            sb.append("    private ").append(simpleName).append("() {}\n");
            sb.append("    public long offHeapBytes() { throw new UnsupportedOperationException(); }\n");
            sb.append("    @Override public String toString() { throw new UnsupportedOperationException(); }\n");
        }
        for (FunctionDef fn : mod.functions) {
            if (fn.name.equals("main")) {
                sb.append("    public static void main(String[] args) { throw new UnsupportedOperationException(); }\n");
                continue;
            }
            if (!fn.name.startsWith(prefix)) continue;
            String mname = fn.name.substring(prefix.length());
            if (mname.startsWith("init_") || fn.returnTypes.size() > 1) continue;

            ValueType retVt = fn.returnTypes.isEmpty() ? ValueType.voidType() : fn.returnTypes.get(0);
            if (fn.arenaRegion >= 0) {
                String retJava = switch (retVt.kind()) {
                    case VOID -> "void";
                    case F64 -> "double";
                    case BOOL -> "boolean";
                    default -> "long";
                };
                List<String> params = new ArrayList<>();
                params.add("gvm.runtime.GvmArena arena");
                for (int i = 0; i < fn.paramTypes.size(); i++) {
                    String pt = switch (fn.paramTypes.get(i).kind()) {
                        case F64 -> "double";
                        case BOOL -> "boolean";
                        default -> "long";
                    };
                    params.add(pt + " p" + i);
                }
                sb.append("    public static ").append(retJava).append(" ").append(mname)
                        .append("(").append(String.join(", ", params))
                        .append(") { throw new UnsupportedOperationException(); }\n");

                if (hasManaged) {
                    boolean anyRefParam = false;
                    for (ValueType pt : fn.paramTypes) if (pt.isRef()) anyRefParam = true;
                    if (!anyRefParam && retVt.isRef()) {
                        List<String> fParams = new ArrayList<>();
                        for (int i = 0; i < fn.paramTypes.size(); i++) {
                            String pt = switch (fn.paramTypes.get(i).kind()) {
                                case F64 -> "double";
                                case BOOL -> "boolean";
                                default -> "long";
                            };
                            fParams.add(pt + " p" + i);
                        }
                        sb.append("    public static ").append(simpleName).append(" ").append(mname)
                                .append("(").append(String.join(", ", fParams))
                                .append(") { throw new UnsupportedOperationException(); }\n");
                    } else if (!fn.paramTypes.isEmpty() && fn.paramTypes.get(0).isRef()) {
                        List<String> iParams = new ArrayList<>();
                        for (int i = 1; i < fn.paramTypes.size(); i++) {
                            String pt = switch (fn.paramTypes.get(i).kind()) {
                                case F64 -> "double";
                                case BOOL -> "boolean";
                                default -> "long";
                            };
                            iParams.add(pt + " p" + i);
                        }
                        sb.append("    public ").append(retJava).append(" ").append(mname)
                                .append("(").append(String.join(", ", iParams))
                                .append(") { throw new UnsupportedOperationException(); }\n");
                    }
                }
                continue;
            }
            String retJava = javaBridgeType(retVt);
            if (retJava == null) continue;

            List<String> params = new ArrayList<>();
            boolean ok = true;
            for (int i = 0; i < fn.paramTypes.size(); i++) {
                String pt = javaBridgeType(fn.paramTypes.get(i));
                if (pt == null) { ok = false; break; }
                params.add(pt + " p" + i);
            }
            if (!ok) continue;

            sb.append("    public static ").append(retJava).append(" ").append(mname)
                    .append("(").append(String.join(", ", params))
                    .append(") { throw new UnsupportedOperationException(); }\n");
        }
        sb.append("}\n");

        Path stubPath = pkg.isEmpty()
                ? stubsDir.resolve(simpleName + ".java")
                : stubsDir.resolve(pkg.replace('.', '/')).resolve(simpleName + ".java");
        if (stubPath.getParent() != null) Files.createDirectories(stubPath.getParent());
        Files.writeString(stubPath, sb.toString());
    }

    private static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: JlessCompiler <file.jless | src_dir>... [-d <out_dir>] [--emit-stubs <stub_dir>] [--class-name <Name>]");
            System.exit(1);
        }
        List<Path> inputs = new ArrayList<>();
        Path outDir = Path.of(".");
        Path stubsDir = null;
        String className = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-d", "--out-dir" -> outDir = Path.of(args[++i]);
                case "--emit-stubs" -> stubsDir = Path.of(args[++i]);
                case "--class-name" -> className = args[++i];
                default -> inputs.add(Path.of(args[i]));
            }
        }
        if (inputs.isEmpty()) {
            System.err.println("Missing source .jless file or directory");
            System.exit(1);
        }
        for (Path input : inputs) {
            if (Files.isDirectory(input)) {
                List<Path> compiled = compileDirectory(input, outDir, stubsDir);
                for (Path outPath : compiled) {
                    System.out.println("Compiled (pure-Java JlessCompiler) -> " + outPath + " (" + Files.size(outPath) + " bytes)");
                }
            } else {
                Path outPath = compileFile(input, outDir, className, stubsDir);
                System.out.println("Compiled (pure-Java JlessCompiler) " + input + " -> " + outPath + " (" + Files.size(outPath) + " bytes)");
            }
        }
    }
}
