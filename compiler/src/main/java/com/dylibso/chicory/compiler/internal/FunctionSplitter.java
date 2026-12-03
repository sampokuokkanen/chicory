package com.dylibso.chicory.compiler.internal;

import static com.dylibso.chicory.compiler.internal.CompilerUtil.hasTooManyParameters;

import com.dylibso.chicory.compiler.FunctionSplitting;
import com.dylibso.chicory.wasm.types.FunctionBody;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.ValType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Plans how to outline ranges of a huge function's instructions into separate JVM methods
 * ("chunks"), so that HotSpot, which by default never JIT-compiles a method over 8000 bytes of
 * bytecode, can compile them. {@link SplitFunctionEmitter} generates the code.
 *
 * <p>A chunk is a range [start, end) of the function's compiler instructions where:
 *
 * <ul>
 *   <li>the wasm operand stack is empty at start and at end,
 *   <li>jumps from outside only target labels with an empty operand stack (the chunk's entries),
 *   <li>jumps to outside only target labels with an empty operand stack (the chunk's exits),
 *   <li>there are no tail calls or exception handling instructions.
 * </ul>
 *
 * Chunks are chosen greedily from the start of the function, each as large as the budget allows.
 * Sizes are bytecode bytes, the maximum each instruction takes when the function is compiled
 * unsplit.
 */
final class FunctionSplitter {

    // diagnostics: print how functions are split
    private static boolean debug() {
        return Boolean.getBoolean("chicory.split.debug");
    }

    /** The analysis of a function and the chunks to outline from it (none if not split). */
    static final class SplitPlan {
        final WasmAnalyzer.AnalysisResult analysis;
        final List<Chunk> chunks;

        SplitPlan(WasmAnalyzer.AnalysisResult analysis, List<Chunk> chunks) {
            this.analysis = analysis;
            this.chunks = chunks;
        }

        boolean isSplit() {
            return !chunks.isEmpty();
        }
    }

    /** A range of instructions outlined into its own method. */
    static final class Chunk {
        final int start;
        final int end;
        // the labels at [start, firstNonLabel) are where the chunk is normally entered
        final int firstNonLabel;
        // labels after the leading ones that are jumped to from outside the chunk
        final List<Long> entries;
        // labels outside the chunk that it jumps to
        final List<Long> exits;
        // wasm locals the chunk reads or writes, and those it writes (sorted, so that the
        // generated code doesn't depend on hash order)
        final Set<Integer> usedLocals;
        final Set<Integer> writtenLocals;
        final boolean hasReturn;

        Chunk(
                int start,
                int end,
                int firstNonLabel,
                List<Long> entries,
                List<Long> exits,
                Set<Integer> usedLocals,
                Set<Integer> writtenLocals,
                boolean hasReturn) {
            this.start = start;
            this.end = end;
            this.firstNonLabel = firstNonLabel;
            this.entries = entries;
            this.exits = exits;
            this.usedLocals = usedLocals;
            this.writtenLocals = writtenLocals;
            this.hasReturn = hasReturn;
        }
    }

    private FunctionSplitter() {}

    static SplitPlan plan(
            FunctionSplitting options,
            int funcId,
            FunctionType type,
            FunctionBody body,
            WasmAnalyzer.AnalysisResult analysis,
            boolean moduleHasTailCalls,
            Supplier<int[]> instructionSizes) {
        if (!canSplit(options, type, body, analysis, moduleHasTailCalls)) {
            return new SplitPlan(analysis, List.of());
        }
        // measured only now: it costs another emission of the function
        int[] offsets = offsets(instructionSizes.get());
        int size = offsets[offsets.length - 1];
        if (size <= options.threshold()) {
            return new SplitPlan(analysis, List.of());
        }
        var chunks = new Planner(analysis, offsets, options.budget(), options.minChunk()).chunks();
        if (debug() && !chunks.isEmpty()) {
            int outlined = chunks.stream().mapToInt(c -> offsets[c.end] - offsets[c.start]).sum();
            int largest =
                    chunks.stream()
                            .mapToInt(c -> offsets[c.end] - offsets[c.start])
                            .max()
                            .getAsInt();
            int entries = chunks.stream().mapToInt(c -> c.entries.size()).sum();
            System.err.printf(
                    "chicory split func_%d: %d bytes, %d chunks (largest %d bytes, %d interior"
                            + " entries), %d bytes left in the function%n",
                    funcId, size, chunks.size(), largest, entries, size - outlined);
        }
        return new SplitPlan(analysis, chunks);
    }

    // offsets[pos] is the size of the instructions before pos; the last one is the total size
    private static int[] offsets(int[] sizes) {
        int[] offsets = new int[sizes.length + 1];
        for (int pos = 0; pos < sizes.length; pos++) {
            offsets[pos + 1] = offsets[pos] + sizes[pos];
        }
        return offsets;
    }

    private static boolean canSplit(
            FunctionSplitting options,
            FunctionType type,
            FunctionBody body,
            WasmAnalyzer.AnalysisResult analysis,
            boolean moduleHasTailCalls) {
        if (!options.isEnabled() || analysis.depthAt() == null || moduleHasTailCalls) {
            return false;
        }
        // the return value is passed back through the long[] frame
        if (type.returns().size() > 1 || hasTooManyParameters(type)) {
            return false;
        }
        // chunk methods add long[] frame and int entry to the parameters
        // (Memory and Instance are already there): stay within the JVM's 255 slots
        int paramSlots = type.params().stream().mapToInt(CompilerUtil::slotCount).sum();
        if (paramSlots + 4 > 255) {
            return false;
        }
        // locals are shared through the long[] frame
        return type.params().stream().allMatch(FunctionSplitter::fitsInLong)
                && body.localTypes().stream().allMatch(FunctionSplitter::fitsInLong);
    }

    private static boolean fitsInLong(ValType type) {
        return type.opcode() != ValType.ID.V128;
    }

    private static boolean canBeInChunk(CompilerOpCode opcode) {
        switch (opcode) {
            case RETURN_CALL:
            case RETURN_CALL_INDIRECT:
            case RETURN_CALL_REF:
            case TRY_CATCH_BLOCK:
            case TRY_SAVE_STACK:
                return false;
            default:
                return true;
        }
    }

    private static final class Planner {
        private final List<CompilerInstruction> instructions;
        private final int size;
        private final int[] depthAt;
        private final Map<Long, Integer> labelDepth;
        // bytecode offset of each instruction, see offsets()
        private final int[] offsets;
        private final int budget;
        private final int minChunk;
        // position of each label
        private final Map<Long, Integer> labelPosition = new HashMap<>();
        // positions of the first and last jump to the label at each position
        private final int[] firstJumpFrom;
        private final int[] lastJumpFrom;
        private boolean jumpsToMissingLabel;

        Planner(WasmAnalyzer.AnalysisResult analysis, int[] offsets, int budget, int minChunk) {
            this.instructions = analysis.instructions();
            this.size = instructions.size();
            this.depthAt = analysis.depthAt();
            this.labelDepth = analysis.labelDepth();
            this.offsets = offsets;
            this.budget = budget;
            this.minChunk = minChunk;

            for (int pos = 0; pos < size; pos++) {
                if (isLabel(pos)) {
                    labelPosition.put(instructions.get(pos).operand(0), pos);
                }
            }
            firstJumpFrom = new int[size];
            lastJumpFrom = new int[size];
            Arrays.fill(firstJumpFrom, Integer.MAX_VALUE);
            Arrays.fill(lastJumpFrom, -1);
            for (int pos = 0; pos < size; pos++) {
                for (long label : instructions.get(pos).labelTargets()) {
                    Integer target = labelPosition.get(label);
                    if (target == null) {
                        jumpsToMissingLabel = true;
                        continue;
                    }
                    firstJumpFrom[target] = Math.min(firstJumpFrom[target], pos);
                    lastJumpFrom[target] = Math.max(lastJumpFrom[target], pos);
                }
            }
        }

        List<Chunk> chunks() {
            if (jumpsToMissingLabel) {
                return List.of();
            }
            List<Chunk> chunks = new ArrayList<>();
            int start = 0;
            while (start < size) {
                int end = depthAt[start] == 0 ? largestChunkEnd(start) : start;
                // minChunk is positive, so this also rules out a chunk of only labels
                if (offsets[end] - offsets[start] >= minChunk) {
                    chunks.add(chunk(start, end));
                    start = end;
                } else {
                    start++;
                }
            }
            return chunks;
        }

        private boolean isLabel(int pos) {
            return instructions.get(pos).opcode() == CompilerOpCode.LABEL;
        }

        private int firstNonLabel(int start, int limit) {
            int pos = start;
            while (pos < limit && isLabel(pos)) {
                pos++;
            }
            return pos;
        }

        // whether the label can be jumped to from outside a chunk, as an entry or an exit
        private boolean hasEmptyStack(long label) {
            Integer depth = labelDepth.get(label);
            return depth != null && depth == 0;
        }

        /** The largest valid end of a chunk starting at start, or start if there is none. */
        private int largestChunkEnd(int start) {
            // keep the final instruction (the implicit RETURN) in the function, so that it
            // never falls off the end of its code after a chunk call
            int limit = lastWithin(start, size - 1, offsets[start] + budget);
            int firstNonLabel = firstNonLabel(start, size);
            int largestEnd = start;
            // the end must be past every jump to a label that can't be an entry
            int pastJumpsToInterior = -1;
            // the end must be past every label jumped to that can't be an exit
            int pastNonExitTargets = -1;
            for (int pos = start; pos < limit; pos++) {
                var ins = instructions.get(pos);
                if (!canBeInChunk(ins.opcode())) {
                    return largestEnd;
                }
                if (pos >= firstNonLabel && isLabel(pos) && !hasEmptyStack(ins.operand(0))) {
                    if (firstJumpFrom[pos] < start) {
                        // jumped to from before the chunk: the chunk must end before it
                        return largestEnd;
                    }
                    pastJumpsToInterior = Math.max(pastJumpsToInterior, lastJumpFrom[pos]);
                }
                for (long label : ins.labelTargets()) {
                    if (!hasEmptyStack(label)) {
                        int target = labelPosition.get(label);
                        if (target < start) {
                            return largestEnd;
                        }
                        pastNonExitTargets = Math.max(pastNonExitTargets, target);
                    }
                }
                int end = pos + 1;
                if (depthAt[end] == 0 && end > pastJumpsToInterior && end > pastNonExitTargets) {
                    largestEnd = end;
                }
            }
            return largestEnd;
        }

        // the last position in [from, to] whose offset is at most maxOffset (offsets ascend)
        private int lastWithin(int from, int to, int maxOffset) {
            int low = from;
            int high = to;
            while (low < high) {
                int mid = (low + high + 1) >>> 1;
                if (offsets[mid] <= maxOffset) {
                    low = mid;
                } else {
                    high = mid - 1;
                }
            }
            return low;
        }

        private Chunk chunk(int start, int end) {
            int firstNonLabel = firstNonLabel(start, end);
            var entries = new ArrayList<Long>();
            for (int pos = firstNonLabel; pos < end; pos++) {
                if (isLabel(pos) && (firstJumpFrom[pos] < start || lastJumpFrom[pos] >= end)) {
                    entries.add(instructions.get(pos).operand(0));
                }
            }
            var exits = new LinkedHashSet<Long>();
            var usedLocals = new TreeSet<Integer>();
            var writtenLocals = new TreeSet<Integer>();
            boolean hasReturn = false;
            for (int pos = start; pos < end; pos++) {
                var ins = instructions.get(pos);
                switch (ins.opcode()) {
                    case LOCAL_GET:
                        usedLocals.add((int) ins.operand(0));
                        break;
                    case LOCAL_SET:
                    case LOCAL_TEE:
                        usedLocals.add((int) ins.operand(0));
                        writtenLocals.add((int) ins.operand(0));
                        break;
                    case RETURN:
                        hasReturn = true;
                        break;
                    default:
                        break;
                }
                for (long label : ins.labelTargets()) {
                    int target = labelPosition.get(label);
                    if (target < start || target >= end) {
                        exits.add(label);
                    }
                }
            }
            return new Chunk(
                    start,
                    end,
                    firstNonLabel,
                    entries,
                    new ArrayList<>(exits),
                    usedLocals,
                    writtenLocals,
                    hasReturn);
        }
    }
}
