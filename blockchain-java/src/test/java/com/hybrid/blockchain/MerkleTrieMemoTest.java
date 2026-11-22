package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-166] Node hashes are memoised. The memo must never be stale (the root of any history equals
 * the root of a trie built fresh from the final contents) and a root after one write costs
 * O(depth) node hashes, not O(trie).
 */
class MerkleTrieMemoTest {

    private static byte[] key(int k) { return ("acct-" + k).getBytes(StandardCharsets.UTF_8); }

    @Test
    void memoisedRootEqualsAFreshTrieAfterAnyHistory() {
        Random rnd = new Random(166);
        for (int round = 0; round < 40; round++) {
            MerklePatriciaTrie live = new MerklePatriciaTrie();
            Map<Integer, byte[]> contents = new HashMap<>();
            int ops = 50 + rnd.nextInt(400);
            for (int i = 0; i < ops; i++) {
                int k = rnd.nextInt(120);
                if (rnd.nextInt(4) == 0) {
                    live.delete(key(k));
                    contents.remove(k);
                } else {
                    byte[] v = new byte[1 + rnd.nextInt(40)];
                    rnd.nextBytes(v);
                    live.put(key(k), v);
                    contents.put(k, v);
                }
                if (rnd.nextInt(5) == 0) live.getRootHash();   // memoise mid-history
            }
            MerklePatriciaTrie fresh = new MerklePatriciaTrie();
            contents.forEach((k, v) -> fresh.put(key(k), v));
            assertThat(live.getRootHash()).as("round %d", round).isEqualTo(fresh.getRootHash());
            for (Map.Entry<Integer, byte[]> e : contents.entrySet())
                assertThat(live.get(key(e.getKey()))).isEqualTo(e.getValue());
        }
    }

    @Test
    void aRootAfterOneWriteRehashesOnlyThePath() {
        MerklePatriciaTrie t = new MerklePatriciaTrie();
        for (int i = 0; i < 4096; i++) t.put(key(i), new byte[]{1, 2, 3});
        t.getRootHash();
        long before = MerklePatriciaTrie.nodeHashCount();
        t.put(key(77), new byte[]{9});
        t.getRootHash();
        long cost = MerklePatriciaTrie.nodeHashCount() - before;
        assertThat(cost).as("node hashes for one write in a 4096-key trie").isLessThan(64);
        before = MerklePatriciaTrie.nodeHashCount();
        t.getRootHash();
        assertThat(MerklePatriciaTrie.nodeHashCount() - before).as("an unchanged root is free").isZero();
    }
}
