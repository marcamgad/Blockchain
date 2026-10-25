package com.hybrid.blockchain.api;

import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Transaction;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence;

import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * MQTT Adapter for IoT devices. Bridges MQTT topics to Blockchain transactions
 * through the shared {@link AbstractIoTMessageAdapter} ingress path (rate-limit,
 * validate, sign, submit).
 *
 * <p>[HC-114] Runs on GATEWAY nodes only (every node used to subscribe, so with a shared broker every
 * validator would have relayed every reading). The session is persistent (stable client id, file
 * persistence, QoS 1), so readings published while the gateway is disconnected are delivered when
 * it reconnects; they used to be lost (clean session, in-memory persistence). Retained messages
 * (a stale reading replayed on every reconnect) and exact redeliveries are dropped. Broker
 * credentials: MQTT_USERNAME / MQTT_PASSWORD; TLS: an {@code ssl://} MQTT_BROKER_URL (JVM trust
 * store). Messages are processed on the client's callback thread: with QoS 1 a slow chain slows
 * the broker's delivery instead of filling an unbounded queue.</p>
 */
public class MQTTAdapter extends AbstractIoTMessageAdapter {

    /** What happened to one message (for logs and tests). */
    public enum Outcome { SUBMITTED, QUEUED, REJECTED, RETAINED_DROPPED, DUPLICATE_DROPPED, IGNORED }

    private static final int DEDUP_CAPACITY = 10_000;
    private MqttClient client;
    private final String brokerUrl;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Set<String> seen = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>(1024, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > DEDUP_CAPACITY;
        }
    });

    public MQTTAdapter(Blockchain blockchain) {
        super(blockchain);
        this.brokerUrl = System.getProperty("MQTT_BROKER_URL",
                System.getenv().getOrDefault("MQTT_BROKER_URL", "tcp://localhost:1883"));
    }

    @Override
    public void start() throws MqttException {
        start(false);
    }

    /** Connects and subscribes on a GATEWAY node (or when {@code force}d, e.g. in tests). */
    public void start(boolean force) throws MqttException {
        if (!force && Config.NODE_ROLE != Config.NodeRole.GATEWAY) {
            log.info("Node role {} does not run MQTT ingress (GATEWAY only).", Config.NODE_ROLE);
            return;
        }
        // a stable id: the broker keeps this gateway's session (and its QoS 1 messages) across restarts
        String clientId = "hybridchain-gw-" + Crypto.deriveAddress(Crypto.derivePublicKey(Config.getNodePrivateKey()));
        client = new MqttClient(brokerUrl, clientId,
                new MqttDefaultFilePersistence(Paths.get(Config.STORAGE_PATH, "mqtt").toString()));
        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(false);
        options.setAutomaticReconnect(true);
        String user = System.getProperty("MQTT_USERNAME", System.getenv("MQTT_USERNAME"));
        String pass = System.getProperty("MQTT_PASSWORD", System.getenv("MQTT_PASSWORD"));
        if (user != null && !user.isBlank()) {
            options.setUserName(user);
            if (pass != null) options.setPassword(pass.toCharArray());
        }

        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                try {
                    // re-subscribe: with a persistent session the broker keeps it, but not across a lost session
                    client.subscribe(new String[]{"blockchain/iot/+/mgmt", "blockchain/iot/+/telemetry"}, new int[]{1, 1});
                } catch (MqttException e) {
                    log.warn("MQTT subscribe failed: {}", e.getMessage());
                }
            }

            @Override
            public void connectionLost(Throwable cause) {
                log.warn("MQTT connection lost: {}", cause.getMessage());
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                handleMessage(topic, message.getPayload(), message.isRetained());
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {}
        });

        try {
            client.connect(options);
            // Topics: blockchain/iot/<deviceId>/mgmt, blockchain/iot/<deviceId>/telemetry
            client.subscribe(new String[]{"blockchain/iot/+/mgmt", "blockchain/iot/+/telemetry"}, new int[]{1, 1});
            log.info("MQTT Adapter started, connected to broker: {} as {}", brokerUrl, clientId);
        } catch (MqttException e) {
            log.warn("MQTT Adapter failed to connect to broker at {}. Operating without MQTT: {}",
                    brokerUrl, e.getMessage());
        }
    }

    /** Handles one message. Never throws: a bad message must not kill the MQTT callback thread. */
    Outcome handleMessage(String topic, byte[] raw, boolean retained) {
        if (retained) {
            log.warn("Dropping retained MQTT message on {} (a stored, possibly stale message)", topic);
            return Outcome.RETAINED_DROPPED;
        }
        String digest = HexUtils.encode(Crypto.hash(raw == null ? new byte[0] : raw));
        synchronized (seen) {
            if (!seen.add(digest)) return Outcome.DUPLICATE_DROPPED;
        }
        try {
            log.info("Received MQTT message on topic: {}", topic);
            @SuppressWarnings("unchecked")
            Map<String, Object> data = mapper.readValue(raw, Map.class);
            String deviceId = extractDeviceId(topic, data);
            if (topic.endsWith("/mgmt")) {
                // [HC-064] payload is an owner-signed IOT_MANAGEMENT transaction
                submitSignedTx(raw, Transaction.Type.IOT_MANAGEMENT);
                return Outcome.SUBMITTED;
            } else if (topic.endsWith("/telemetry")) {
                submitDeviceTx(Transaction.Type.TELEMETRY, deviceId, raw);
                return Outcome.SUBMITTED;
            }
            return Outcome.IGNORED;
        } catch (QueuedException q) {
            // [HC-122] held until this gateway knows the device; a redelivery is still a duplicate
            log.info("MQTT reading on {} held: {}", topic, q.getMessage());
            return Outcome.QUEUED;
        } catch (Exception e) {
            // a rejected message may be resent after it becomes valid: forget it
            synchronized (seen) {
                seen.remove(digest);
            }
            log.warn("Error handling MQTT message on {}: {}", topic, e.getMessage());
            return Outcome.REJECTED;
        }
    }

    /** Prefer the device id embedded in the topic (blockchain/iot/&lt;deviceId&gt;/...), fall back to the payload. */
    private String extractDeviceId(String topic, Map<String, Object> data) {
        String[] parts = topic.split("/");
        if (parts.length >= 3 && !parts[2].isEmpty()) {
            return parts[2];
        }
        Object d = data.get("deviceId");
        return d != null ? String.valueOf(d) : null;
    }

    @Override
    public void stop() throws MqttException {
        if (client != null && client.isConnected()) {
            client.disconnect();
            log.info("MQTT Adapter stopped");
        }
    }
}
