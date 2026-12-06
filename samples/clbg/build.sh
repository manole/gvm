#!/usr/bin/env bash
set -euo pipefail

SAMPLE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SAMPLE_DIR/../.." && pwd)"
BUILD_DIR="$SAMPLE_DIR/build"
COMPILER_OUT="$BUILD_DIR/compiler"
CLASSES_OUT="$BUILD_DIR/classes"

rm -rf "$BUILD_DIR"
mkdir -p "$COMPILER_OUT" "$CLASSES_OUT"

echo "[1/4] Building GvmRuntime + pure-Java JlessCompiler + GvmScopeOptimizer"
java -m jdk.compiler/com.sun.tools.javac.Main \
    -d "$COMPILER_OUT" \
    "$ROOT_DIR/gvm/runtime/GvmManaged.java" \
    "$ROOT_DIR/gvm/runtime/ZeroGc.java" \
    "$ROOT_DIR/gvm/runtime/GvmRuntime.java" \
    "$ROOT_DIR/gvm/runtime/GvmArena.java" \
    "$ROOT_DIR/gvm/compiler/Bytecode.java" \
    "$ROOT_DIR/gvm/compiler/Verifier.java" \
    "$ROOT_DIR/gvm/compiler/Parser.java" \
    "$ROOT_DIR/gvm/compiler/Monomorphizer.java" \
    "$ROOT_DIR/gvm/compiler/Codegen.java" \
    "$ROOT_DIR/gvm/compiler/JvmClassEmitter.java" \
    "$ROOT_DIR/gvm/compiler/JlessCompiler.java" \
    "$ROOT_DIR/gvm/compiler/GvmScopeOptimizer.java"

mkdir -p "$CLASSES_OUT/gvm/runtime"
cp "$COMPILER_OUT/gvm/runtime/"*.class "$CLASSES_OUT/gvm/runtime/"

echo "[2/4] Compiling CLBG .jless kernels (JLBinaryTrees.jless, JLNBody.jless)"
java -cp "$COMPILER_OUT" gvm.compiler.JlessCompiler \
    "$SAMPLE_DIR/src/main/jless" \
    -d "$CLASSES_OUT"

echo "[3/4] Compiling ClbgRunner.java against compiled .jless classes"
java -m jdk.compiler/com.sun.tools.javac.Main \
    -d "$CLASSES_OUT" \
    -cp "$CLASSES_OUT" \
    "$SAMPLE_DIR/src/main/java/com/example/clbg/ClbgRunner.java"

echo "[4/4] Running CLBG benchmarks on HotSpot JVM"
if [ "$#" -gt 0 ]; then
    java "$@" -cp "$CLASSES_OUT" com.example.clbg.ClbgRunner
else
    echo ""
    echo ">>> Run A: G1GC (-XX:+UseG1GC -Xmx128m)"
    java -XX:+UseG1GC -Xmx128m -cp "$CLASSES_OUT" com.example.clbg.ClbgRunner 16 5000000
    echo ""
    echo ">>> Run B: ZGC (-XX:+UseZGC -Xmx128m)"
    java -XX:+UseZGC -Xmx128m -cp "$CLASSES_OUT" com.example.clbg.ClbgRunner 16 5000000
fi
