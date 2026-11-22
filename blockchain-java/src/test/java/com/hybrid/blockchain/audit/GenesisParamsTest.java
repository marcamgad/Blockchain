package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Mempool;
import com.hybrid.blockchain.Storage;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.consensus.PBFTConsensus;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * [HC-154] The genesis block commits to the consensus parameters: a node configured with another
 * validator set has another genesis, and refuses to start on a store created with the old one.
 */
class GenesisParamsTest {

    private static PBFTConsensus pbft(int... seeds) {
        Map<String, byte[]> vs = new LinkedHashMap<>();
        for (int s : seeds) {
            TestKeyPair k = new TestKeyPair(s);
            vs.put(k.getAddress(), k.getPublicKey());
        }
        TestKeyPair local = new TestKeyPair(seeds[0]);
        return new PBFTConsensus(vs, local.getAddress(), local.getPrivateKey());
    }

    @Test
    void genesisCommitsToTheValidatorSetAndAMismatchIsRefused() throws Exception {
        Path dir = Files.createTempDirectory("genesis-params-");
        byte[] key = HexUtils.decode("00112233445566778899001122334455");
        PBFTConsensus four = pbft(1, 2, 3, 4);
        PBFTConsensus other = pbft(1, 2, 3, 5);   // one validator differs (a typo, an old file)
        try {
            String genesisFour;
            Storage s1 = new Storage(dir.toString(), key);
            try {
                Blockchain a = new Blockchain(s1, new Mempool(10), four);
                a.init();
                genesisFour = a.getGenesisHash();
                assertThat(a.getLatestBlock().getPrevHash()).as("genesis commits to the parameters")
                        .isEqualTo(a.consensusParamsDigest());
            } finally {
                s1.close();
            }

            Path dir2 = Files.createTempDirectory("genesis-params-other-");
            Storage s2 = new Storage(dir2.toString(), key);
            try {
                Blockchain b = new Blockchain(s2, new Mempool(10), other);
                b.init();
                assertThat(b.getGenesisHash()).as("another validator set, another genesis").isNotEqualTo(genesisFour);
            } finally {
                s2.close();
            }

            Storage s3 = new Storage(dir.toString(), key);
            try {
                Blockchain restarted = new Blockchain(s3, new Mempool(10), other);
                assertThatThrownBy(restarted::init).hasMessageContaining("HC-154");
            } finally {
                s3.close();
            }
        } finally {
            four.shutdown();
            other.shutdown();
        }
    }
}
