package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.identity.SSIManager;
import com.hybrid.blockchain.lifecycle.DeviceLifecycleManager;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** [HC-145] The rest of the fix: IoT failures roll back cleanly, and the fee grows with the size. */
class ChargedFailureRulesTest {

    @Test
    void aDeviceCheckpointUndoesEveryChangeToThatDevice() {
        SSIManager ssi = new SSIManager();
        DeviceLifecycleManager lm = new DeviceLifecycleManager(ssi);
        lm.registerDevice("dev-1", "m", "x");
        Runnable undo = lm.checkpointDevice("dev-1");
        lm.getDeviceRecord("dev-1").setOwner("hb" + "01".repeat(20));
        lm.getDeviceRecord("dev-1").setStatus(DeviceLifecycleManager.DeviceStatus.SUSPENDED);
        ssi.registerDID("dev-1", new TestKeyPair(14511).getPublicKey(), "hb" + "01".repeat(20), 1L);
        undo.run();
        assertThat(lm.getDeviceRecord("dev-1").getStatus()).isEqualTo(DeviceLifecycleManager.DeviceStatus.ACTIVE);
        assertThat(lm.getDeviceRecord("dev-1").getOwner()).isNull();
        assertThat(ssi.getDIDForDevice("dev-1")).isNull();

        Runnable undoNew = lm.checkpointDevice("dev-2");
        lm.registerDevice("dev-2", "m", "x");
        undoNew.run();
        assertThat(catchThrowable(() -> lm.getDeviceRecord("dev-2"))).isNotNull();
        lm.checkpointDevice(null).run();   // no device id: nothing to undo
    }

    @Test
    void theMinimumFeeGrowsWithTheSize() {
        assertThat(Blockchain.minimumFee(0, 200)).isZero();
        assertThat(Blockchain.minimumFee(3, Config.FREE_DATA_BYTES)).isEqualTo(3);
        assertThat(Blockchain.minimumFee(3, Config.FREE_DATA_BYTES + 1)).isEqualTo(3 + Config.FEE_PER_KIB);
        assertThat(Blockchain.minimumFee(0, 64 * 1024)).isEqualTo(63 * Config.FEE_PER_KIB);
        assertThat(Config.FEE_PER_KIB).isPositive();
    }

    @Test
    void aLargeTransactionWithTheBaseFeeIsRefused() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(14512);
            f.fund(a.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            byte[] big = new byte[8 * 1024];
            java.util.Arrays.fill(big, (byte) 'x');
            Transaction tx = new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(a.getAddress())
                    .to("hb" + "45".repeat(20)).amount(1).fee(fee).nonce(f.chain.getNonce(a.getAddress()) + 1)
                    .data(big).sign(a.getPrivateKey(), a.getPublicKey());
            assertThat(catchThrowable(() -> f.chain.addTransaction(tx))).hasMessageContaining("size");
        }
    }
}
