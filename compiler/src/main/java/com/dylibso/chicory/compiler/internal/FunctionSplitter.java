package com.dylibso.chicory.compiler.internal;

import static com.dylibso.chicory.compiler.internal.CompilerUtil.hasTooManyParameters;

import com.dylibso.chicory.wasm.types.FunctionBody;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.ValType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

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
 */
final class FunctionSplitter {

    // Read on every plan() so that tests can change them; to become Compiler.Builder options.
    private static int threshold() {
        return Integer.getInteger("chicory.split.threshold", 2500);
    }

    private static int budget() {
        return Integer.getInteger("chicory.split.budget", 1500);
    }

    private static int minChunk() {
        return Integer.getInteger("chicory.split.min", 100);
    }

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
        // wasm locals the chunk reads or writes, and those it writes
        final TreeSet<Integer> usedLocals;
        final TreeSet<Integer> writtenLocals;
        final boolean hasReturn;

        Chunk(
                int start,
                int end,
                int firstNonLabel,
                List<Long> entries,
                List<Long> exits,
                TreeSet<Integer> usedLocals,
                TreeSet<Integer> writtenLocals,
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
            int funcId,
            FunctionType type,
            FunctionBody body,
            WasmAnalyzer.AnalysisResult analysis,
            boolean moduleHasTailCalls) {
        List<Chunk> chunks = List.of();
        if (canSplit(type, body, analysis, moduleHasTailCalls)) {
            chunks = new Planner(analysis, budget(), minChunk()).chunks();
        }
        if (debug() && !chunks.isEmpty()) {
            int size = analysis.instructions().size();
            int outlined = chunks.stream().mapToInt(c -> c.end - c.start).sum();
            int entries = chunks.stream().mapToInt(c -> c.entries.size()).sum();
            System.err.printf(
                    "chicory split func_%d: %d instructions, %d chunks (%d interior entries),"
                            + " %d left in the function%n",
                    funcId, size, chunks.size(), entries, size - outlined);
        }
        return new SplitPlan(analysis, chunks);
    }

    private static boolean canSplit(
            FunctionType type,
            FunctionBody body,
            WasmAnalyzer.AnalysisResult analysis,
            boolean moduleHasTailCalls) {
        if (analysis.instructions().size() <= threshold()
                || analysis.depthAt() == null
                || moduleHasTailCalls) {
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
        private final int budget;
        private final int minChunk;
        // position of each label
        private final Map<Long, Integer> labelPosition = new HashMap<>();
        // positions of the first and last jump to the label at each position
        private final int[] firstJumpFrom;
        private final int[] lastJumpFrom;
        private boolean jumpsToMissingLabel;

        Planner(WasmAnalyzer.AnalysisResult analysis, int budget, int minChunk) {
            this.instructions = analysis.instructions();
            this.size = instructions.size();
            this.depthAt = analysis.depthAt();
            this.labelDepth = analysis.labelDepth();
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
                if (end > start && end - start >= minChunk) {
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
            int limit = Math.min(size - 1, start + budget);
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
