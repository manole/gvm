plugins {
    application
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

application {
    mainClass.set("com.example.app.App")
}

val repoRoot = rootDir.parentFile.parentFile
val compilerClassesDir = layout.buildDirectory.dir("jless-compiler")
val jlessClassesDir = layout.buildDirectory.dir("classes/jless")
val jlessStubsDir = layout.buildDirectory.dir("generated/sources/jless-stubs")

// 1. Compile GvmRuntime + pure-Java JlessCompiler from the parent GVM repo
val buildJlessCompiler by tasks.registering(JavaCompile::class) {
    source = fileTree(File(repoRoot, "gvm")) {
        include("runtime/*.java", "compiler/*.java")
    }
    classpath = files()
    destinationDirectory.set(compilerClassesDir)
}

// 2. Compile all src/main/jless/**/*.jless files -> build/classes/jless + IDE .java stubs
val compileJless by tasks.registering(JavaExec::class) {
    dependsOn(buildJlessCompiler)
    val jlessSrcDir = file("src/main/jless")
    inputs.dir(jlessSrcDir)
    outputs.dir(jlessClassesDir)
    outputs.dir(jlessStubsDir)

    classpath = files(compilerClassesDir)
    mainClass.set("gvm.compiler.JlessCompiler")
    args(
        jlessSrcDir.absolutePath,
        "-d", jlessClassesDir.get().asFile.absolutePath,
        "--emit-stubs", jlessStubsDir.get().asFile.absolutePath
    )
}

// 3. Wire compileJless before compileJava & run GvmScopeOptimizer right after compileJava
val optimizeGvmScopes by tasks.registering(JavaExec::class) {
    dependsOn(tasks.compileJava)
    classpath = files(compilerClassesDir)
    mainClass.set("gvm.compiler.GvmScopeOptimizer")
    args(
        tasks.compileJava.get().destinationDirectory.get().asFile.absolutePath,
        jlessClassesDir.get().asFile.absolutePath
    )
}

tasks.compileJava {
    dependsOn(compileJless)
    classpath += files(jlessClassesDir, compilerClassesDir)
    finalizedBy(optimizeGvmScopes)
}

tasks.named("classes") {
    dependsOn(optimizeGvmScopes)
}

dependencies {
    runtimeOnly(files(jlessClassesDir, compilerClassesDir))
}

tasks.jar {
    from(jlessClassesDir)
    from(compilerClassesDir) {
        include("gvm/runtime/**")
    }
}
