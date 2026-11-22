package com.hybrid.blockchain;

import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hardware Abstraction Layer (HAL) for IoT peripherals.
 * In a real environment, this would interface with JNI/OS drivers.
 * Here it provides a deterministic mock interface for simulation.
 */
public class HardwareManager {
    private static final Logger log = LoggerFactory.getLogger(HardwareManager.class);
    private final Map<Long, Long> actuatorStates = new ConcurrentHashMap<>();
    private final List<DeferredAction> deferredQueue = Collections.synchronizedList(new ArrayList<>());

    public HardwareManager() {
        // [HC-058] actuators only: contracts read sensors from chain state (SensorReadings),
        // never from node-local hardware
        actuatorStates.put(100L, 0L); // Relay 100
    }

    public void queueActuator(String blockHash, long id, long value) throws Exception {
        if (!actuatorStates.containsKey(id)) {
            throw new Exception("Actuator ID " + id + " not found");
        }
        synchronized (deferredQueue) {   // [HC-152] bounded: the oldest entry goes first
            if (deferredQueue.size() >= MAX_DEFERRED) deferredQueue.remove(0);
            deferredQueue.add(new DeferredAction(blockHash, id, value));
        }
        log.info("[HAL] Queued deferred action for block {}: ID={} VAL={}", blockHash, id, value);
    }

    /** [HC-152] Bound on queued actions (simulation entries used to accumulate for ever). */
    static final int MAX_DEFERRED = 10_000;

    /**
     * Executes the actions queued for the block that became final and drops every other entry.
     *
     * <p>[HC-152] Entries queued by a block-building simulation (a temporary hash), by a pre-vote
     * execution, by a call that later reverted or by a rejected block never match an applied block,
     * and were never removed: one leaked entry per simulated actuator SYSCALL. Blocks still waiting
     * for finality keep theirs (see the two-argument form).
     */
    public void commitDeferredActions(String blockHash) {
        commitDeferredActions(blockHash, java.util.Set.of());
    }

    /**
     * Executes the actions of the block that just became final; keeps those of {@code awaiting}
     * (blocks applied but not final yet); drops the rest (HC-152).
     */
    public void commitDeferredActions(String blockHash, java.util.Set<String> awaiting) {
        log.info("[HAL] Attempting to commit for block: {}", blockHash);
        synchronized (deferredQueue) {
            java.util.Iterator<DeferredAction> it = deferredQueue.iterator();
            while (it.hasNext()) {
                DeferredAction action = it.next();
                if (action.getBlockHash().equals(blockHash)) {
                    actuatorStates.put(action.getDeviceId(), action.getValue());
                    log.info("[HAL] EXECUTED deferred action: {}", action);
                } else if (awaiting.contains(action.getBlockHash())) {
                    continue;   // its block is applied, waiting for finality
                }
                it.remove();
            }
        }
    }

    /** [HC-152] Actions waiting for their block (for tests and monitoring). */
    public int pendingActionCount() {
        return deferredQueue.size();
    }

    // Direct write for emergency/non-blockchain use
    public void writeActuator(long id, long value) throws Exception {
        if (!actuatorStates.containsKey(id)) {
            throw new Exception("Actuator ID " + id + " not found");
        }
        actuatorStates.put(id, value);
    }

    public long getActuatorState(long id) {
        return actuatorStates.getOrDefault(id, -1L);
    }

    /**
     * HSM (Hardware Security Module) integration for key management.
     */
    public byte[] signWithHSM(String keyAlias, byte[] data) throws Exception {
        // In production, this would use PKCS#11 or JAAS to talk to HSM
        log.info("[HSM] Signing with key: {}", keyAlias);
        return Crypto.hash(data); // Mock signature
    }

    /**
     * TEE (Trusted Execution Environment) for secure computation.
     */
    public byte[] executeSecureEnclave(byte[] encryptedCode, byte[] encryptedData) throws Exception {
        // In production, this would use Intel SGX or ARM TrustZone
        log.info("[TEE] Executing secure enclave computation");
        return new byte[0]; // Mock result
    }
}
