package com.dylibso.chicory.testing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dylibso.chicory.compiler.FunctionSplitting;
import com.dylibso.chicory.compiler.InterpreterFallback;
import com.dylibso.chicory.compiler.MachineFactoryCompiler;
import com.dylibso.chicory.compiler.internal.Compiler;
import com.dylibso.chicory.compiler.internal.CompilerResult;
import com.dylibso.chicory.runtime.Instance;
import com.dylibso.chicory.wabt.Wat2Wasm;
import com.dylibso.chicory.wasm.ChicoryException;
import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Splits small functions with tiny limits, and compares them with the interpreter. */
public class SplitFunctionTest {

    private static final FunctionSplitting FORCED = TestModule.FORCED_SPLITTING;

    private static String pad(int n) {
        var sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("i32.const ").append(i).append(" local.set $z\n");
        }
        return sb.toString();
    }

    private static final String MODULE =
            "(module\n"
                    + "(global $g (mut i32) (i32.const 0))\n"
                    + "(func (export \"g\") (result i32) global.get $g)\n"
                    // locals of every scalar type, a parameter written inside a chunk
                    + "(func (export \"mix\") (param $p i32) (param $f f32) (param $d f64)"
                    + " (result f64)\n"
                    + "(local $r funcref) (local $x i32) (local $y f32) (local $h f64)"
                    + " (local $z i32)\n"
                    + pad(20)
                    + "local.get $r ref.is_null local.set $x\n"
                    + pad(20)
                    + "local.get $f local.set $y\n"
                    + pad(20)
                    + "local.get $p i32.const 1 i32.add local.set $p\n"
                    + pad(20)
                    + "local.get $d f64.const 1 f64.add local.set $h\n"
                    + pad(20)
                    + "local.get $y f64.promote_f32 local.get $h f64.add"
                    + " local.get $p f64.convert_i32_s f64.add"
                    + " local.get $x f64.convert_i32_s f64.add)\n"
                    // f32 bits must survive the long[] frame unchanged
                    + "(func (export \"bits\") (param $f f32) (result i32) (local $y f32)"
                    + " (local $z i32)\n"
                    + pad(20)
                    + "local.get $f local.set $y\n"
                    + pad(20)
                    + "local.get $y i32.reinterpret_f32)\n"
                    // br_table into case blocks, exits out of chunks, return from a chunk
                    + "(func (export \"flow\") (param $n i32) (result i32) (local $acc i32)"
                    + " (local $i i32) (local $z i32)\n"
                    + "(block $done (loop $top\n"
                    + "local.get $i local.get $n i32.ge_u br_if $done\n"
                    + "(block $end (block $k2 (block $k1 (block $k0\n"
                    + "local.get $i i32.const 3 i32.rem_u br_table $k0 $k1 $k2)\n"
                    + pad(15)
                    + "local.get $acc i32.const 1 i32.add local.set $acc br $end)\n"
                    + pad(15)
                    + "local.get $acc i32.const 10 i32.add local.set $acc br $end)\n"
                    + pad(15)
                    + "local.get $acc i32.const 100 i32.add local.set $acc\n"
                    + "local.get $acc i32.const 3000 i32.gt_u if local.get $acc"
                    + " i32.const 7 i32.mul return end)\n"
                    + pad(15)
                    + "local.get $i i32.const 1 i32.add local.set $i br $top))\n"
                    + "local.get $acc)\n"
                    // return without a value from a chunk
                    + "(func (export \"vret\") (param $n i32) (local $z i32)\n"
                    + pad(20)
                    + "local.get $n i32.eqz if return end\n"
                    + pad(20)
                    + "local.get $n global.set $g)\n"
                    + ")";

    private static WasmModule module(String wat) {
        return Parser.parse(Wat2Wasm.parse(wat));
    }

    private static Instance compiled(WasmModule module, FunctionSplitting splitting) {
        return Instance.builder(module)
                .withMachineFactory(
                        MachineFactoryCompiler.builder(module)
                                .withFunctionSplitting(splitting)
                                .compile())
                .build();
    }

    private static Instance interpreted(WasmModule module) {
        return Instance.builder(module).build();
    }

    /** Chunk methods of one split function. */
    private static final class Chunks {
        int count;
        // chunks entered through the entry dispatch (labels jumped to from outside)
        int withEntries;
    }

    private static CompilerResult compile(WasmModule module, FunctionSplitting splitting) {
        return Compiler.builder(module)
                .withInterpreterFallback(InterpreterFallback.FAIL)
                .withFunctionSplitting(splitting)
                .build()
                .compile();
    }

    /** Chunk methods func_N$k by function index N. */
    private static Map<Integer, Chunks> chunks(CompilerResult result) {
        Map<Integer, Chunks> chunks = new HashMap<>();
        for (byte[] bytes : result.classBytes().values()) {
            new ClassReader(bytes)
                    .accept(
                            new ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(
                                        int access,
                                        String name,
                                        String descriptor,
                                        String signature,
                                        String[] exceptions) {
                                    int dollar = name.indexOf('$');
                                    if (!name.startsWith("func_") || dollar < 0) {
                                        return null;
                                    }
                                    int funcId = Integer.parseInt(name.substring(5, dollar));
                                    var info = chunks.computeIfAbsent(funcId, k -> new Chunks());
                                    info.count++;
                                    // the last parameter is the int entry index
                                    int entrySlot = -1;
                                    for (Type t : Type.getArgumentTypes(descriptor)) {
                                        entrySlot += t.getSize();
                                    }
                                    int entry = entrySlot;
                                    return new MethodVisitor(Opcodes.ASM9) {
                                        boolean loadedEntry;
                                        boolean dispatches;

                                        @Override
                                        public void visitVarInsn(int opcode, int var) {
                                            loadedEntry = opcode == Opcodes.ILOAD && var == entry;
                                        }

                                        @Override
                                        public void visitInsn(int opcode) {
                                            loadedEntry = false;
                                        }

                                        @Override
                                        public void visitTableSwitchInsn(
                                                int min, int max, Label dflt, Label... labels) {
                                            dispatches |= loadedEntry;
                                            loadedEntry = false;
                                        }

                                        @Override
                                        public void visitEnd() {
                                            if (dispatches) {
                                                info.withEntries++;
                                            }
                                        }
                                    };
                                }
                            },
                            0);
        }
        return chunks;
    }

    @Test
    public void splitFunctionsMatchTheInterpreter() {
        var module = module(MODULE);
        var result = compile(module, FORCED);
        assertTrue(result.interpretedFunctions().isEmpty());
        var chunks = chunks(result);
        // mix, bits, flow and vret (functions 1 to 4) are split; flow is entered mid-chunk
        for (int funcId = 1; funcId <= 4; funcId++) {
            assertTrue(chunks.containsKey(funcId), "func_" + funcId + " is not split");
        }
        assertTrue(chunks.get(3).withEntries > 0, "flow has no chunk with interior entries");
        var compiled = compiled(module, FORCED);
        var interpreted = interpreted(module);

        long[][] mixArgs = {
            {5, Float.floatToRawIntBits(1.5f), Double.doubleToRawLongBits(2.25)},
            {-3, Float.floatToRawIntBits(-0.0f), Double.doubleToRawLongBits(Double.NaN)},
        };
        for (long[] args : mixArgs) {
            assertArrayEquals(
                    interpreted.export("mix").apply(args), compiled.export("mix").apply(args));
        }
        // the funcref local reads as null: 1.5 + 3.25 + 6 + 1
        assertEquals(
                11.75,
                Double.longBitsToDouble(
                        compiled.export("mix")
                                .apply(mixArgs[0][0], mixArgs[0][1], mixArgs[0][2])[0]));

        for (int bits : new int[] {0x7fa00001, 0xffc00000, 0x3fc00000, 0x80000000}) {
            assertEquals(bits, (int) compiled.export("bits").apply(bits)[0]);
        }

        for (int n : new int[] {0, 1, 2, 3, 7, 50, 100, 200}) {
            assertArrayEquals(
                    interpreted.export("flow").apply(n),
                    compiled.export("flow").apply(n),
                    "n=" + n);
        }

        compiled.export("vret").apply(0);
        assertEquals(0, compiled.export("g").apply()[0]);
        compiled.export("vret").apply(42);
        assertEquals(42, compiled.export("g").apply()[0]);
    }

    @Test
    public void oversizedChunkIsRetriedUnsplit() {
        var sb = new StringBuilder("(module (func (export \"f\") (result i64) (local $x i64)\n");
        for (int i = 0; i < 16000; i++) {
            sb.append("i64.const ").append(1234567890123L + i).append(" local.set $x\n");
        }
        sb.append("local.get $x))");
        var module = module(sb.toString());
        // the single huge chunk exceeds the JVM method limit: compiled unsplit instead,
        // not interpreted (the FAIL fallback would throw)
        var result = compile(module, FORCED.withBudget(100000));
        assertTrue(result.interpretedFunctions().isEmpty());
        assertTrue(chunks(result).isEmpty());
        assertEquals(
                1234567890123L + 15999,
                compiled(module, FORCED.withBudget(100000)).export("f").apply()[0]);
    }

    @Test
    public void loopsAcrossChunksAreInterruptible() throws InterruptedException {
        // the loop header is an interior entry of a chunk and the back edge is in another one
        var module =
                module(
                        "(module (func (export \"spin\") (local $z i32)\n"
                                + pad(25)
                                + "(loop $l\n"
                                + pad(60)
                                + "br $l)))");
        assertTrue(
                chunks(compile(module, FORCED)).get(0).withEntries > 0, "no interior loop entry");
        var spin = compiled(module, FORCED).export("spin");

        var thrown = new AtomicReference<Throwable>();
        var thread =
                new Thread(
                        () -> {
                            try {
                                spin.apply();
                            } catch (Throwable t) {
                                thrown.set(t);
                            }
                        });
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(200);
        thread.interrupt();
        TimeUnit.SECONDS.timedJoin(thread, 10);
        assertFalse(thread.isAlive(), "loop was not interrupted");
        assertTrue(thrown.get() instanceof ChicoryException, "unexpected: " + thrown.get());
        assertEquals("Thread interrupted", thrown.get().getMessage());
    }

    // a function over the default threshold (8000 bytes of bytecode)
    private static String hugeFunction() {
        var sb = new StringBuilder("(module (func (export \"huge\") (result i32) (local $x i32)\n");
        for (int i = 0; i < 3000; i++) {
            sb.append("  (local.set $x (i32.add (local.get $x) (i32.const 1)))\n");
        }
        return sb.append("  (local.get $x)))").toString();
    }

    @Test
    public void splittingIsDisabledByDefault() {
        var module = module(hugeFunction());
        assertTrue(chunks(Compiler.builder(module).build().compile()).isEmpty());
        // the same function is split with the default sizes once enabled
        var chunks = chunks(compile(module, FunctionSplitting.enabled()));
        assertTrue(chunks.containsKey(0), "not split with FunctionSplitting.enabled()");
        assertEquals(3000, compiled(module, FunctionSplitting.enabled()).export("huge").apply()[0]);
    }

    @Test
    public void invalidSplittingOptionsAreRejected() {
        assertThrows(
                IllegalStateException.class, () -> FunctionSplitting.disabled().withBudget(10));
        assertThrows(
                IllegalArgumentException.class, () -> FunctionSplitting.enabled().withMinChunk(0));
        var module = module(MODULE);
        var tooSmallBudget = FunctionSplitting.enabled().withBudget(10).withMinChunk(20);
        assertThrows(
                IllegalArgumentException.class,
                () -> Compiler.builder(module).withFunctionSplitting(tooSmallBudget));
        assertEquals(
                FunctionSplitting.enabled().withBudget(10),
                FunctionSplitting.enabled().withBudget(10));
    }
}
