package com.hybrid.blockchain.api;

import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.security.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;

/**
 * Shared ingress path for IoT transport adapters.
 *
 * <p>Every device message — whichever transport it arrives on — flows through the same
 * gate here: <b>rate-limit → validate → build+sign+submit</b>. This removes the
 * duplication that previously let MQTT and CoAP drift apart (one adapter was a no-op
 * stub, only two ingress points were rate-limited), and guarantees a single, auditable
 * place where device input becomes a transaction.
 */
public abstract class AbstractIoTMessageAdapter implements IoTMessageAdapter {

    protected final Logger log = LoggerFactory.getLogger(getClass());

    protected final Blockchain blockchain;
    protected final RateLimiter rateLimiter;

    /** Hard cap on a single device message; well below MAX_BLOCK_SIZE to bound ingress memory. */
    protected static final int MAX_PAYLOAD_BYTES = 64 * 1024;

    /** Thrown when a source exceeds its ingress rate budget. */
    public static class RateLimitedException extends RuntimeException {
        public RateLimitedException(String message) { super(message); }
    }

    /**
     * [HC-122] The reading is held, not refused: its device is not (yet) active in this gateway's
     * state, which can be a block or more behind the validators. It is relayed when the device
     * becomes known, or dropped after {@link #HOLD_WINDOW_MS}.
     */
    public static class QueuedException extends RuntimeException {
        public QueuedException(String message) { super(message); }
    }

    /** [HC-122] How long a reading of a not-yet-known device is held (two block times). */
    public static final long HOLD_WINDOW_MS = 2 * Config.TARGET_BLOCK_TIME_MS;
    /** [HC-122] Bound on held readings (memory; unknown device ids cost a slot each). */
    static final int MAX_HELD = 1000;

    private static final class Held {
        final String deviceId;
        final byte[] payload;
        final long deadline;

        Held(String deviceId, byte[] payload, long deadline) {
            this.deviceId = deviceId;
            this.payload = payload;
            this.deadline = deadline;
        }
    }

    private final java.util.ArrayDeque<Held> held = new java.util.ArrayDeque<>();
    private volatile java.util.concurrent.ScheduledExecutorService retrier;

    protected AbstractIoTMessageAdapter(Blockchain blockchain) {
        // Generous burst (apiLimiter: 200 burst, 100/min) — protects against floods
        // without tripping on normal device cadence.
        this(blockchain, RateLimiter.Presets.apiLimiter());
    }

    protected AbstractIoTMessageAdapter(Blockchain blockchain, RateLimiter rateLimiter) {
        this.blockchain = blockchain;
        this.rateLimiter = rateLimiter;
    }

    /** Rate-limit gate keyed by source (device id / topic / remote endpoint). */
    protected boolean allowIngress(String sourceId) {
        String id = (sourceId == null || sourceId.isEmpty()) ? "anonymous" : sourceId;
        return rateLimiter.allowRequest(id);
    }

    /** Structural payload validation shared by all transports. */
    protected void validatePayload(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("Empty payload");
        }
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException(
                    "Payload " + payload.length + " exceeds ingress cap " + MAX_PAYLOAD_BYTES);
        }
    }

    /**
     * The single shared ingress action: rate-limit, validate, then build a signed
     * transaction from a device message and submit it to the mempool.
     *
     * <p>Serialized so the sequential per-node nonce is assigned without races between
     * concurrent messages. Signs with the node key; falls back to unsigned only when no
     * key is configured (debug/test).
     *
     * @return the submitted transaction id
     * @throws RateLimitedException     if the source is over budget
     * @throws IllegalArgumentException if the payload fails validation
     * @throws Exception                if the blockchain rejects the transaction
     */
    protected synchronized String submitDeviceTx(Transaction.Type type, String deviceId, byte[] payload)
            throws Exception {
        validatePayload(payload);
        // [HC-064] Never sign management actions with the NODE key on behalf of whoever published
        // the message: lifecycle checks compare the device owner with tx.from, so a gateway that
        // owns its devices would let any broker publisher suspend/revoke/re-flash all of them.
        // Management must arrive as a transaction signed by the owner (submitSignedTx).
        if (type == Transaction.Type.IOT_MANAGEMENT) {
            throw new IllegalArgumentException("Management actions must be submitted as a transaction signed by the device owner");
        }
        if (!allowIngress(deviceId)) {
            throw new RateLimitedException("Ingress rate limit exceeded for " + deviceId);
        }
        // [HC-013] Telemetry must be signed by the device's own registered key. Before, anyone able
        // to publish to the broker / CoAP endpoint could attribute readings to any device id.
        if (type == Transaction.Type.TELEMETRY) {
            com.hybrid.blockchain.lifecycle.DeviceReading reading =
                    com.hybrid.blockchain.lifecycle.DeviceReading.parse(payload);
            if (reading == null) {
                throw new IllegalArgumentException("Telemetry for " + deviceId
                        + " is not a valid device-signed reading (see DeviceReading)");
            }
            if (!deviceKnown(deviceId)) {   // [HC-122] this gateway may not have synced the activation yet
                hold(deviceId, payload);
                throw new QueuedException("Device " + deviceId + " is not active on this gateway yet: reading held for up to "
                        + HOLD_WINDOW_MS / 1000 + " s");
            }
            if (!reading.verify(blockchain.getState(), deviceId, System.currentTimeMillis())) {
                throw new IllegalArgumentException("Telemetry for " + deviceId
                        + " is not a valid device-signed reading (see DeviceReading)");
            }
        }
        return relay(type, deviceId, payload);
    }

    /** [HC-122] True if the device is ACTIVE with a registered key in this node's state. */
    private boolean deviceKnown(String deviceId) {
        return com.hybrid.blockchain.lifecycle.DeviceReading.registeredKey(blockchain.getState(), deviceId) != null
                && blockchain.getState().getLifecycleManager().isDeviceOperational(deviceId);
    }

    /** [HC-177] Readings held per claimed device id. */
    static final int MAX_HELD_PER_DEVICE = 20;

    /**
     * [HC-177] Only a device this gateway has evidence for is worth waiting for: one in its
     * lifecycle state (provisioned, not yet active here) or one whose PROVISION/ACTIVATE is pending
     * in its mempool. Any broker publisher used to fill the global queue with 1000 readings for
     * invented ids (a structural parse is all a held reading gets), and every real just-activated
     * device (the HC-122 case) was then refused for two block times.
     */
    private boolean worthHolding(String deviceId) {
        try {
            if (blockchain.getState().getLifecycleManager().getDeviceRecord(deviceId) != null) return true;
        } catch (RuntimeException notProvisioned) {
            // getDeviceRecord throws for an unknown id: fall through to the mempool
        }
        String quoted = "\"" + deviceId + "\"";
        for (Transaction t : blockchain.getMempool().toArray()) {
            if (t.getType() == Transaction.Type.IOT_MANAGEMENT && t.getData() != null
                    && new String(t.getData(), java.nio.charset.StandardCharsets.UTF_8).contains(quoted)) return true;
        }
        return false;
    }

    private synchronized void hold(String deviceId, byte[] payload) {
        if (!worthHolding(deviceId)) {
            throw new IllegalArgumentException("Unknown device " + deviceId
                    + ": not provisioned and no pending provisioning or activation on this gateway");
        }
        long sameDevice = held.stream().filter(h -> h.deviceId.equals(deviceId)).count();
        if (held.size() >= MAX_HELD || sameDevice >= MAX_HELD_PER_DEVICE) {
            throw new RateLimitedException("Too many readings held for devices this gateway does not know yet");
        }
        held.addLast(new Held(deviceId, payload, System.currentTimeMillis() + HOLD_WINDOW_MS));
        if (retrier == null) {
            retrier = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "iot-held-readings");
                t.setDaemon(true);
                return t;
            });
            retrier.scheduleWithFixedDelay(() -> {
                try {
                    retryPending(System.currentTimeMillis());
                } catch (Throwable t) {   // keep the periodic task alive
                    log.warn("Retrying held readings failed: {}", t.getMessage());
                }
            }, 5, 5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** [HC-122] Number of readings currently held. */
    public synchronized int pendingCount() {
        return held.size();
    }

    /**
     * [HC-122] Relays the held readings whose device is now known, drops the ones past their window.
     * Called every 5 s, and by tests with an explicit time.
     *
     * @return how many readings were relayed
     */
    public synchronized int retryPending(long nowMs) {
        int relayed = 0;
        for (java.util.Iterator<Held> it = held.iterator(); it.hasNext(); ) {
            Held h = it.next();
            if (nowMs > h.deadline) {
                log.warn("Dropping held reading of {}: the device did not become active within {} s", h.deviceId, HOLD_WINDOW_MS / 1000);
                it.remove();
                continue;
            }
            if (!deviceKnown(h.deviceId)) continue;
            it.remove();
            try {
                com.hybrid.blockchain.lifecycle.DeviceReading r = com.hybrid.blockchain.lifecycle.DeviceReading.parse(h.payload);
                if (r == null || !r.verify(blockchain.getState(), h.deviceId, System.currentTimeMillis())) {
                    log.warn("Dropping held reading of {}: not a valid device-signed reading", h.deviceId);
                    continue;
                }
                relay(Transaction.Type.TELEMETRY, h.deviceId, h.payload);
                relayed++;
            } catch (Exception e) {
                log.warn("Dropping held reading of {}: {}", h.deviceId, e.getMessage());
            }
        }
        return relayed;
    }

    /** Builds, signs and submits the node-signed transaction carrying a checked device message. */
    private String relay(Transaction.Type type, String deviceId, byte[] payload) throws Exception {
        // [HC-004] The sender must be the address of the key that signs. It used to be
        // Config.NODE_ID ("node-<millis>"), which is not an address, so Transaction.verify()
        // failed for every MQTT/CoAP reading and all IoT ingress was rejected.
        BigInteger privKey = Config.getNodePrivateKey();   // throws if no node key: unsigned txs are never valid
        byte[] pubKey = Crypto.derivePublicKey(privKey);
        String nodeAddr = Crypto.deriveAddress(pubKey);

        // [HC-108] the fee: built with none, every relayed reading was rejected once the base fee
        // reached its floor of 1 (after the first block)
        // [HC-156] ECDSA-signed: the node's address is "hb", for which an ML-DSA signature protects
        // nothing (HC-109 had added one only to satisfy the old rule, at 7x the size per reading)
        // [HC-110][HC-120] the node's next nonce (past its pending transactions), allocated and
        // submitted as one step across ALL of this node's adapters; [HC-104] admitted and gossiped
        Transaction tx = blockchain.submitOwnTransaction(nodeAddr, nonce -> new Transaction.Builder()
                .type(type)
                .from(nodeAddr)
                .to(deviceId)
                .amount(0)
                .fee(Blockchain.minimumFee(Math.max(1, blockchain.getCurrentBaseFee()), payload.length))   // [HC-145]
                .data(payload)
                .nonce(nonce)
                .sign(privKey, pubKey));
        log.info("Submitted {} tx {} for device {}", type, tx.getTxid(), deviceId);
        return tx.getTxid();
    }

    /**
     * [HC-064] Relays a transaction the client signed itself. Signature, nonce, fee and every
     * authorization rule are enforced by {@link Blockchain#addTransaction}; the rate limit is
     * per sender (a shared key let one client exhaust the ingress for everybody).
     *
     * @param expectedType required transaction type, or null for any
     */
    protected String submitSignedTx(byte[] payload, Transaction.Type expectedType) throws Exception {
        validatePayload(payload);
        Transaction tx = blockchain.deserializeTransaction(payload);
        if (tx == null || tx.getFrom() == null) {
            throw new IllegalArgumentException("Transaction must have a sender");
        }
        if (expectedType != null && tx.getType() != expectedType) {
            throw new IllegalArgumentException("Expected a " + expectedType + " transaction");
        }
        if (!allowIngress(tx.getFrom())) {
            throw new RateLimitedException("Ingress rate limit exceeded for " + tx.getFrom());
        }
        blockchain.submitTransaction(tx);   // [HC-104] admit and gossip
        log.info("Relayed signed {} tx {} from {}", tx.getType(), tx.getTxid(), tx.getFrom());
        return tx.getTxid();
    }
}
