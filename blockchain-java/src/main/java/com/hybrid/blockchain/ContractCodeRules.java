package com.hybrid.blockchain;

import com.dylibso.chicory.wasm.Parser;
import com.dylibso.chicory.wasm.WasmModule;
import com.dylibso.chicory.wasm.types.AnnotatedInstruction;
import com.dylibso.chicory.wasm.types.ExternalType;
import com.dylibso.chicory.wasm.types.FunctionBody;
import com.dylibso.chicory.wasm.types.MemoryLimits;
import com.dylibso.chicory.wasm.types.TableLimits;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * [HC-171, HC-172] What a contract deployment must satisfy: precise, documented consensus rules,
 * one set per code format.
 *
 * <p>Deployments were judged by {@code SmartContractAuditor}, a pattern heuristic that decoded any
 * code as interpreter opcodes. Every WASM module ({@code 00 61 73 6d}: 0x61 is no opcode) and every
 * loop written the normal way was refused, while a computed jump target bypassed the loop rule. It
 * now only gives advisory warnings. The rules here are:
 * <ul>
 *   <li><b>Interpreter bytecode:</b> at most {@link Config#MAX_CONTRACT_SIZE} bytes, every byte
 *       decodes (a known opcode; PUSH followed by its full 8-byte operand).</li>
 *   <li><b>WASM:</b> at most {@link Config#MAX_CONTRACT_SIZE} bytes, parses, no float/SIMD
 *       (HC-098), and no host-dependent resources (HC-172): no recursion and no indirect calls, so
 *       the call depth is bounded by the call graph (at most {@link #MAX_WASM_CALL_DEPTH}) and never
 *       by a node's JVM thread stack; at most one memory, declaring a maximum, with at most
 *       {@link #MAX_WASM_INITIAL_PAGES} initial and {@link #MAX_WASM_PAGES} maximum pages (initial
 *       memory is allocated before any metering); tables of at most {@link #MAX_WASM_TABLE} entries.</li>
 * </ul>
 */
public final class ContractCodeRules {

    public static final int MAX_WASM_CALL_DEPTH = 64;
    public static final int MAX_WASM_INITIAL_PAGES = 16;     // 1 MiB
    public static final int MAX_WASM_PAGES = 256;            // 16 MiB
    public static final long MAX_WASM_TABLE = 1024;

    private ContractCodeRules() {
    }

    /** Violations of the deployment rules for {@code code} (empty = deployable). */
    public static List<String> violations(byte[] code) {
        List<String> v = new ArrayList<>();
        if (code == null || code.length == 0) {
            v.add("empty code");
            return v;
        }
        if (code.length > Config.MAX_CONTRACT_SIZE) {
            v.add("code is " + code.length + " bytes, the limit is " + Config.MAX_CONTRACT_SIZE);
            return v;
        }
        return isWasm(code) ? wasmViolations(code) : bytecodeViolations(code);
    }

    static boolean isWasm(byte[] code) {
        return code.length >= 4 && code[0] == 0x00 && code[1] == 0x61 && code[2] == 0x73 && code[3] == 0x6d;
    }

    /** Interpreter bytecode: every byte decodes. */
    static List<String> bytecodeViolations(byte[] code) {
        List<String> v = new ArrayList<>();
        int pc = 0;
        while (pc < code.length) {
            OpCode op = OpCode.fromByte(code[pc]);
            if (op == null) {
                v.add("unknown opcode 0x" + String.format("%02x", code[pc] & 0xff) + " at " + pc);
                return v;
            }
            pc++;
            if (op == OpCode.PUSH) {
                if (pc + 8 > code.length) {
                    v.add("PUSH at " + (pc - 1) + " lacks its 8-byte operand");
                    return v;
                }
                pc += 8;
            }
        }
        return v;
    }

    static List<String> wasmViolations(byte[] wasm) {
        List<String> v = new ArrayList<>(WasmDeterminism.nonDeterministicFeatures(wasm));
        if (!v.isEmpty()) return v;   // includes "unparseable"
        WasmModule m = Parser.parse(wasm);

        // memories: at most one, bounded, with a declared maximum
        int importedMemories = m.importSection().count(ExternalType.MEMORY);
        if (importedMemories > 0) v.add("imported memory");
        if (m.memorySection().isPresent()) {
            if (m.memorySection().get().memoryCount() > 1) v.add("more than one memory");
            for (int i = 0; i < m.memorySection().get().memoryCount(); i++) {
                MemoryLimits l = m.memorySection().get().getMemory(i).limits();
                if (l.initialPages() > MAX_WASM_INITIAL_PAGES)
                    v.add("memory " + i + " starts with " + l.initialPages() + " pages, the limit is " + MAX_WASM_INITIAL_PAGES);
                if (l.maximumPages() > MAX_WASM_PAGES)
                    v.add("memory " + i + " may grow to " + l.maximumPages() + " pages, the limit is " + MAX_WASM_PAGES
                            + " (declare a maximum)");
            }
        }
        if (m.importSection().count(ExternalType.TABLE) > 0) v.add("imported table");
        for (int i = 0; i < m.tableSection().tableCount(); i++) {
            TableLimits l = m.tableSection().getTable(i).limits();
            if (l.min() > MAX_WASM_TABLE || l.max() > MAX_WASM_TABLE)
                v.add("table " + i + " may hold more than " + MAX_WASM_TABLE + " entries (declare a maximum)");
        }

        // call graph over the defined functions: no indirect calls, no recursion, bounded depth
        int imported = m.importSection().count(ExternalType.FUNCTION);
        FunctionBody[] bodies = m.codeSection().functionBodies();
        List<List<Integer>> calls = new ArrayList<>();
        for (int f = 0; f < bodies.length; f++) {
            List<Integer> out = new ArrayList<>();
            for (AnnotatedInstruction ins : bodies[f].instructions()) {
                String op = ins.opcode().name();
                if (op.equals("CALL") || op.equals("RETURN_CALL")) {
                    long target = ins.operand(0);
                    if (target >= imported) out.add((int) (target - imported));   // host calls end the chain
                } else if (op.contains("CALL")) {
                    v.add("function " + f + " uses " + op + " (indirect calls are not allowed)");
                }
            }
            calls.add(out);
        }
        if (!v.isEmpty()) return v;
        int[] depth = new int[bodies.length];   // 0 = not computed
        for (int f = 0; f < bodies.length; f++) {
            int d = callDepth(f, calls, depth, new HashSet<>(), v);
            if (!v.isEmpty()) return v;
            if (d > MAX_WASM_CALL_DEPTH) {
                v.add("function " + f + " has a call chain of depth " + d + ", the limit is " + MAX_WASM_CALL_DEPTH);
                return v;
            }
        }
        return v;
    }

    /** Longest call chain from {@code f} (1 = calls nothing); records recursion in {@code v}. */
    private static int callDepth(int f, List<List<Integer>> calls, int[] memo, Set<Integer> onPath, List<String> v) {
        if (memo[f] > 0) return memo[f];
        if (!onPath.add(f)) {
            v.add("function " + f + " is recursive (directly or through other functions)");
            return 0;
        }
        int deepest = 0;
        for (int g : calls.get(f)) {
            if (g < 0 || g >= memo.length) continue;
            deepest = Math.max(deepest, callDepth(g, calls, memo, onPath, v));
            if (!v.isEmpty()) return 0;
            if (deepest > MAX_WASM_CALL_DEPTH) break;   // already too deep: stop exploring
        }
        onPath.remove(f);
        memo[f] = deepest + 1;
        return memo[f];
    }
}
