package gvm.runtime;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Compile/optimize-time strict zero-GC contract for regular Java methods or classes calling
 * `.jless` {@link GvmManaged} data structures.
 *
 * When a method (or its enclosing class) is annotated with {@code @ZeroGc},
 * {@code gvm.compiler.GvmScopeOptimizer} verifies that EVERY {@code GvmManaged} allocation
 * inside it is proven non-escaping and scalar-replaced onto a pooled zero-GC arena (0 B JVM heap).
 * If any managed collection escapes (e.g. returned, stored into a field/array, or passed to a
 * non-borrowing method), the optimizer fails the build with a diagnostic explaining why.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.TYPE})
public @interface ZeroGc {
}
