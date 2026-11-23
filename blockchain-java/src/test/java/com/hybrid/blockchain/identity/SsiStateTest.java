package com.hybrid.blockchain.identity;

import com.hybrid.blockchain.AccountState;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.lifecycle.DeviceLifecycleManager;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-169] Delegations are part of state; an ownership transfer is signed by the current
 * controller (not the device), cannot be replayed, and moves the device record's owner too.
 */
class SsiStateTest {

    private static final TestKeyPair DEV_A = new TestKeyPair(16901), DEV_B = new TestKeyPair(16902);
    private static final TestKeyPair ALICE = new TestKeyPair(16903), BOB = new TestKeyPair(16904);

    @Test
    void delegationsSurviveCloningAndAreInTheStateRoot() {
        AccountState s = new AccountState();
        SSIManager ssi = s.getSSIManager();
        String a = ssi.registerDID("dev-a", DEV_A.getPublicKey(), ALICE.getAddress(), 1L);
        String b = ssi.registerDID("dev-b", DEV_B.getPublicKey(), ALICE.getAddress(), 1L);
        String before = s.calculateStateRoot();
        ssi.addDelegate(a, b, Crypto.sign(SSIManager.delegationDigest(a, b), DEV_A.getPrivateKey()));
        assertThat(s.calculateStateRoot()).as("a delegation changes the state root").isNotEqualTo(before);

        assertThat(SSIManager.fromMap(ssi.toJSON()).isDelegate(a, b)).as("round trip").isTrue();
        assertThat(s.cloneState().getSSIManager().isDelegate(a, b)).as("clone").isTrue();
        SSIManager restored = new SSIManager();
        restored.restore(ssi);
        assertThat(restored.isDelegate(a, b)).as("restore").isTrue();
        assertThat(s.cloneState().calculateStateRoot()).isEqualTo(s.calculateStateRoot());
    }

    private static DeviceLifecycleManager activeDevice(SSIManager ssi) {
        DeviceLifecycleManager lm = new DeviceLifecycleManager(ssi);
        lm.registerDevice("dev-a", "m", "x");
        lm.getDeviceRecord("dev-a").setOwner(ALICE.getAddress());
        lm.getDeviceRecord("dev-a").setDid(ssi.registerDID("dev-a", DEV_A.getPublicKey(), ALICE.getAddress(), 1L));
        return lm;
    }

    private static byte[] transferSig(SSIManager ssi, String did, String to, TestKeyPair signer) {
        return Crypto.sign(SSIManager.transferOwnershipDigest(did, to, ssi.resolveDID(did).getTransferSeq()), signer.getPrivateKey());
    }

    @Test
    void theControllerSignsATransferAndTheRecordFollows() {
        SSIManager ssi = new SSIManager();
        DeviceLifecycleManager lm = activeDevice(ssi);
        String did = ssi.getDIDForDevice("dev-a");

        byte[] byDevice = transferSig(ssi, did, BOB.getAddress(), DEV_A);
        assertThat(catchThrowable(() -> lm.transferOwnership("dev-a", BOB.getAddress(), DEV_A.getPublicKey(), byDevice)))
                .as("the device key is not the owner").isInstanceOf(SecurityException.class);

        lm.transferOwnership("dev-a", BOB.getAddress(), ALICE.getPublicKey(), transferSig(ssi, did, BOB.getAddress(), ALICE));
        assertThat(ssi.resolveDID(did).getController()).isEqualTo(BOB.getAddress());
        assertThat(lm.getDeviceRecord("dev-a").getOwner()).as("the two owners agree").isEqualTo(BOB.getAddress());
    }

    @Test
    void anOldTransferCannotBeReplayed() {
        SSIManager ssi = new SSIManager();
        DeviceLifecycleManager lm = activeDevice(ssi);
        String did = ssi.getDIDForDevice("dev-a");
        byte[] aliceToBob = transferSig(ssi, did, BOB.getAddress(), ALICE);
        lm.transferOwnership("dev-a", BOB.getAddress(), ALICE.getPublicKey(), aliceToBob);
        lm.transferOwnership("dev-a", ALICE.getAddress(), BOB.getPublicKey(), transferSig(ssi, did, ALICE.getAddress(), BOB));
        assertThat(catchThrowable(() -> lm.transferOwnership("dev-a", BOB.getAddress(), ALICE.getPublicKey(), aliceToBob)))
                .as("A->B replayed after A->B->A").isInstanceOf(SecurityException.class);
        assertThat(lm.getDeviceRecord("dev-a").getOwner()).isEqualTo(ALICE.getAddress());
    }
}
