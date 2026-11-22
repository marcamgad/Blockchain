package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-159] The cache never shows uncommitted batch values to other threads, and hits and misses agree on types. */
class StorageCacheConsistencyTest {

    private static Storage open() throws Exception {
        Path dir = Files.createTempDirectory("cache-consistency-");
        return new Storage(dir.toString(), HexUtils.decode("00112233445566778899001122334455"));
    }

    private static Object readOnOtherThread(Storage s, String key) throws Exception {
        AtomicReference<Object> seen = new AtomicReference<>();
        Thread t = new Thread(() -> seen.set(s.get(key, String.class)));
        t.start();
        t.join();
        return seen.get();
    }

    @Test
    void anOpenBatchIsInvisibleToOtherThreads() throws Exception {
        Storage s = open();
        try {
            s.put("k", "old");
            s.beginBatch();
            s.put("k", "new");
            assertThat(s.get("k", String.class)).as("read-your-writes").isEqualTo("new");
            assertThat(readOnOtherThread(s, "k")).as("not committed yet").isEqualTo("old");
            s.commitBatch();
            assertThat(readOnOtherThread(s, "k")).isEqualTo("new");

            s.beginBatch();
            s.put("k", "aborted");
            s.abortBatch();
            assertThat(readOnOtherThread(s, "k")).isEqualTo("new");
        } finally {
            s.close();
        }
    }

    @Test
    void aCacheHitHasTheTypeOfADiskRead() throws Exception {
        Storage s = open();
        try {
            s.put("n", 5L);   // stored as a Long, cached as a Long
            Object hit = s.get("n", Object.class);
            assertThat(hit).isInstanceOf(Integer.class).isEqualTo(5);   // what Jackson decodes from disk
        } finally {
            s.close();
        }
    }
}
