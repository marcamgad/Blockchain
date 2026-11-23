package com.hybrid.blockchain.lifecycle;

import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.identity.SSIManager;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-168] The manufacturer attestation covers every field PROVISION sets (pufEnabled was unsigned),
 * is domain-separated and bound to the network; the manufacturer can revoke a device nobody owns yet.
 */
class AttestationV2Test {

    private static final TestKeyPair MAN = new TestKeyPair(16801), DEV = new TestKeyPair(16802);

    private static DeviceLifecycleManager lcm() {
        DeviceLifecycleManager lcm = new DeviceLifecycleManager(new SSIManager());
        lcm.registerManufacturer("MAN", MAN.getPublicKey());
        return lcm;
    }

    @Test
    void theOldConcatenatedFormatIsRefused() {
        byte[] msg = ("d-1" + "MAN" + "m").getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[msg.length + DEV.getPublicKey().length];
        System.arraycopy(msg, 0, combined, 0, msg.length);
        System.arraycopy(DEV.getPublicKey(), 0, combined, msg.length, DEV.getPublicKey().length);
        byte[] v1 = Crypto.sign(Crypto.hash(combined), MAN.getPrivateKey());
        assertThat(catchThrowable(() -> lcm().provisionDevice("d-1", "MAN", "m", DEV.getPublicKey(), v1, true)))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void pufEnabledIsSigned() {
        byte[] withPuf = Crypto.sign(DeviceLifecycleManager.attestationDigest("d-2", "MAN", "m", DEV.getPublicKey(), true), MAN.getPrivateKey());
        assertThat(catchThrowable(() -> lcm().provisionDevice("d-2", "MAN", "m", DEV.getPublicKey(), withPuf, false)))
                .as("a relayer cannot turn PUF off").isInstanceOf(SecurityException.class);
        assertThat(lcm().provisionDevice("d-2", "MAN", "m", DEV.getPublicKey(), withPuf, true).isPufEnabled()).isTrue();
    }

    @Test
    void theDigestSeparatesItsFields() {
        byte[] k = DEV.getPublicKey();
        byte[] a = DeviceLifecycleManager.attestationDigest("ab", "c", "m", k, true);
        assertThat(a).isNotEqualTo(DeviceLifecycleManager.attestationDigest("a", "bc", "m", k, true));   // was equal
        assertThat(a).isNotEqualTo(DeviceLifecycleManager.attestationDigest("ab", "c", "m", k, false));
    }

    @Test
    void theManufacturerCanRevokeAnUnclaimedDevice() {
        DeviceLifecycleManager lcm = lcm();
        byte[] sig = Crypto.sign(DeviceLifecycleManager.attestationDigest("d-3", "MAN", "m", DEV.getPublicKey(), true), MAN.getPrivateKey());
        lcm.provisionDevice("d-3", "MAN", "m", DEV.getPublicKey(), sig, true);
        String stranger = new TestKeyPair(16803).getAddress();
        assertThat(catchThrowable(() -> lcm.revokeDevice("d-3", stranger, "x"))).isInstanceOf(SecurityException.class);
        lcm.revokeDevice("d-3", MAN.getAddress(), "key leaked before activation");
        assertThat(lcm.getDeviceRecord("d-3").getStatus()).isEqualTo(DeviceLifecycleManager.DeviceStatus.REVOKED);
    }
}
