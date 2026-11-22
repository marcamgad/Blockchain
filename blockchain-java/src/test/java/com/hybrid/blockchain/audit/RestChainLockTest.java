package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.api.IoTRestAPI;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-164] REST reads take the chain's own lock, so they exclude block apply. */
class RestChainLockTest {

    @Test
    void theControllerUsesTheChainLock() throws Exception {
        Field shared = IoTRestAPI.class.getDeclaredField("sharedBlockchain");
        shared.setAccessible(true);
        Object previous = shared.get(null);
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            IoTRestAPI.setNode(f.chain, null, null);
            IoTRestAPI api = new IoTRestAPI();
            api.init();
            Field lock = IoTRestAPI.class.getDeclaredField("blockchainLock");
            lock.setAccessible(true);
            assertThat(lock.get(api)).isSameAs(f.chain.getChainLock());
        } finally {
            shared.set(null, previous);
        }
    }
}
