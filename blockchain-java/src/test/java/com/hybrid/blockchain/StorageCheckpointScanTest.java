package com.hybrid.blockchain;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-160] The checkpoint fallback picks the highest height; close() waits for in-flight reads. */
class StorageCheckpointScanTest {

    private static Storage open(Path dir) throws Exception {
        return new Storage(dir.toString(), HexUtils.decode("00112233445566778899001122334455"));
    }

    @Test
    void theFallbackScanPicksTheHighestHeightNotTheLastKey() throws Exception {
        Path dir = Files.createTempDirectory("cp-scan-");
        Storage s = open(dir);
        try {
            for (int h : new int[]{99, 100, 7}) {
                s.saveCheckpoint(new Checkpoint(h, "aa".repeat(32), "bb".repeat(32), "cc".repeat(32), h, new HashMap<>()));
            }
            s.del("meta:lastCheckpointHeight");   // the fallback path
            assertThat(s.loadLatestCheckpoint().getBlockHeight()).isEqualTo(100);
        } finally {
            s.close();
        }
    }

    @Test
    void closeDuringReadsIsSafe() throws Exception {
        Path dir = Files.createTempDirectory("cp-close-");
        Storage s = open(dir);
        for (int i = 0; i < 50; i++) s.put("k" + i, "v" + i);
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        List<Thread> readers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            Thread r = new Thread(() -> {
                int i = 0;
                while (!stop.get()) {
                    try {
                        s.get("k" + (i++ % 50) + "x", String.class);   // cache misses: real db.get calls
                        s.getAddressTransactionPage("hb", 5, null);    // an iterator
                    } catch (RuntimeException closed) {
                        if (!String.valueOf(closed.getMessage()).contains("closed")
                                && !(closed.getCause() instanceof IllegalStateException)) {
                            unexpected.compareAndSet(null, closed);
                        }
                        return;   // the storage is closed: expected
                    }
                }
            });
            r.start();
            readers.add(r);
        }
        Thread.sleep(200);
        s.close();   // waits for in-flight reads instead of freeing the native handle under them
        stop.set(true);
        for (Thread r : readers) r.join(5_000);
        assertThat(unexpected.get()).isNull();
    }
}
