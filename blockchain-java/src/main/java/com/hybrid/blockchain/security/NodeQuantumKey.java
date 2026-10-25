package com.hybrid.blockchain.security;

import java.security.KeyPair;

/**
 * [HC-088][HC-109] The ML-DSA key this node signs its OWN transactions with (equivocation evidence,
 * gateway-relayed telemetry). Under the default {@code REQUIRE_QUANTUM_SIG=true} every transaction
 * needs an ML-DSA signature, and for a classical "hb" account that key is not bound to the address
 * (HC-079), so an in-memory key generated at start-up satisfies the network rule. One key per JVM.
 */
public final class NodeQuantumKey {

    private static volatile KeyPair key;

    private NodeQuantumKey() {
    }

    public static KeyPair get() {
        KeyPair k = key;
        if (k == null) {
            synchronized (NodeQuantumKey.class) {
                k = key;
                if (k == null) {
                    try {
                        k = QuantumResistantCrypto.generateDilithiumKeyPair(3);
                    } catch (Exception e) {
                        throw new IllegalStateException("cannot generate the node ML-DSA key", e);
                    }
                    key = k;
                }
            }
        }
        return k;
    }
}
