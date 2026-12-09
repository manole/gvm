#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SAMPLE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="$SAMPLE_DIR/build"
COMPILER_OUT="$BUILD_DIR/compiler"
CLASSES_OUT="$BUILD_DIR/classes"

rm -rf "$BUILD_DIR"
mkdir -p "$COMPILER_OUT" "$CLASSES_OUT"

echo "[1/4] Building GvmRuntime + pure-Java JlessCompiler"
java -m jdk.compiler/com.sun.tools.javac.Main -d "$COMPILER_OUT" \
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

cp -r "$COMPILER_OUT/gvm" "$CLASSES_OUT/"

echo "[2/4] Compiling SciMark 2.0 .jless kernel (JLSciMark.jless)"
java -cp "$COMPILER_OUT" gvm.compiler.JlessCompiler \
  "$SAMPLE_DIR/src/main/jless" \
  -d "$CLASSES_OUT"

echo "[3/4] Compiling SciMarkRunner.java against compiled .jless classes"
java -m jdk.compiler/com.sun.tools.javac.Main \
  -cp "$CLASSES_OUT" \
  -d "$CLASSES_OUT" \
  "$SAMPLE_DIR/src/main/java/com/example/scimark/SciMarkRunner.java"

echo "[4/4] Running NIST SciMark 2.0 / SPECjvm2008 scimark.* on HotSpot JVM"
java -Xmx256m "$@" -cp "$CLASSES_OUT" com.example.scimark.SciMarkRunner
