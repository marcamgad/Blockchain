package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.ContractCodeRules;
import com.hybrid.blockchain.OpCode;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** [HC-171, HC-172] Contract deployment rules per code format, replacing the heuristic audit. */
class ContractCodeRulesTest {

    private static byte[] hex(String s) {
        s = s.replace(" ", "");
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** (func $f (export "main") call $f) */
    static final byte[] RECURSIVE = hex("0061736d 01000000 010401600000 03020100 070801046d61696e0000 0a0601 04 00 1000 0b");
    /** (memory 1) without a maximum, growing by 1000 pages */
    static final byte[] UNBOUNDED_MEMORY = hex("0061736d 01000000 010401600000 03020100 0503010001 070801046d61696e0000"
            + " 0a0a010800 41e807 4000 1a 0b");
    /** an honest loop: PUSH 0; JUMP (bounded by gas) */
    static final byte[] LOOP = {OpCode.PUSH.getByte(), 0, 0, 0, 0, 0, 0, 0, 0, OpCode.JUMP.getByte()};

    @Test
    void wasmRules() {
        assertThat(ContractCodeRules.violations(WasmDeterminismTest.INT_MODULE)).isEmpty();
        assertThat(String.join(" ", ContractCodeRules.violations(RECURSIVE))).contains("recursive");
        assertThat(String.join(" ", ContractCodeRules.violations(UNBOUNDED_MEMORY))).contains("pages");
        assertThat(ContractCodeRules.violations(WasmDeterminismTest.FLOAT_MODULE)).isNotEmpty();
        assertThat(ContractCodeRules.violations(hex("0061736d 01000000 ff"))).as("unparseable").isNotEmpty();
    }

    @Test
    void bytecodeRules() {
        assertThat(ContractCodeRules.violations(LOOP)).as("loops are bounded by gas").isEmpty();
        assertThat(String.join(" ", ContractCodeRules.violations(new byte[]{OpCode.STOP.getByte(), (byte) 0x99})))
                .contains("unknown opcode");
        assertThat(String.join(" ", ContractCodeRules.violations(new byte[]{OpCode.PUSH.getByte(), 1, 2})))
                .contains("8-byte operand");
        assertThat(ContractCodeRules.violations(new byte[0])).isNotEmpty();
    }

    @Test
    void deploymentFollowsTheRulesNotTheHeuristicAudit() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair dev = new TestKeyPair(17101);
            f.fund(dev.getAddress());
            long fee = Math.max(10, f.chain.getCurrentBaseFee());
            for (byte[] ok : new byte[][]{WasmDeterminismTest.INT_MODULE, LOOP}) {
                f.chain.validateTransaction(new Transaction.Builder().type(Transaction.Type.CONTRACT).from(dev.getAddress())
                        .fee(fee).nonce(1).data(ok).sign(dev.getPrivateKey(), dev.getPublicKey()));
            }
            Transaction recursive = new Transaction.Builder().type(Transaction.Type.CONTRACT).from(dev.getAddress())
                    .fee(fee).nonce(1).data(RECURSIVE).sign(dev.getPrivateKey(), dev.getPublicKey());
            assertThatThrownBy(() -> f.chain.validateTransaction(recursive)).hasMessageContaining("recursive");
        }
    }
}
