package com.hybrid.blockchain.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.lifecycle.DeviceLifecycleManager;
import com.hybrid.blockchain.lifecycle.DeviceReading;
import com.hybrid.blockchain.security.QuantumResistantCrypto;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.coap.MediaTypeRegistry;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * IoT laboratory driver (TEST code, not shipped in the node jar). Runs the device-to-chain path
 * against a live harness network (validators + a GATEWAY node + an MQTT broker) and records one
 * JSON line per check. All telemetry is synthetic ({@code "synthetic":true} in every payload).
 *
 * <p>Steps: fund the gateway and the device owner from validator v1 → provision and activate the
 * fleet through IOT_MANAGEMENT transactions → devices publish signed readings over MQTT and CoAP →
 * adversarial readings → wait → verify on every validator with {@link LabVerifier}, against the
 * device keys the lab generated (ground truth), not the keys stored on chain.</p>
 *
 * <p>Negative checks are only meaningful when the positive control (L-1) passes; otherwise they
 * are recorded as BLOCKED, never as PASS.</p>
 *
 * <p>Configuration comes from the environment (keys are never command-line arguments):
 * LAB_VALIDATORS (comma-separated REST URLs), LAB_GATEWAY_REST, LAB_MQTT, LAB_COAP, LAB_FUNDER_KEY,
 * LAB_GATEWAY_KEY, LAB_MANUFACTURER_KEY, LAB_FLEET_SEED, LAB_DEVICES, LAB_OUT, LAB_BLOCK_S.</p>
 * <pre>java ... com.hybrid.blockchain.harness.IoTLabTool run | pubkey &lt;privHex&gt;</pre>
 */
public final class IoTLabTool {

    static {
        // Californium needs its configuration modules registered before a CoapClient exists
        // (CoAPAdapter does the same in its static block, which this tool never loads)
        org.eclipse.californium.core.config.CoapConfig.register();
        org.eclipse.californium.elements.config.UdpConfig.register();
        org.eclipse.californium.elements.config.SystemConfig.register();
    }

    static final String MANUFACTURER = "lab-mfr";
    static final String MODEL = "lab-sensor-v1";
    private final ObjectMapper m = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> validators;
    private final String v1, gatewayRest;
    private final PrintWriter out;
    private final long blockMs;
    private final Map<String, String> tokens = new HashMap<>();
    private final Map<String, Long> nextNonce = new HashMap<>();
    private final Map<String, KeyPair> mldsa = new HashMap<>();

    IoTLabTool(List<String> validators, String gatewayRest, PrintWriter out, long blockMs) {
        this.validators = validators;
        this.v1 = validators.get(0);
        this.gatewayRest = gatewayRest;
        this.out = out;
        this.blockMs = blockMs;
    }

    /** Lab device key i: SHA-256("HC-LAB-DEVICE-v1", seed, i) as a scalar. Lab only. */
    static BigInteger deviceKey(String fleetSeed, int i) {
        byte[] h = Crypto.hashWithDomain("HC-LAB-DEVICE-v1", fleetSeed, Integer.toString(i));
        return new BigInteger(1, h).mod(org.bouncycastle.asn1.sec.SECNamedCurves.getByName("secp256k1").getN().subtract(BigInteger.ONE)).add(BigInteger.ONE);
    }

    static String deviceId(int i) {
        return String.format("lab-dev-%04d", i);
    }

    // ---------------------------------------------------------------- REST helpers

    JsonNode get(String url) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
        return r.statusCode() == 200 ? m.readTree(r.body()) : null;
    }

    long height(String node) throws Exception {
        JsonNode h = get(node + "/api/v1/chain/height");
        return h == null ? -1 : h.get("height").asLong();
    }

    long baseFee() throws Exception {
        JsonNode f = get(v1 + "/api/v1/fee/estimate");
        return Math.max(1, f == null ? 1 : f.get("baseFee").asLong());
    }

    /** The account as {@code /accounts/{address}} reports it (needs a token for that address). */
    JsonNode account(BigInteger key) throws Exception {
        String addr = Crypto.deriveAddress(Crypto.derivePublicKey(key));
        if (!tokens.containsKey(addr)) tokens.put(addr, EquivocationEvidenceTool.login(http, m, v1, key));
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(v1 + "/api/v1/accounts/" + addr))
                .header("Authorization", "Bearer " + tokens.get(addr)).build(), HttpResponse.BodyHandlers.ofString());
        return m.readTree(r.body());
    }

    long committedNonce(BigInteger key) throws Exception {
        return account(key).path("nonce").asLong(0);
    }

    /** Submits a hybrid-signed transaction from {@code key} (nonces chained locally). Returns "code body". */
    String submit(BigInteger key, Transaction.Type type, String to, long amount, byte[] data) throws Exception {
        String addr = Crypto.deriveAddress(Crypto.derivePublicKey(key));
        long nonce = nextNonce.containsKey(addr) ? nextNonce.get(addr) : committedNonce(key) + 1;
        KeyPair pq = mldsa.computeIfAbsent(addr, a -> {
            try { return QuantumResistantCrypto.generateDilithiumKeyPair(3); } catch (Exception e) { throw new IllegalStateException(e); }
        });
        Transaction.Builder b = new Transaction.Builder().type(type).from(addr).to(to).amount(amount).fee(baseFee()).nonce(nonce);
        if (data != null) b.data(data);
        Transaction tx = b.signHybrid(key, Crypto.derivePublicKey(key), pq.getPrivate(), pq.getPublic());
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(v1 + "/api/v1/transactions/submit-signed"))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + tokens.get(addr))
                .POST(HttpRequest.BodyPublishers.ofByteArray(m.writeValueAsBytes(tx))).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 200) nextNonce.put(addr, nonce + 1);
        return r.statusCode() + " " + r.body();
    }

    boolean waitUntil(BooleanSupplier ok, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (ok.getAsBoolean()) return true;
            Thread.sleep(5_000);
        }
        return ok.getAsBoolean();
    }

    String deviceStatus(String node, String id) {
        try {
            JsonNode d = get(node + "/api/v1/iot/devices/" + id);
            return d == null ? "NONE" : d.get("status").asText();
        } catch (Exception e) {
            return "ERROR";
        }
    }

    void record(String check, String verdict, Object expected, Object actual, Map<String, Object> detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("check", check);
        line.put("verdict", verdict);
        line.put("expected", expected);
        line.put("actual", actual);
        line.put("time", java.time.Instant.now().toString());
        if (detail != null) line.put("detail", detail);
        try {
            String s = m.writeValueAsString(line);
            out.println(s);
            out.flush();
            System.out.println(verdict + " " + check + " " + s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every TELEMETRY transaction in blocks [from, to] on {@code node}: deviceId -> list of envelopes. */
    Map<String, List<JsonNode>> telemetryOnChain(String node, long from, long to) throws Exception {
        Map<String, List<JsonNode>> found = new HashMap<>();
        for (long h = from; h <= to; h++) {
            JsonNode b = get(node + "/api/v1/blocks/height/" + h);
            if (b == null) continue;
            for (JsonNode tx : b.path("transactions")) {
                if (!"TELEMETRY".equals(tx.path("type").asText())) continue;
                JsonNode data = tx.get("data");
                if (data == null || data.isNull()) continue;
                JsonNode env = LabVerifier.envelope(Base64.getDecoder().decode(data.asText()));
                found.computeIfAbsent(tx.path("to").asText(), k -> new ArrayList<>()).add(env);
            }
        }
        return found;
    }

    // ---------------------------------------------------------------- the lab

    @SuppressWarnings("unchecked")
    void run(BigInteger funder, BigInteger gateway, BigInteger manufacturer, String fleetSeed, int devices,
             String mqttUrl, String coapUrl) throws Exception {
        long start = height(v1);
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("validators", validators.size());
        env.put("devices", devices);
        env.put("startHeight", start);
        env.put("synthetic", true);
        record("L-setup", "INFO", null, null, env);

        // the owner of the whole fleet: one organisation, many devices (the realistic case)
        BigInteger owner = deviceKey(fleetSeed, 1_000_000);
        String ownerAddr = Crypto.deriveAddress(Crypto.derivePublicKey(owner));

        String gatewayAddr = Crypto.deriveAddress(Crypto.derivePublicKey(gateway));
        // 1. funding (ACCOUNT, pending-aware nonces: one block). v1 has only its block rewards so far:
        // give each of the two a third of them (fees are about 1 per transaction)
        long funds = account(funder).path("balance").asLong();
        long share = (funds - 4 * baseFee()) / 3;
        if (share < 4L * devices + 10)
            record("L-fund-budget", "INFO", "funder balance enough for " + devices + " devices", funds, null);
        String f1 = submit(funder, Transaction.Type.ACCOUNT, gatewayAddr, share, null);
        String f2 = submit(funder, Transaction.Type.ACCOUNT, ownerAddr, share, null);
        boolean funded = waitUntil(() -> {
            try {
                return account(owner).path("balance").asLong() > 0 && account(gateway).path("balance").asLong() > 0;
            } catch (Exception e) { return false; }
        }, blockMs * 4);
        record("L-fund", funded ? "PASS" : "FAIL", "gateway and owner funded", funded,
                Map.of("gateway", f1, "owner", f2));

        // 2. registration: PROVISION (manufacturer attestation) then ACTIVATE (device consent)
        List<String> ids = new ArrayList<>();
        Map<String, BigInteger> keys = new HashMap<>();
        Map<String, String> submitted = new LinkedHashMap<>();
        for (int i = 0; i < devices; i++) {
            String id = deviceId(i);
            BigInteger k = deviceKey(fleetSeed, i);
            ids.add(id);
            keys.put(id, k);
            byte[] pub = Crypto.derivePublicKey(k);
            byte[] msg = (id + MANUFACTURER + MODEL).getBytes(StandardCharsets.UTF_8);
            byte[] combined = new byte[msg.length + pub.length];
            System.arraycopy(msg, 0, combined, 0, msg.length);
            System.arraycopy(pub, 0, combined, msg.length, pub.length);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("action", "PROVISION");
            p.put("deviceId", id);
            p.put("manufacturer", MANUFACTURER);
            p.put("model", MODEL);
            p.put("devicePublicKey", HexUtils.encode(pub));
            p.put("manufacturerSignature", HexUtils.encode(Crypto.sign(Crypto.hash(combined), manufacturer)));
            submitted.put(id + "/PROVISION", submit(owner, Transaction.Type.IOT_MANAGEMENT, id, 0, m.writeValueAsBytes(p)));
        }
        waitUntil(() -> ids.stream().allMatch(id -> !"NONE".equals(deviceStatus(v1, id))), blockMs * 4);
        for (String id : ids) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("action", "ACTIVATE");
            a.put("deviceId", id);
            a.put("owner", ownerAddr);
            a.put("devicePublicKey", HexUtils.encode(Crypto.derivePublicKey(keys.get(id))));
            a.put("activationSignature", HexUtils.encode(Crypto.sign(DeviceLifecycleManager.activationDigest(id, ownerAddr), keys.get(id))));
            submitted.put(id + "/ACTIVATE", submit(owner, Transaction.Type.IOT_MANAGEMENT, id, 0, m.writeValueAsBytes(a)));
        }
        waitUntil(() -> ids.stream().allMatch(id -> "ACTIVE".equals(deviceStatus(v1, id))), blockMs * 4);
        Map<String, Object> status = new LinkedHashMap<>();
        int active = 0;
        for (String node : validators) {
            Map<String, Integer> counts = new HashMap<>();
            for (String id : ids) counts.merge(deviceStatus(node, id), 1, Integer::sum);
            status.put(node, counts);
            if (node.equals(v1)) active = counts.getOrDefault("ACTIVE", 0);
        }
        Map<String, Object> regDetail = new LinkedHashMap<>();
        regDetail.put("statusPerValidator", status);
        regDetail.put("submissions", submitted.entrySet().stream().limit(6).collect(java.util.stream.Collectors.toMap(
                Map.Entry::getKey, Map.Entry::getValue, (x, y) -> x, LinkedHashMap::new)));
        record("L-0 registration", active == devices ? "PASS" : "FAIL", devices + " ACTIVE", active + " ACTIVE", regDetail);

        // a device starts sending once ITS GATEWAY knows it is active: the gateway checks readings
        // against its own state, which can be a block behind the validators (finding HC-122)
        if (Boolean.parseBoolean(System.getenv().getOrDefault("LAB_SEND_EARLY", "false"))) {
            // [HC-122] send at once: readings of devices the gateway has not synced yet must be held, not lost
            long gwActive = ids.stream().filter(id -> "ACTIVE".equals(deviceStatus(gatewayRest, id))).count();
            record("L-0 devices send before their gateway has synced (LAB_SEND_EARLY)", "INFO", null,
                    gwActive + "/" + devices + " ACTIVE on the gateway when sending", null);
        } else {
            long gwWait = System.currentTimeMillis();
            boolean gwKnows = waitUntil(() -> ids.stream().allMatch(id -> "ACTIVE".equals(deviceStatus(gatewayRest, id))), blockMs * 3);
            record("L-0 gateway sees the registration", gwKnows ? "PASS" : "FAIL", devices + " ACTIVE on the gateway", gwKnows,
                    Map.of("waitedMs", System.currentTimeMillis() - gwWait));
        }

        // 3. readings: half over MQTT, half over CoAP; every device sends one valid reading
        long t0 = System.currentTimeMillis();
        long sendHeight = height(v1);
        Map<String, String> transport = new LinkedHashMap<>();
        Map<String, String> coapCodes = new LinkedHashMap<>();
        MqttClient mqtt = null;
        try {
            mqtt = new MqttClient(mqttUrl, "hc-lab-fleet-" + t0, new MemoryPersistence());
            MqttConnectOptions o = new MqttConnectOptions();
            o.setCleanSession(true);
            mqtt.connect(o);
        } catch (Exception e) {
            record("L-mqtt-connect", "FAIL", "connected to " + mqttUrl, e.getMessage(), null);
            mqtt = null;
        }
        CoapClient coap = new CoapClient(coapUrl + "/telemetry");
        coap.setTimeout(5_000L);
        for (int i = 0; i < devices; i++) {
            String id = ids.get(i);
            byte[] payload = ("{\"value\":" + (20 + i % 10) + "." + (i % 7) + ",\"synthetic\":true}").getBytes(StandardCharsets.UTF_8);
            byte[] reading = DeviceReading.sign(id, payload, t0 + i, keys.get(id)).toJson();
            if (i % 2 == 0 && mqtt != null) {
                MqttMessage msg = new MqttMessage(reading);
                msg.setQos(1);
                mqtt.publish("blockchain/iot/" + id + "/telemetry", msg);
                transport.put(id, "MQTT");
            } else {
                CoapResponse r = coap.post(reading, MediaTypeRegistry.APPLICATION_JSON);
                transport.put(id, "CoAP");
                coapCodes.put(id, r == null ? "timeout" : r.getCode() + " " + r.getResponseText());
            }
        }

        // 4. adversarial readings for device 0 (only meaningful if device 0's valid reading lands)
        String target = ids.get(0);
        BigInteger wrongKey = deviceKey(fleetSeed, 999_999);
        byte[] okPayload = "{\"value\":99.9,\"synthetic\":true}".getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> attacks = new LinkedHashMap<>();
        attacks.put("L-2 forged signature", DeviceReading.sign(target, okPayload, t0 + 50_000, wrongKey).toJson());
        String mod = new String(DeviceReading.sign(target, okPayload, t0 + 51_000, keys.get(target)).toJson(), StandardCharsets.UTF_8);
        attacks.put("L-3 modified payload", mod.replace(HexUtils.encode(okPayload), HexUtils.encode("{\"value\":0.1,\"synthetic\":true}".getBytes(StandardCharsets.UTF_8))).getBytes(StandardCharsets.UTF_8));
        byte[] stale = DeviceReading.sign(target, okPayload, t0 - 120_000, keys.get(target)).toJson();
        if (devices > 1)
            attacks.put("L-12 device B's reading published as device A", DeviceReading.sign(ids.get(1), okPayload, t0 + 52_000, keys.get(ids.get(1))).toJson());
        if (mqtt != null) {
            for (byte[] a : attacks.values()) {
                MqttMessage msg = new MqttMessage(a);
                msg.setQos(1);
                mqtt.publish("blockchain/iot/" + target + "/telemetry", msg);
            }
            MqttMessage late = new MqttMessage(stale);   // a late, older reading: valid history, must not win
            late.setQos(1);
            mqtt.publish("blockchain/iot/" + target + "/telemetry", late);
            mqtt.disconnect();
        }

        // 5. wait for inclusion, then verify on every validator against the lab's own keys
        long waitUntilHeight = sendHeight + 4;
        waitUntil(() -> { try { return height(v1) >= waitUntilHeight; } catch (Exception e) { return false; } }, blockMs * 7);
        long tip = height(v1);
        Map<String, Object> perNode = new LinkedHashMap<>();
        Map<String, List<JsonNode>> onV1 = null;
        for (String node : validators) {
            Map<String, List<JsonNode>> chain = telemetryOnChain(node, sendHeight, Math.min(tip, height(node)));
            if (node.equals(v1)) onV1 = chain;
            int verified = 0;
            for (String id : ids) {
                byte[] pub = Crypto.derivePublicKey(keys.get(id));
                if (chain.getOrDefault(id, List.of()).stream().anyMatch(e -> LabVerifier.verify(e, id, pub))) verified++;
            }
            perNode.put(node, verified);
        }
        int mqttOk = 0, coapOk = 0, mqttSent = 0, coapSent = 0;
        for (String id : ids) {
            byte[] pub = Crypto.derivePublicKey(keys.get(id));
            boolean ok = onV1.getOrDefault(id, List.of()).stream().anyMatch(e -> LabVerifier.verify(e, id, pub));
            if ("MQTT".equals(transport.get(id))) { mqttSent++; if (ok) mqttOk++; } else { coapSent++; if (ok) coapOk++; }
        }
        Map<String, Object> d1 = new LinkedHashMap<>();
        d1.put("verifiedReadingsPerValidator", perNode);
        d1.put("blocks", sendHeight + ".." + tip);
        d1.put("coapResponses", coapCodes.entrySet().stream().limit(3).collect(java.util.stream.Collectors.toMap(
                Map.Entry::getKey, Map.Entry::getValue, (x, y) -> x, LinkedHashMap::new)));
        boolean positive = mqttSent > 0 && mqttOk == mqttSent;
        record("L-1 valid reading via MQTT is included and independently verified", positive ? "PASS" : "FAIL",
                mqttSent + "/" + mqttSent, mqttOk + "/" + mqttSent, d1);
        record("L-1 valid reading via CoAP is included and independently verified", coapSent > 0 && coapOk == coapSent ? "PASS" : "FAIL",
                coapSent + "/" + coapSent, coapOk + "/" + coapSent, null);

        // negative checks: an attack reading is "accepted" if any envelope for the target on chain
        // carries its exact signature
        List<JsonNode> targetEnvs = onV1.getOrDefault(target, List.of());
        for (Map.Entry<String, byte[]> a : attacks.entrySet()) {
            String sig = m.readTree(a.getValue()).path("signature").asText();
            boolean onChain = targetEnvs.stream().anyMatch(e -> e != null && sig.equals(e.path("signature").asText()));
            if (!positive) record(a.getKey(), "BLOCKED", "not included", "positive control L-1 (MQTT) failed", null);
            else record(a.getKey(), onChain ? "FAIL" : "PASS", "not included", onChain ? "included" : "not included", null);
        }

        // L-5: an older reading may be stored (late delivery is history), but must not become the
        // contract-visible value: every validator still reports device 0's first reading (20.0 at t0)
        String staleSig = m.readTree(stale).path("signature").asText();
        boolean staleStored = targetEnvs.stream().anyMatch(e -> e != null && staleSig.equals(e.path("signature").asText()));
        Map<String, Object> seen = new LinkedHashMap<>();
        boolean allNewest = true;
        for (String node : validators) {
            JsonNode r = get(node + "/api/v1/devices/" + target + "/reading");
            seen.put(node, r == null ? "none" : r.path("milliValue").asLong() + "@" + r.path("readingTime").asLong());
            if (r == null || r.path("milliValue").asLong() != 20_000L || r.path("readingTime").asLong() != t0) allNewest = false;
        }
        Map<String, Object> d5 = new LinkedHashMap<>();
        d5.put("contractVisiblePerValidator", seen);
        d5.put("staleReadingStoredAsHistory", staleStored);
        if (!positive) record("L-5 an older reading does not overwrite the newer one", "BLOCKED", "20000@" + t0, "positive control L-1 (MQTT) failed", d5);
        else record("L-5 an older reading does not overwrite the newer one", allNewest ? "PASS" : "FAIL", "20000@" + t0, seen, d5);
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 2 && "pubkey".equals(args[0])) {
            System.out.println(HexUtils.encode(Crypto.derivePublicKey(new BigInteger(args[1], 16))));
            return;
        }
        Map<String, String> e = System.getenv();
        List<String> vals = List.of(e.get("LAB_VALIDATORS").split(","));
        try (PrintWriter out = new PrintWriter(new FileWriter(e.get("LAB_OUT"), StandardCharsets.UTF_8, true))) {
            IoTLabTool lab = new IoTLabTool(vals, e.get("LAB_GATEWAY_REST"), out, Long.parseLong(e.getOrDefault("LAB_BLOCK_S", "60")) * 1000);
            lab.run(new BigInteger(e.get("LAB_FUNDER_KEY"), 16), new BigInteger(e.get("LAB_GATEWAY_KEY"), 16), new BigInteger(e.get("LAB_MANUFACTURER_KEY"), 16),
                    e.get("LAB_FLEET_SEED"), Integer.parseInt(e.getOrDefault("LAB_DEVICES", "10")), e.get("LAB_MQTT"), e.get("LAB_COAP"));
        }
    }
}
