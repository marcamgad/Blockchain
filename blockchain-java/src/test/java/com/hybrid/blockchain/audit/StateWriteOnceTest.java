package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-148] A block writes the full state once (in its snapshot); the current-state records point
 * to that snapshot instead of holding a second and third full copy, and a restart reads it back.
 */
class StateWriteOnceTest {

    @Test
    void theStateIsWrittenOncePerBlockAndReadBackFromTheSnapshot() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            f.fund(new TestKeyPair(14801).getAddress());
            long h = f.chain.getHeight();
            assertThat(f.chain.getStorage().get("state:at", Number.class).longValue()).isEqualTo(h);
            assertThat(f.chain.getStorage().get("state:account", Map.class)).as("no second full copy").isNull();
            assertThat(f.chain.getStorage().get("utxo:set", Map.class)).as("no second full UTXO copy").isNull();

            String root = Blockchain.stateRoot(f.chain.getState(), f.chain.getUTXOSet());
            assertThat(Blockchain.stateRoot(f.chain.getStorage().loadState(),
                    com.hybrid.blockchain.UTXOSet.fromMap(f.chain.getStorage().loadUTXO())))
                    .as("what a restart loads").isEqualTo(root);
        }
    }
}
