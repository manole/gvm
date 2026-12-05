package gvm.compiler;

import gvm.compiler.Bytecode.Module;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Pure-Java CLI compiler for zero-GC .jless source files -> verified JVM .class bytecode.
 *
 * Usage:
 *   java -cp <build> gvm.compiler.JlessCompiler <source.jless> -d <out_dir> [--class-name <Name>]
 */
public final class JlessCompiler {
    public static Path compileFile(Path sourcePath, Path outDir, String className) throws Exception {
        String src = Files.readString(sourcePath);
        Module mod = Codegen.compile(src);
        String cls = className != null ? className : stripExtension(sourcePath.getFileName().toString());
        return JvmClassEmitter.emitClassFile(mod, cls, outDir);
    }

    private static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("Usage: JlessCompiler <file.jless> [-d <out_dir>] [--class-name <Name>]");
            System.exit(1);
        }
        Path source = null;
        Path outDir = Path.of(".");
        String className = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-d", "--out-dir" -> outDir = Path.of(args[++i]);
                case "--class-name" -> className = args[++i];
                default -> source = Path.of(args[i]);
            }
        }
        if (source == null) {
            System.err.println("Missing source .jless file");
            System.exit(1);
        }
        Path outPath = compileFile(source, outDir, className);
        System.out.println("Compiled (pure-Java JlessCompiler) " + source + " -> " + outPath + " (" + Files.size(outPath) + " bytes)");
    }
}
