package com.hybrid.blockchain.harness;

import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.lifecycle.DeviceReading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** The lab's independent verifier must agree with the production format on valid and invalid readings. */
class LabVerifierTest {

    @Test
    @DisplayName("independent verifier accepts production-signed readings and rejects forged, retargeted or tampered ones")
    void agreesWithProduction() {
        TestKeyPair dev = new TestKeyPair(9101), other = new TestKeyPair(9102);
        byte[] payload = "{\"value\":21.5,\"synthetic\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] env = DeviceReading.sign("lab-dev-1", payload, 1_792_877_709_254L, dev.getPrivateKey()).toJson();

        assertThat(LabVerifier.verify(LabVerifier.envelope(env), "lab-dev-1", dev.getPublicKey())).isTrue();
        assertThat(LabVerifier.verify(LabVerifier.envelope(env), "lab-dev-1", other.getPublicKey())).as("wrong key").isFalse();
        assertThat(LabVerifier.verify(LabVerifier.envelope(env), "lab-dev-2", dev.getPublicKey())).as("other device").isFalse();
        String tampered = new String(env, StandardCharsets.UTF_8).replace("\"timestamp\":1792877709254", "\"timestamp\":1792877709255");
        assertThat(LabVerifier.verify(LabVerifier.envelope(tampered.getBytes(StandardCharsets.UTF_8)), "lab-dev-1", dev.getPublicKey()))
                .as("tampered timestamp").isFalse();
        assertThat(LabVerifier.envelope("21.5".getBytes(StandardCharsets.UTF_8))).as("not an envelope").isNull();
    }
}
