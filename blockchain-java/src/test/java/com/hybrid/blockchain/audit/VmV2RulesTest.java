package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.AccountState;
import com.hybrid.blockchain.Interpreter;
import com.hybrid.blockchain.OpCode;
import org.junit.jupiter.api.Test;

import static com.hybrid.blockchain.audit.AuditRound3Test.code;
import static com.hybrid.blockchain.audit.AuditRound3Test.key;
import static org.assertj.core.api.Assertions.assertThat;

/** [HC-151] BALANCE, CALL value, child events and input, RETURN pricing. */
class VmV2RulesTest {

    private static final String A = "hb" + "aa".repeat(20), B = "hb" + "bb".repeat(20);

    private static Interpreter.BlockchainContext ctx(AccountState st) {
        Interpreter.BlockchainContext c = new Interpreter.BlockchainContext(1L, 1, "hbcaller", A, 0, st, null, "h");
        c.addressRegistry.put(key(A), A);
        c.addressRegistry.put(key(B), B);
        return c;
    }

    private static AccountState state(byte[] childCode) {
        AccountState st = new AccountState();
        st.ensure(A);
        st.ensure(B);
        st.credit(A, 50);
        st.setCode(A, new byte[]{OpCode.STOP.getByte()});
        st.setCode(B, childCode);
        return st;
    }

    /** CALL(gas, to=B, value, inOff 0, inLen 8, outOff 64, outLen 8): pushed in reverse order. */
    private static byte[] callB(long value) {
        return code(8L, 64L, 8L, 0L, value, key(B), 5_000L, OpCode.CALL, OpCode.STOP);
    }

    @Test
    void balanceOfAnUnknownKeyIsZeroNotTheContractsOwn() throws Exception {
        AccountState st = state(new byte[]{OpCode.STOP.getByte()});
        Interpreter vm = new Interpreter(code(424242L, OpCode.BALANCE, OpCode.STOP), 10_000, ctx(st));
        vm.execute();
        assertThat(vm.getStack().peek()).isZero();
    }

    @Test
    void aFailedChildTakesItsValueTransferBack() throws Exception {
        // the child jumps out of its code: it fails
        AccountState st = state(code(999_999L, OpCode.JUMP));
        Interpreter vm = new Interpreter(callB(10), 100_000, ctx(st));
        vm.execute();
        assertThat(vm.getStack().peek()).as("the call failed").isZero();
        assertThat(st.getBalance(A)).isEqualTo(50);
        assertThat(st.getBalance(B)).isZero();
    }

    @Test
    void aSuccessfulChildKeepsItsValueAndEvents() throws Exception {
        // child: LOG(dataOffset 0, dataLen 0, topic 7), STOP
        AccountState st = state(code(0L, 0L, 7L, OpCode.LOG, OpCode.STOP));
        Interpreter.BlockchainContext c = ctx(st);
        Interpreter vm = new Interpreter(callB(10), 100_000, c);
        vm.execute();
        assertThat(vm.getStack().peek()).isEqualTo(1L);
        assertThat(st.getBalance(B)).isEqualTo(10);
        assertThat(c.events).as("the child's event").anyMatch(e -> e.getTopic() == 7L);
    }

    @Test
    void theChildReceivesItsInput() throws Exception {
        // child: RETURN(offset 0, len 8): returns the first 8 bytes of its memory, i.e. its input
        AccountState st = state(code(8L, 0L, OpCode.RETURN));
        // caller: MSTORE(value 0x1234, offset 0), CALL, then MLOAD(64) is the returned input
        Interpreter vm = new Interpreter(code(0x1234L, 0L, OpCode.MSTORE,
                8L, 64L, 8L, 0L, 0L, key(B), 5_000L, OpCode.CALL, OpCode.POP,
                64L, OpCode.MLOAD, OpCode.STOP), 100_000, ctx(st));
        vm.execute();
        assertThat(vm.getStack().peek()).isEqualTo(0x1234L);
    }

    @Test
    void returnPaysForTheDataItCopies() throws Exception {
        AccountState st = state(new byte[]{OpCode.STOP.getByte()});
        Interpreter small = new Interpreter(code(32L, 0L, OpCode.RETURN), 100_000, ctx(st));
        small.execute();
        Interpreter big = new Interpreter(code(8_192L, 0L, OpCode.RETURN), 100_000, ctx(st));
        big.execute();
        assertThat(100_000 - big.getGasRemaining()).isGreaterThan(100_000 - small.getGasRemaining());
    }
}
