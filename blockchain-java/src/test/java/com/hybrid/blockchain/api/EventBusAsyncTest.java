package com.hybrid.blockchain.api;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/** [HC-181] A client that stops reading never blocks publish(), and is closed once it falls too far behind. */
class EventBusAsyncTest {

    @Test
    void aStalledClientDoesNotBlockPublishing() throws Exception {
        EventBus bus = new EventBus();
        CountDownLatch never = new CountDownLatch(1);
        WebSocketSession stalled = Mockito.mock(WebSocketSession.class);
        Mockito.when(stalled.isOpen()).thenReturn(true);
        Mockito.when(stalled.getId()).thenReturn("stalled");
        Mockito.doAnswer(inv -> { never.await(); return null; }).when(stalled).sendMessage(Mockito.any());
        bus.subscribe("blocks", stalled);

        long t0 = System.nanoTime();
        for (int i = 0; i < EventBus.MAX_QUEUED_PER_SESSION + 10; i++) bus.publish("blocks", Map.of("height", i));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms).as("publish never waits for the client").isLessThan(3_000);
        Mockito.verify(stalled, Mockito.timeout(2_000).atLeastOnce()).close();
        never.countDown();
    }
}
