#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/jvm_app/build"
mkdir -p "$BUILD_DIR"

echo "[1/4] Building pure-Java GVM runtime & .jless compiler (gvm.compiler.JlessCompiler)"
java -m jdk.compiler/com.sun.tools.javac.Main \
    -d "$BUILD_DIR" \
    "$ROOT_DIR/gvm/runtime/GvmRuntime.java" \
    "$ROOT_DIR/gvm/compiler/Bytecode.java" \
    "$ROOT_DIR/gvm/compiler/Verifier.java" \
    "$ROOT_DIR/gvm/compiler/Parser.java" \
    "$ROOT_DIR/gvm/compiler/Codegen.java" \
    "$ROOT_DIR/gvm/compiler/JvmClassEmitter.java" \
    "$ROOT_DIR/gvm/compiler/JlessCompiler.java"

echo "[2/4] Compiling jvm_app/RBTree.jless -> $BUILD_DIR/RBTree.class (pure-Java zero-GC compiler)"
java -cp "$BUILD_DIR" gvm.compiler.JlessCompiler "$ROOT_DIR/jvm_app/RBTree.jless" -d "$BUILD_DIR"

echo "[3/4] Compiling regular Java app (GcRBTree.java, Main.java) against RBTree.class"
java -m jdk.compiler/com.sun.tools.javac.Main \
    -d "$BUILD_DIR" \
    -cp "$BUILD_DIR" \
    "$ROOT_DIR/jvm_app/GcRBTree.java" \
    "$ROOT_DIR/jvm_app/Main.java"

echo "[4/4] Running Main on HotSpot JVM"
java "$@" -cp "$BUILD_DIR" Main
