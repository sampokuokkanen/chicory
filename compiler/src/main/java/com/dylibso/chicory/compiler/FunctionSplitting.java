package com.dylibso.chicory.compiler;

import java.util.Objects;

/**
 * Options for splitting huge WASM functions into several JVM methods.
 *
 * <p>The compiler turns each WASM function into one JVM method. HotSpot never JIT-compiles a
 * method over 8000 bytes of bytecode (unless run with {@code -XX:-DontCompileHugeMethods}), so a
 * huge WASM function, like a parser's main loop, stays in the JVM's bytecode interpreter. With
 * splitting enabled, the compiler moves parts of such functions into separate "chunk" methods
 * that are small enough to be JIT-compiled.
 *
 * <p>Splitting is disabled by default:
 *
 * <pre>
 * MachineFactoryCompiler.builder(module)
 *         .withFunctionSplitting(FunctionSplitting.enabled())
 *         .compile();
 * </pre>
 *
 * <p>Sizes are bytes of JVM bytecode. The size settings ({@link #withThreshold}, {@link
 * #withBudget}, {@link #withMinChunk}) are experimental.
 */
public final class FunctionSplitting {

    private static final FunctionSplitting DISABLED = new FunctionSplitting(false, 0, 0, 0);
    private static final FunctionSplitting ENABLED = new FunctionSplitting(true, 8000, 4000, 400);

    private final boolean enabled;
    private final int threshold;
    private final int budget;
    private final int minChunk;

    private FunctionSplitting(boolean enabled, int threshold, int budget, int minChunk) {
        this.enabled = enabled;
        this.threshold = threshold;
        this.budget = budget;
        this.minChunk = minChunk;
    }

    /** No splitting: every WASM function becomes a single JVM method. This is the default. */
    public static FunctionSplitting disabled() {
        return DISABLED;
    }

    /** Splitting with the default sizes. */
    public static FunctionSplitting enabled() {
        return ENABLED;
    }

    /**
     * Only functions with more bytecode than this are split (default 8000, HotSpot's limit for
     * JIT-compiling a method). Experimental.
     */
    public FunctionSplitting withThreshold(int threshold) {
        requirePositive("threshold", threshold);
        return tuned(threshold, budget, minChunk);
    }

    /**
     * The maximum bytecode size of the instructions moved into a chunk (default 4000), leaving room
     * for the chunk's own code that passes locals in and out. Experimental.
     */
    public FunctionSplitting withBudget(int budget) {
        requirePositive("budget", budget);
        return tuned(threshold, budget, minChunk);
    }

    /**
     * The minimum bytecode size worth moving into a chunk (default 400). Experimental.
     */
    public FunctionSplitting withMinChunk(int minChunk) {
        requirePositive("minChunk", minChunk);
        return tuned(threshold, budget, minChunk);
    }

    private FunctionSplitting tuned(int threshold, int budget, int minChunk) {
        if (!enabled) {
            throw new IllegalStateException(
                    "function splitting is disabled: start from FunctionSplitting.enabled()");
        }
        return new FunctionSplitting(true, threshold, budget, minChunk);
    }

    /**
     * Checks that the settings can produce chunks (the minimum chunk fits in the budget). The
     * compiler builders call this, so that the settings can be given in any order.
     *
     * @throws IllegalArgumentException if they can't
     */
    public FunctionSplitting validate() {
        if (enabled && minChunk > budget) {
            throw new IllegalArgumentException(
                    "minChunk (" + minChunk + ") is larger than budget (" + budget + ")");
        }
        return this;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int threshold() {
        return threshold;
    }

    public int budget() {
        return budget;
    }

    public int minChunk() {
        return minChunk;
    }

    private static void requirePositive(String name, int value) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive: " + value);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof FunctionSplitting)) {
            return false;
        }
        var other = (FunctionSplitting) o;
        return enabled == other.enabled
                && threshold == other.threshold
                && budget == other.budget
                && minChunk == other.minChunk;
    }

    @Override
    public int hashCode() {
        return Objects.hash(enabled, threshold, budget, minChunk);
    }

    @Override
    public String toString() {
        if (!enabled) {
            return "FunctionSplitting[disabled]";
        }
        return "FunctionSplitting[threshold="
                + threshold
                + ", budget="
                + budget
                + ", minChunk="
                + minChunk
                + "]";
    }
}
