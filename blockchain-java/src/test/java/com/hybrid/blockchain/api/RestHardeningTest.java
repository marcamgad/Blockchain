package com.hybrid.blockchain.api;

import com.hybrid.blockchain.security.RateLimiter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** [HC-163] REST rate limiting and login challenges cannot be defeated by client-chosen identities. */
class RestHardeningTest {

    @Test
    @DisplayName("X-Forwarded-For is honoured only from a configured trusted proxy")
    void forwardedForOnlyFromTrustedProxies() {
        assertThat(IoTRestAPI.clientIp("203.0.113.7", "1.2.3.4", Set.of())).as("no proxy configured").isEqualTo("203.0.113.7");
        assertThat(IoTRestAPI.clientIp("203.0.113.7", "1.2.3.4", Set.of("10.0.0.1"))).as("not from the proxy").isEqualTo("203.0.113.7");
        assertThat(IoTRestAPI.clientIp("10.0.0.1", "1.2.3.4, 10.0.0.1", Set.of("10.0.0.1"))).as("from the proxy").isEqualTo("1.2.3.4");
        assertThat(IoTRestAPI.clientIp("10.0.0.1", null, Set.of("10.0.0.1"))).isEqualTo("10.0.0.1");
    }

    @Test
    @DisplayName("a rate limiter keeps a bounded number of identities")
    void rateLimiterIsBounded() {
        RateLimiter rl = new RateLimiter(5, 5, 60_000, 1_000);
        for (int i = 0; i < 5_000; i++) rl.allowRequest("id-" + i);
        assertThat((Integer) rl.getStats().get("totalIdentifiers")).isLessThanOrEqualTo(1_000);
    }

    @Test
    @DisplayName("one client cannot fill the login challenge store")
    void oneClientCannotFillTheChallengeStore() {
        AtomicLong now = new AtomicLong(1_000L);
        AuthChallenges store = new AuthChallenges(now::get, 10_000);
        for (int i = 0; i < AuthChallenges.MAX_PENDING_PER_CLIENT; i++) store.issue("hb" + String.format("%040x", i), "198.51.100.1");
        assertThatThrownBy(() -> store.issue("hb" + "ff".repeat(20), "198.51.100.1")).isInstanceOf(IllegalStateException.class);
        assertThat(store.issue("hb" + "ee".repeat(20), "198.51.100.2")).as("another client still gets one").hasSize(32);
        now.addAndGet(AuthChallenges.TTL_MS + 1);
        assertThat(store.issue("hb" + "dd".repeat(20), "198.51.100.1")).as("after expiry").hasSize(32);
    }
}
