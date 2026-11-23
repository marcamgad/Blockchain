package com.hybrid.blockchain.privacy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.AccountState;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-179] Replicated state holds no key and no ciphertext, only members and salted commitments;
 * encryption is randomised and authenticated; a removed member's old key stops working.
 */
class PrivateDataConfidentialityTest {

    @Test
    void theStateCarriesNoKeyNoCiphertextAndNoPlainHash() throws Exception {
        AccountState s = new AccountState();
        PrivateDataManager m = s.getPrivateDataManager();
        PrivateDataCollection c = m.createCollection("pdc-1", List.of("alice", "bob"), "alice");
        byte[] reading = "21.5".getBytes();
        c.writePrivateData("r1", reading, "alice");

        String json = new ObjectMapper().writeValueAsString(s.toJSON());
        String key = Base64.getEncoder().encodeToString(c.exportKey("alice"));
        assertThat(json).doesNotContain(key).doesNotContain("collectionKey").doesNotContain("privateData\":{\"r1");
        assertThat(json).doesNotContain(Base64.getEncoder().encodeToString(Crypto.hash(reading)));

        // a state copy (block simulation) still reads through the node-local vault
        assertThat(s.cloneState().getPrivateDataManager().getData("bob", "pdc-1", "r1")).isEqualTo(reading);
        assertThat(s.cloneState().calculateStateRoot()).isEqualTo(s.calculateStateRoot());
    }

    @Test
    void equalValuesDoNotLookEqual() {
        PrivateDataCollection c = new PrivateDataManager().createCollection("pdc-2", List.of("alice"), "alice");
        c.writePrivateData("a", "same".getBytes(), "alice");
        c.writePrivateData("b", "same".getBytes(), "alice");
        assertThat(c.getPublicHash("a")).isNotEqualTo(c.getPublicHash("b"));
        assertThat(c.verifyDataIntegrity("a", "same".getBytes())).isTrue();
        assertThat(c.verifyDataIntegrity("a", "other".getBytes())).isFalse();
    }

    @Test
    void writesCanBeAuthenticated() {
        TestKeyPair alice = new TestKeyPair(17901), eve = new TestKeyPair(17902);
        PrivateDataCollection c = new PrivateDataManager().createCollection("pdc-3", List.of(alice.getAddress()), alice.getAddress());
        byte[] d = "x".getBytes();
        c.writePrivateData("k", d, alice.getPublicKey(), Crypto.sign(PrivateDataCollection.writeDigest("pdc-3", "k", d), alice.getPrivateKey()));
        assertThat(c.readPrivateData("k", alice.getAddress())).isEqualTo(d);
        // eve signs, claiming nothing: her address is not a member
        assertThat(catchThrowable(() -> c.writePrivateData("k", d, eve.getPublicKey(),
                Crypto.sign(PrivateDataCollection.writeDigest("pdc-3", "k", d), eve.getPrivateKey())))).isInstanceOf(SecurityException.class);
        // a signature by alice cannot be presented with another key
        assertThat(catchThrowable(() -> c.writePrivateData("k", d, eve.getPublicKey(),
                Crypto.sign(PrivateDataCollection.writeDigest("pdc-3", "k", d), alice.getPrivateKey())))).isInstanceOf(SecurityException.class);
    }

    @Test
    void removingAMemberRekeysTheCollection() {
        PrivateDataCollection c = new PrivateDataManager().createCollection("pdc-4", List.of("alice", "bob"), "alice");
        c.writePrivateData("k", "secret".getBytes(), "alice");
        byte[] bobsKey = c.exportKey("bob");
        c.removeAuthorizedMember("bob", "alice");
        assertThat(c.exportKey("alice")).isNotEqualTo(bobsKey);
        assertThat(c.readPrivateData("k", "alice")).isEqualTo("secret".getBytes());
    }
}
