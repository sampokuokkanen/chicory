package com.dylibso.chicory.compiler.internal;

import static com.dylibso.chicory.compiler.internal.CompilerUtil.hasTooManyParameters;

import com.dylibso.chicory.wasm.types.FunctionBody;
import com.dylibso.chicory.wasm.types.FunctionType;
import com.dylibso.chicory.wasm.types.ValType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Plans how to outline ranges of a huge function's instructions into separate JVM methods, so
 * that HotSpot (which refuses to JIT methods over 8000 bytes of bytecode by default) can compile
 * them.
 *
 * <p>A chunk is a range [start, end) of the flat instruction list such that the wasm operand stack
 * is empty at both ends, no jump enters it except at its leading labels, and every jump leaving it
 * targets a label with an empty operand stack. Locals are passed through a long[] frame.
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

    static final class Chunk {
        final int start;
        final int end;
        // locals the chunk reads or writes, and those it writes
        final TreeSet<Integer> used;
        final TreeSet<Integer> written;
        // external jump targets; exit code i + 1 jumps to exits.get(i)
        final List<Long> exits;
        // labels after the leading ones that are jumped to from outside;
        // entry i + 1 starts at entries.get(i), entry 0 at start
        final List<Long> entries;
        final boolean hasReturn;

        Chunk(
                int start,
                int end,
                TreeSet<Integer> used,
                TreeSet<Integer> written,
                List<Long> exits,
                List<Long> entries,
                boolean hasReturn) {
            this.entries = entries;
            this.start = start;
            this.end = end;
            this.used = used;
            this.written = written;
            this.exits = exits;
            this.hasReturn = hasReturn;
        }
    }

    private FunctionSplitter() {}

    static List<Chunk> plan(
            int funcId,
            FunctionType type,
            FunctionBody body,
            WasmAnalyzer.AnalysisResult analysis,
            boolean moduleHasTailCalls) {
        var ins = analysis.instructions();
        int n = ins.size();
        int[] depthAt = analysis.depthAt();
        if (n <= threshold() || depthAt == null || moduleHasTailCalls) {
            return List.of();
        }
        if (type.returns().size() > 1 || hasTooManyParameters(type)) {
            return List.of();
        }
        // chunk methods add long[] frame and int entry to the parameters
        // (Memory and Instance are already there): stay within the JVM's 255 slots
        int paramSlots = type.params().stream().mapToInt(CompilerUtil::slotCount).sum();
        if (paramSlots + 4 > 255) {
            return List.of();
        }
        for (var t : type.params()) {
            if (!fitsLong(t)) {
                return List.of();
            }
        }
        for (var t : body.localTypes()) {
            if (!fitsLong(t)) {
                return List.of();
            }
        }

        Map<Long, Integer> labelPos = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (ins.get(i).opcode() == CompilerOpCode.LABEL) {
                labelPos.put(ins.get(i).operand(0), i);
            }
        }
        // min/max jump source per label position
        int[] minSrc = new int[n];
        int[] maxSrc = new int[n];
        Arrays.fill(minSrc, Integer.MAX_VALUE);
        Arrays.fill(maxSrc, -1);
        for (int i = 0; i < n; i++) {
            for (long t : ins.get(i).labelTargets()) {
                Integer q = labelPos.get(t);
                if (q == null) {
                    return List.of();
                }
                minSrc[q] = Math.min(minSrc[q], i);
                maxSrc[q] = Math.max(maxSrc[q], i);
            }
        }
        Map<Long, Integer> labelDepth = analysis.labelDepth();

        int budget = budget();
        List<Chunk> chunks = new ArrayList<>();
        int s = 0;
        while (s < n) {
            if (depthAt[s] != 0) {
                s++;
                continue;
            }
            int best = bestEnd(ins, s, n, budget, depthAt, labelPos, labelDepth, minSrc, maxSrc);
            if (best - s >= minChunk()) {
                chunks.add(makeChunk(ins, s, best, labelPos, minSrc, maxSrc));
                s = best;
            } else {
                s++;
            }
        }
        if (debug()) {
            int outlined = chunks.stream().mapToInt(c -> c.end - c.start).sum();
            int entries = chunks.stream().mapToInt(c -> c.entries.size()).sum();
            System.err.printf(
                    "chicory split func_%d: %d instrs, %d chunks (%d extra entries), %d left"
                            + " in parent%n",
                    funcId, n, chunks.size(), entries, n - outlined);
        }
        return chunks;
    }

    private static boolean fitsLong(ValType t) {
        return t.opcode() != ValType.ID.V128;
    }

    private static boolean forbidden(CompilerOpCode op) {
        switch (op) {
            case RETURN_CALL:
            case RETURN_CALL_INDIRECT:
            case RETURN_CALL_REF:
            case TRY_CATCH_BLOCK:
            case TRY_SAVE_STACK:
                return true;
            default:
                return false;
        }
    }

    // Scan forward from s and return the largest valid end <= s + BUDGET (or s if none).
    private static int bestEnd(
            List<CompilerInstruction> ins,
            int s,
            int n,
            int budget,
            int[] depthAt,
            Map<Long, Integer> labelPos,
            Map<Long, Integer> labelDepth,
            int[] minSrc,
            int[] maxSrc) {
        // keep the final instruction (the implicit RETURN) in the parent, so that
        // the parent never falls off the end of its code after a chunk call
        int limit = Math.min(n - 1, s + budget);
        int lead = s;
        while (lead < n && ins.get(lead).opcode() == CompilerOpCode.LABEL) {
            lead++;
        }
        int best = s;
        // e must exceed every internal label's last jump source
        int needEndAfter = -1;
        // e must exceed every forward jump target that can't be an exit
        int needEndAfterTarget = -1;
        for (int i = s; i < limit; i++) {
            var in = ins.get(i);
            if (forbidden(in.opcode())) {
                return best;
            }
            if (in.opcode() == CompilerOpCode.LABEL && i >= lead) {
                Integer d = labelDepth.get(in.operand(0));
                if (d == null || d != 0) {
                    // can't be an entry point: only jumps from inside allowed
                    if (minSrc[i] < s) {
                        return best;
                    }
                    needEndAfter = Math.max(needEndAfter, maxSrc[i]);
                }
            }
            for (long t : in.labelTargets()) {
                int q = labelPos.get(t);
                Integer d = labelDepth.get(t);
                boolean exitOk = d != null && d == 0;
                if (q < s && !exitOk) {
                    return best;
                }
                if (q >= s && !exitOk) {
                    needEndAfterTarget = Math.max(needEndAfterTarget, q);
                }
            }
            int e = i + 1;
            if (depthAt[e] == 0 && e > needEndAfter && e > needEndAfterTarget) {
                best = e;
            }
        }
        return best;
    }

    private static Chunk makeChunk(
            List<CompilerInstruction> ins,
            int s,
            int e,
            Map<Long, Integer> labelPos,
            int[] minSrc,
            int[] maxSrc) {
        var entries = new ArrayList<Long>();
        int lead = s;
        while (lead < e && ins.get(lead).opcode() == CompilerOpCode.LABEL) {
            lead++;
        }
        for (int i = lead; i < e; i++) {
            if (ins.get(i).opcode() == CompilerOpCode.LABEL
                    && (minSrc[i] < s || (maxSrc[i] >= e))) {
                entries.add(ins.get(i).operand(0));
            }
        }
        var used = new TreeSet<Integer>();
        var written = new TreeSet<Integer>();
        var exits = new LinkedHashMap<Long, Boolean>();
        boolean hasReturn = false;
        for (int i = s; i < e; i++) {
            var in = ins.get(i);
            switch (in.opcode()) {
                case LOCAL_GET:
                    used.add((int) in.operand(0));
                    break;
                case LOCAL_SET:
                case LOCAL_TEE:
                    used.add((int) in.operand(0));
                    written.add((int) in.operand(0));
                    break;
                case RETURN:
                    hasReturn = true;
                    break;
                default:
                    break;
            }
            for (long t : in.labelTargets()) {
                int q = labelPos.get(t);
                if (q < s || q >= e) {
                    exits.put(t, true);
                }
            }
        }
        return new Chunk(s, e, used, written, new ArrayList<>(exits.keySet()), entries, hasReturn);
    }
}
