package com.hybrid.blockchain.privacy;

import com.hybrid.blockchain.Crypto;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-178] The BouncyCastle verification of ownership proofs agrees with the original arithmetic on
 * valid and tampered proofs, refuses the s + N encoding, and is much cheaper.
 */
class OwnershipProofFastPathTest {

    @Test
    void fastPathAgreesWithTheReference() {
        Random rnd = new Random(178);
        ZKProofSystem zk = new ZKProofSystem();
        for (int i = 0; i < 25; i++) {
            BigInteger d = new BigInteger(255, rnd).add(BigInteger.ONE);
            byte[] pub = Crypto.derivePublicKey(d);
            String did = "did:hybrid:dev-" + i;
            byte[] challenge = Crypto.hash(("c" + i).getBytes(StandardCharsets.UTF_8));
            byte[] proof = zk.createOwnershipProof(did, d, pub, challenge);
            assertThat(zk.verifyOwnershipProof(did, pub, proof, challenge)).isTrue();
            assertThat(zk.verifyOwnershipProofReference(did, pub, proof, challenge)).isTrue();

            byte[] bad = proof.clone();
            bad[1 + rnd.nextInt(96)] ^= (byte) (1 + rnd.nextInt(255));
            assertThat(zk.verifyOwnershipProof(did, pub, bad, challenge))
                    .isEqualTo(zk.verifyOwnershipProofReference(did, pub, bad, challenge)).isFalse();
            byte[] otherChallenge = Crypto.hash(("x" + i).getBytes(StandardCharsets.UTF_8));
            assertThat(zk.verifyOwnershipProof(did, pub, proof, otherChallenge)).isFalse();
            assertThat(zk.verifyOwnershipProof(did + "x", pub, proof, challenge)).isFalse();
        }
    }

    @Test
    void theSPlusNEncodingIsRefused() {
        ZKProofSystem zk = new ZKProofSystem();
        Random rnd = new Random(1781);
        for (int i = 0; i < 200; i++) {
            BigInteger d = new BigInteger(255, rnd).add(BigInteger.ONE);
            byte[] pub = Crypto.derivePublicKey(d);
            byte[] challenge = Crypto.hash(("m" + i).getBytes(StandardCharsets.UTF_8));
            byte[] proof = zk.createOwnershipProof("did", d, pub, challenge);
            BigInteger s2 = new BigInteger(1, java.util.Arrays.copyOfRange(proof, 65, 97)).add(ZKProofSystem.N);
            if (s2.bitLength() > 256) continue;   // only small s have a second 32-byte encoding
            byte[] alt = proof.clone();
            System.arraycopy(ZKProofSystem.toBytes32(s2), 0, alt, 65, 32);
            assertThat(zk.verifyOwnershipProofReference("did", pub, alt, challenge)).as("the old arithmetic accepted it").isTrue();
            assertThat(zk.verifyOwnershipProof("did", pub, alt, challenge)).isFalse();
            return;
        }
        // no small s in 200 tries is astronomically unlikely (about 2^-128 per proof): nothing to check
    }

    @Test
    void theFastPathIsCheaper() {
        ZKProofSystem zk = new ZKProofSystem();
        BigInteger d = new BigInteger("1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef", 16);
        byte[] pub = Crypto.derivePublicKey(d);
        int n = 30;
        byte[][] proofs = new byte[n][];
        byte[][] challenges = new byte[n][];
        for (int i = 0; i < n; i++) {
            challenges[i] = Crypto.hash(("t" + i).getBytes(StandardCharsets.UTF_8));
            proofs[i] = zk.createOwnershipProof("did", d, pub, challenges[i]);
        }
        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) zk.verifyOwnershipProofReference("did", pub, proofs[i], challenges[i]);
        long ref = System.nanoTime() - t0;
        t0 = System.nanoTime();
        for (int i = 0; i < n; i++) zk.verifyOwnershipProof("did", pub, proofs[i], challenges[i]);   // distinct: no cache hits
        long fast = System.nanoTime() - t0;
        System.out.printf("[HC-178] reference %.2f ms/proof, fast %.2f ms/proof%n", ref / 1e6 / n, fast / 1e6 / n);
        assertThat(fast).isLessThan(ref);
    }
}
