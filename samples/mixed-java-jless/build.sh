#!/usr/bin/env bash
set -euo pipefail

SAMPLE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SAMPLE_DIR/../.." && pwd)"
BUILD_DIR="$SAMPLE_DIR/build"
COMPILER_OUT="$BUILD_DIR/compiler"
CLASSES_OUT="$BUILD_DIR/classes"
STUBS_OUT="$BUILD_DIR/generated-stubs"

rm -rf "$BUILD_DIR"
mkdir -p "$COMPILER_OUT" "$CLASSES_OUT" "$STUBS_OUT"

echo "[1/5] Building GvmRuntime + GvmArena + pure-Java JlessCompiler + GvmScopeOptimizer"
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

# Copy runtime classes into app output classes (just like a runtime dependency)
mkdir -p "$CLASSES_OUT/gvm/runtime"
cp "$COMPILER_OUT/gvm/runtime/"*.class "$CLASSES_OUT/gvm/runtime/"

echo "[2/5] Compiling src/main/jless/**/*.jless -> build/classes (+ IDE Java stubs)"
java -cp "$COMPILER_OUT" gvm.compiler.JlessCompiler \
    "$SAMPLE_DIR/src/main/jless" \
    -d "$CLASSES_OUT" \
    --emit-stubs "$STUBS_OUT"

echo "[3/5] Compiling src/main/java/**/*.java against compiled .jless classes"
JAVA_FILES=$(find "$SAMPLE_DIR/src/main/java" -name '*.java')
java -m jdk.compiler/com.sun.tools.javac.Main \
    -d "$CLASSES_OUT" \
    -cp "$CLASSES_OUT" \
    $JAVA_FILES

echo "[4/5] Running GvmScopeOptimizer (automatic escape analysis & zero-GC scope injection)"
java -cp "$COMPILER_OUT" gvm.compiler.GvmScopeOptimizer "$CLASSES_OUT"

echo "[5/5] Running com.example.app.App on HotSpot JVM"
java "$@" -cp "$CLASSES_OUT" com.example.app.App
