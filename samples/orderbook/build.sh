#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SAMPLE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD_DIR="$SAMPLE_DIR/build"
COMPILER_OUT="$BUILD_DIR/compiler"
CLASSES_OUT="$BUILD_DIR/classes"

rm -rf "$BUILD_DIR"
mkdir -p "$COMPILER_OUT" "$CLASSES_OUT"

echo "[1/5] Building GvmRuntime + pure-Java JlessCompiler + GvmScopeOptimizer"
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

echo "[2/5] Compiling JLLimitOrderBook.jless"
java -cp "$COMPILER_OUT" gvm.compiler.JlessCompiler \
  "$SAMPLE_DIR/src/main/jless" \
  -d "$CLASSES_OUT"

echo "[3/5] Compiling OrderBookRunner.java against compiled .jless class"
java -m jdk.compiler/com.sun.tools.javac.Main \
  -cp "$CLASSES_OUT" \
  -d "$CLASSES_OUT" \
  "$SAMPLE_DIR/src/main/java/com/example/orderbook/OrderBookRunner.java"

echo "[4/5] Running GvmScopeOptimizer (@ZeroGc verification + pooled arena scalar replacement)"
java -cp "$COMPILER_OUT" gvm.compiler.GvmScopeOptimizer "$CLASSES_OUT"

echo "[5/5] Running L3 Limit Order Book benchmarks on HotSpot JVM"
if [ "$#" -gt 0 ]; then
  java "$@" -cp "$CLASSES_OUT" com.example.orderbook.OrderBookRunner
else
  echo ""
  echo ">>> Run A: G1GC (-XX:+UseG1GC -Xmx128m)"
  java -XX:+UseG1GC -Xmx128m -cp "$CLASSES_OUT" com.example.orderbook.OrderBookRunner
  echo ""
  echo ">>> Run B: ZGC (-XX:+UseZGC -Xmx128m)"
  java -XX:+UseZGC -Xmx128m -cp "$CLASSES_OUT" com.example.orderbook.OrderBookRunner
fi
