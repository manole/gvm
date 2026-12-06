package gvm.runtime;

/**
 * Marker interface implemented by GVM-compiled .jless classes that expose an
 * auto-managed instance API (factory `create(...)` + instance methods).
 *
 * Used by {@code gvm.compiler.GvmScopeOptimizer} to identify zero-GC collection
 * allocations in regular Java bytecode for automatic escape analysis, scalar
 * replacement, and pooled arena scope injection.
 */
public interface GvmManaged {
}
