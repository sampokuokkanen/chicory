package com.dylibso.chicory.compiler.internal;

import static com.dylibso.chicory.compiler.internal.CompilerUtil.asmType;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.chunkMethodName;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.chunkMethodType;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.defaultValue;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.emitInvokeStatic;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.emitJvmToLong;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.emitLongToJvm;
import static com.dylibso.chicory.compiler.internal.CompilerUtil.localType;
import static com.dylibso.chicory.compiler.internal.ShadedRefs.CHECK_INTERRUPTION;
import static org.objectweb.asm.Type.INT_TYPE;
import static org.objectweb.asm.Type.LONG_TYPE;
import static org.objectweb.asm.Type.VOID_TYPE;
import static org.objectweb.asm.commons.InstructionAdapter.OBJECT_TYPE;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Label;
import org.objectweb.asm.commons.InstructionAdapter;

/**
 * Generates the code of a function split by {@link FunctionSplitter}: the function itself, which
 * calls its chunks, and each chunk method.
 *
 * <pre>
 * func_N(params..., Memory, Instance)
 *     frame = new long[locals + 1]          // shared locals, plus the return value
 *     frame[l] = default(l)  for non-parameter locals whose default isn't 0 (null refs)
 *     ...instructions before chunk k...
 *   entry0_k: entry = 0                     // the chunk's leading labels
 *   call_k:
 *     frame[l] = l  for non-parameter locals used by both the function and chunk k
 *     exit = func_N$k(params..., memory, instance, frame, entry)
 *     l = frame[l]  for locals written by chunk k and used by the function
 *     checkInterruption()  if one of chunk k's exits jumps backward
 *     switch (exit): EXIT_RETURN -> return frame[locals]; EXIT_FALL_THROUGH -> next;
 *                    exitCode(i) -> goto chunk k's exits[i]
 *   next:
 *     ...instructions after chunk k...
 *   entry_k_i: entry = entryIndex(i); goto call_k   // jumps into the middle of chunk k
 *
 * int func_N$k(params..., Memory, Instance, long[] frame, int entry)
 *     l = frame[l]  for locals used by the chunk
 *     switch (entry): ENTRY_START -> start; entryIndex(i) -> entries[i]
 *   start:
 *     ...the chunk's instructions; jumps to exits[i] go to exit_i, return stores frame[locals]...
 *     exit = EXIT_FALL_THROUGH; goto writeBack
 *   exit_i: exit = exitCode(i); goto writeBack
 *   writeBack:
 *     frame[l] = l  for locals written by the chunk
 *     return exit
 * </pre>
 *
 * Parameters are passed to every chunk as arguments. Locals that only chunks use live in the frame
 * alone, so the function initializes them there.
 */
final class SplitFunctionEmitter {

    // chunk method results
    static final int EXIT_RETURN = -1;
    static final int EXIT_FALL_THROUGH = 0;

    static int exitCode(int exitIndex) {
        return exitIndex + 1;
    }

    // chunk method entry arguments
    static final int ENTRY_START = 0;

    static int entryIndex(int entry) {
        return entry + 1;
    }

    private final Context ctx;
    private final List<CompilerInstruction> instructions;
    private final List<FunctionSplitter.Chunk> chunks;
    private final InstructionAdapter asm;

    SplitFunctionEmitter(Context ctx, FunctionSplitter.SplitPlan plan, InstructionAdapter asm) {
        this.ctx = ctx;
        this.instructions = plan.analysis.instructions();
        this.chunks = plan.chunks;
        this.asm = asm;
    }

    private int paramCount() {
        return ctx.getType().params().size();
    }

    private int localCount() {
        return paramCount() + ctx.getBody().localTypes().size();
    }

    // the frame slot after the locals holds the return value
    private int returnValueIndex() {
        return localCount();
    }

    /** Emits the body of the split function, after its locals are initialized. */
    void emitFunction() {
        emitFrameAllocation();

        Map<Long, Label> labels = Compiler.allocateLabels(instructions);
        // track targets to detect backward jumps
        Set<Long> visitedTargets = new HashSet<>();
        Set<Integer> functionLocals = localsUsedOutsideChunks();
        Label returnFromFrame = new Label();
        Label[] callSites = new Label[chunks.size()];

        // the instructions between chunks, and a call for each chunk
        int pos = 0;
        for (int k = 0; k < chunks.size(); k++) {
            var chunk = chunks.get(k);
            for (; pos < chunk.start; pos++) {
                Compiler.emitInstruction(
                        ctx, instructions.get(pos), labels::get, visitedTargets, asm);
            }
            callSites[k] = new Label();
            emitChunkCall(k, labels, visitedTargets, functionLocals, callSites[k], returnFromFrame);
            pos = chunk.end;
        }
        for (; pos < instructions.size(); pos++) {
            Compiler.emitInstruction(ctx, instructions.get(pos), labels::get, visitedTargets, asm);
        }

        if (chunks.stream().anyMatch(chunk -> chunk.hasReturn)) {
            asm.mark(returnFromFrame);
            emitReturnFromFrame();
        }
        emitEntryTrampolines(labels, callSites);
    }

    private void emitFrameAllocation() {
        asm.iconst(localCount() + 1);
        asm.newarray(LONG_TYPE);
        asm.store(ctx.frameSlot(), OBJECT_TYPE);
        // a new long[] is all zeros: store the other defaults (null references are -1)
        for (int local = paramCount(); local < localCount(); local++) {
            var type = localType(ctx.getType(), ctx.getBody(), local);
            Object value = defaultValue(type);
            if (value instanceof Number && ((Number) value).longValue() != 0) {
                asm.load(ctx.frameSlot(), OBJECT_TYPE);
                asm.iconst(local);
                asm.visitLdcInsn(value);
                emitJvmToLong(asm, type);
                asm.astore(LONG_TYPE);
            }
        }
    }

    // params are always passed to chunks, so they count as used by the function
    private Set<Integer> localsUsedOutsideChunks() {
        Set<Integer> locals = new HashSet<>();
        for (int i = 0; i < paramCount(); i++) {
            locals.add(i);
        }
        int pos = 0;
        for (var chunk : chunks) {
            addLocalsUsed(pos, chunk.start, locals);
            pos = chunk.end;
        }
        addLocalsUsed(pos, instructions.size(), locals);
        return locals;
    }

    private void addLocalsUsed(int start, int end, Set<Integer> locals) {
        for (int pos = start; pos < end; pos++) {
            var ins = instructions.get(pos);
            switch (ins.opcode()) {
                case LOCAL_GET:
                case LOCAL_SET:
                case LOCAL_TEE:
                    locals.add((int) ins.operand(0));
                    break;
                default:
                    break;
            }
        }
    }

    private void emitChunkCall(
            int chunkIndex,
            Map<Long, Label> labels,
            Set<Long> visitedTargets,
            Set<Integer> functionLocals,
            Label callSite,
            Label returnFromFrame) {
        var chunk = chunks.get(chunkIndex);
        var type = ctx.getType();

        for (int pos = chunk.start; pos < chunk.firstNonLabel; pos++) {
            long id = instructions.get(pos).operand(0);
            Label label = labels.get(id);
            if (label != null) {
                asm.mark(label);
                visitedTargets.add(id);
            }
        }
        asm.iconst(ENTRY_START);
        asm.store(ctx.entrySlot(), INT_TYPE);
        asm.mark(callSite);
        // the chunk's interior entries are now behind us: jumps to them are backward jumps
        // that must check for interruption
        visitedTargets.addAll(chunk.entries);

        for (int local : chunk.usedLocals) {
            if (local >= paramCount() && functionLocals.contains(local)) {
                emitLocalToFrame(local);
            }
        }
        for (int i = 0; i < paramCount(); i++) {
            asm.load(ctx.localSlotIndex(i), asmType(type.params().get(i)));
        }
        asm.load(ctx.memorySlot(), OBJECT_TYPE);
        asm.load(ctx.instanceSlot(), OBJECT_TYPE);
        asm.load(ctx.frameSlot(), OBJECT_TYPE);
        asm.load(ctx.entrySlot(), INT_TYPE);
        asm.invokestatic(
                ctx.classNameForFuncGroup(ctx.internalClassName(), ctx.getId()),
                chunkMethodName(ctx.getId(), chunkIndex),
                chunkMethodType(type).toMethodDescriptorString(),
                false);
        for (int local : chunk.writtenLocals) {
            if (functionLocals.contains(local)) {
                emitLocalFromFrame(local);
            }
        }

        // a backward exit may close a loop through the function
        if (chunk.exits.stream().anyMatch(visitedTargets::contains)) {
            emitInvokeStatic(asm, CHECK_INTERRUPTION);
        }
        Label next = new Label();
        Label[] targets = new Label[exitCode(chunk.exits.size() - 1) - EXIT_RETURN + 1];
        targets[EXIT_RETURN - EXIT_RETURN] = chunk.hasReturn ? returnFromFrame : next;
        targets[EXIT_FALL_THROUGH - EXIT_RETURN] = next;
        for (int i = 0; i < chunk.exits.size(); i++) {
            targets[exitCode(i) - EXIT_RETURN] = labels.get(chunk.exits.get(i));
        }
        asm.tableswitch(EXIT_RETURN, exitCode(chunk.exits.size() - 1), next, targets);
        asm.mark(next);
    }

    private void emitEntryTrampolines(Map<Long, Label> labels, Label[] callSites) {
        for (int k = 0; k < chunks.size(); k++) {
            var entries = chunks.get(k).entries;
            for (int i = 0; i < entries.size(); i++) {
                Label label = labels.get(entries.get(i));
                if (label != null) {
                    asm.mark(label);
                    asm.iconst(entryIndex(i));
                    asm.store(ctx.entrySlot(), INT_TYPE);
                    asm.goTo(callSites[k]);
                }
            }
        }
    }

    private void emitReturnFromFrame() {
        var returns = ctx.getType().returns();
        if (returns.isEmpty()) {
            asm.areturn(VOID_TYPE);
            return;
        }
        var type = returns.get(0);
        asm.load(ctx.frameSlot(), OBJECT_TYPE);
        asm.iconst(returnValueIndex());
        asm.aload(LONG_TYPE);
        emitLongToJvm(asm, type);
        asm.areturn(asmType(type));
    }

    /** Emits the body of chunk method func_N$chunkIndex. */
    void emitChunk(int chunkIndex) {
        var chunk = chunks.get(chunkIndex);
        for (int local : chunk.usedLocals) {
            if (local >= paramCount()) {
                emitLocalFromFrame(local);
            }
        }

        Map<Long, Label> internalLabels = new HashMap<>();
        for (int pos = chunk.start; pos < chunk.end; pos++) {
            var ins = instructions.get(pos);
            if (ins.opcode() == CompilerOpCode.LABEL) {
                internalLabels.put(ins.operand(0), new Label());
            }
        }
        Map<Long, Label> exitLabels = new HashMap<>();
        for (long exit : chunk.exits) {
            exitLabels.put(exit, new Label());
        }

        if (!chunk.entries.isEmpty()) {
            Label start = new Label();
            Label[] targets = new Label[entryIndex(chunk.entries.size() - 1) + 1];
            targets[ENTRY_START] = start;
            for (int i = 0; i < chunk.entries.size(); i++) {
                targets[entryIndex(i)] = internalLabels.get(chunk.entries.get(i));
            }
            asm.load(ctx.entrySlot(), INT_TYPE);
            asm.tableswitch(ENTRY_START, targets.length - 1, start, targets);
            asm.mark(start);
        }

        Set<Long> visitedTargets = new HashSet<>();
        for (int pos = chunk.start; pos < chunk.end; pos++) {
            var ins = instructions.get(pos);
            if (ins.opcode() == CompilerOpCode.RETURN) {
                emitReturnThroughFrame();
            } else {
                Compiler.emitInstruction(
                        ctx,
                        ins,
                        id -> internalLabels.getOrDefault(id, exitLabels.get(id)),
                        visitedTargets,
                        asm);
            }
        }

        // every way out stores the exit code (in the entry slot) and shares one write back
        Label writeBack = new Label();
        asm.iconst(EXIT_FALL_THROUGH);
        asm.store(ctx.entrySlot(), INT_TYPE);
        asm.goTo(writeBack);
        for (int i = 0; i < chunk.exits.size(); i++) {
            asm.mark(exitLabels.get(chunk.exits.get(i)));
            asm.iconst(exitCode(i));
            asm.store(ctx.entrySlot(), INT_TYPE);
            asm.goTo(writeBack);
        }
        asm.mark(writeBack);
        for (int local : chunk.writtenLocals) {
            emitLocalToFrame(local);
        }
        asm.load(ctx.entrySlot(), INT_TYPE);
        asm.areturn(INT_TYPE);
    }

    // the function returns: no locals need writing back
    private void emitReturnThroughFrame() {
        var returns = ctx.getType().returns();
        if (!returns.isEmpty()) {
            var type = returns.get(0);
            emitJvmToLong(asm, type);
            asm.store(ctx.tempSlot(), LONG_TYPE);
            asm.load(ctx.frameSlot(), OBJECT_TYPE);
            asm.iconst(returnValueIndex());
            asm.load(ctx.tempSlot(), LONG_TYPE);
            asm.astore(LONG_TYPE);
        }
        asm.iconst(EXIT_RETURN);
        asm.areturn(INT_TYPE);
    }

    private void emitLocalToFrame(int local) {
        var type = localType(ctx.getType(), ctx.getBody(), local);
        asm.load(ctx.frameSlot(), OBJECT_TYPE);
        asm.iconst(local);
        asm.load(ctx.localSlotIndex(local), asmType(type));
        emitJvmToLong(asm, type);
        asm.astore(LONG_TYPE);
    }

    private void emitLocalFromFrame(int local) {
        var type = localType(ctx.getType(), ctx.getBody(), local);
        asm.load(ctx.frameSlot(), OBJECT_TYPE);
        asm.iconst(local);
        asm.aload(LONG_TYPE);
        emitLongToJvm(asm, type);
        asm.store(ctx.localSlotIndex(local), asmType(type));
    }
}
