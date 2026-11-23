package com.hybrid.blockchain.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.lifecycle.DeviceLifecycleManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The device-to-chain path, end to end, through the mempool and the production block builder:
 * nothing is written into state by hand. Each test is the regression test of one finding of the
 * IoT validation audit (docs/audit/iot-validation-2026-10-25/03_FINDINGS.md).
 */
class IoTIngressPathTest {

    static final ObjectMapper M = new ObjectMapper();
    static final String MFR = "acme";
    static final String MODEL = "t1";
    static final TestKeyPair MAKER = new TestKeyPair(10701);
    static final TestKeyPair OWNER = new TestKeyPair(10702);

    static Map<String, byte[]> trustAcme() {
        return Map.of(MFR, MAKER.getPublicKey());
    }

    /** An owner-signed IOT_MANAGEMENT transaction with {@code body} as data. */
    static Transaction management(LedgerPoCFixture f, Map<String, Object> body, long nonce) throws Exception {
        return new Transaction.Builder().type(Transaction.Type.IOT_MANAGEMENT).from(OWNER.getAddress())
                .to((String) body.get("deviceId")).amount(0).fee(Math.max(1, f.chain.getCurrentBaseFee())).nonce(nonce)
                .data(M.writeValueAsBytes(body)).sign(OWNER.getPrivateKey(), OWNER.getPublicKey());
    }

    static Map<String, Object> provision(String deviceId, TestKeyPair device) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("action", "PROVISION");
        p.put("deviceId", deviceId);
        p.put("manufacturer", MFR);
        p.put("model", MODEL);
        p.put("devicePublicKey", HexUtils.encode(device.getPublicKey()));
        p.put("manufacturerSignature", HexUtils.encode(Crypto.sign(com.hybrid.blockchain.lifecycle.DeviceLifecycleManager.attestationDigest(deviceId, MFR, MODEL, device.getPublicKey(), true), MAKER.getPrivateKey())));
        return p;
    }

    /** PROVISION with an explicit PUF setting (the action's default is PUF-enabled). */
    static Map<String, Object> provision(String deviceId, TestKeyPair device, boolean puf) {
        Map<String, Object> p = provision(deviceId, device);
        p.put("pufEnabled", puf);
        // [HC-168] the attestation covers pufEnabled
        p.put("manufacturerSignature", HexUtils.encode(Crypto.sign(com.hybrid.blockchain.lifecycle.DeviceLifecycleManager.attestationDigest(
                deviceId, MFR, MODEL, device.getPublicKey(), puf), MAKER.getPrivateKey())));
        return p;
    }

    /** Provisions and activates {@code deviceId} through two blocks. */
    static void register(LedgerPoCFixture f, String deviceId, TestKeyPair device, Boolean puf) throws Exception {
        f.chain.addTransaction(management(f, puf == null ? provision(deviceId, device) : provision(deviceId, device, puf),
                f.chain.getNonce(OWNER.getAddress()) + 1));
        f.propose();
        f.chain.addTransaction(management(f, activate(deviceId, device), f.chain.getNonce(OWNER.getAddress()) + 1));
        f.propose();
        assertThat(status(f, deviceId)).isEqualTo("ACTIVE");
    }

    /** The gateway ingress action (MQTT and CoAP share it), as a transport would call it. */
    static String gatewaySubmit(com.hybrid.blockchain.api.AbstractIoTMessageAdapter a, String deviceId, byte[] payload) throws Exception {
        java.lang.reflect.Method m = com.hybrid.blockchain.api.AbstractIoTMessageAdapter.class
                .getDeclaredMethod("submitDeviceTx", Transaction.Type.class, String.class, byte[].class);
        m.setAccessible(true);
        try {
            return (String) m.invoke(a, Transaction.Type.TELEMETRY, deviceId, payload);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    static byte[] reading(String deviceId, TestKeyPair device, String value, long time) {
        return com.hybrid.blockchain.lifecycle.DeviceReading.sign(deviceId, value.getBytes(StandardCharsets.UTF_8), time,
                device.getPrivateKey()).toJson();
    }

    static String gatewayAddress() {
        return Crypto.deriveAddress(Crypto.derivePublicKey(com.hybrid.blockchain.Config.getNodePrivateKey()));
    }

    static Transaction pending(LedgerPoCFixture f, String txid) {
        return f.chain.getMempool().toArray().stream().filter(t -> t.getId().equals(txid)).findFirst().orElse(null);
    }

    static Map<String, Object> activate(String deviceId, TestKeyPair device) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("action", "ACTIVATE");
        a.put("deviceId", deviceId);
        a.put("owner", OWNER.getAddress());
        a.put("devicePublicKey", HexUtils.encode(device.getPublicKey()));
        a.put("activationSignature", HexUtils.encode(Crypto.sign(DeviceLifecycleManager.activationDigest(deviceId, OWNER.getAddress()),
                device.getPrivateKey())));
        return a;
    }

    static String status(LedgerPoCFixture f, String deviceId) {
        try {
            return f.chain.getState().getLifecycleManager().getDeviceRecord(deviceId).getStatus().name();
        } catch (Exception e) {
            return "NONE";
        }
    }

    @Test
    @DisplayName("[HC-168] DECOMMISSION is reachable; an unknown action is refused at admission")
    void decommissionAndUnknownActions() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            TestKeyPair device = new TestKeyPair(16801);
            register(f, "dev-dc", device, false);
            Map<String, Object> revoke = new LinkedHashMap<>(Map.of("action", "REVOKE", "deviceId", "dev-dc", "reason", "end of life"));
            f.chain.addTransaction(management(f, revoke, f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            assertThat(status(f, "dev-dc")).isEqualTo("REVOKED");
            Map<String, Object> decommission = new LinkedHashMap<>(Map.of("action", "DECOMMISSION", "deviceId", "dev-dc"));
            f.chain.addTransaction(management(f, decommission, f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            assertThat(status(f, "dev-dc")).isEqualTo("DECOMMISSIONED");

            Map<String, Object> typo = new LinkedHashMap<>(Map.of("action", "DECOMISSION", "deviceId", "dev-dc"));
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    f.chain.addTransaction(management(f, typo, f.chain.getNonce(OWNER.getAddress()) + 1)))
                    .hasMessageContaining("Unknown IoT action");
        }
    }

    @Test
    @DisplayName("[HC-107] a manufacturer in the genesis trust list lets a device be provisioned and activated through blocks")
    void genesisManufacturerEnablesRegistration() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            TestKeyPair device = new TestKeyPair(10703);

            f.chain.addTransaction(management(f, provision("dev-1", device), f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            assertThat(status(f, "dev-1")).isEqualTo("PROVISIONING");

            f.chain.addTransaction(management(f, activate("dev-1", device), f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            assertThat(status(f, "dev-1")).isEqualTo("ACTIVE");
        }
    }

    @Test
    @DisplayName("[HC-108][HC-156] a gateway-relayed reading pays the base fee, is ECDSA-signed and small, and becomes contract-visible")
    void gatewayReadingIsIncluded() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair device = new TestKeyPair(10801);
            register(f, "dev-8", device, false);
            assertThat(f.chain.getCurrentBaseFee()).as("after the first blocks the base fee is at its floor").isGreaterThanOrEqualTo(1);

            String txid = gatewaySubmit(new com.hybrid.blockchain.api.MQTTAdapter(f.chain), "dev-8",
                    reading("dev-8", device, "21.5", System.currentTimeMillis()));
            Transaction tx = pending(f, txid);
            assertThat(tx).as("admitted to the mempool").isNotNull();
            assertThat(tx.getFee()).as("[HC-108]").isGreaterThanOrEqualTo(f.chain.getCurrentBaseFee());
            assertThat(tx.verify()).as("[HC-156] a valid hb transaction").isTrue();
            assertThat(tx.getDilithiumSignature()).as("[HC-156] no unbound ML-DSA signature (7x the size)").isNull();

            Block b = f.propose();
            assertThat(b.getTransactions()).anyMatch(t -> t.getId().equals(txid));
            assertThat(f.chain.getState().getLatestReading(com.hybrid.blockchain.lifecycle.SensorReadings.sensorId("dev-8")))
                    .as("contract-visible value in milli-units").isEqualTo(21_500L);
        }
    }

    @Test
    @DisplayName("[HC-111] a device provisioned with the default (PUF on) can send gateway-relayed readings")
    void defaultPufDeviceCanRelay() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair device = new TestKeyPair(11101);
            register(f, "dev-11", device, null);   // PROVISION without "pufEnabled": the production default
            assertThat(f.chain.getState().getLifecycleManager().getDeviceRecord("dev-11").getPufNullifier()).as("PUF is on").isNotNull();

            com.hybrid.blockchain.api.MQTTAdapter gw = new com.hybrid.blockchain.api.MQTTAdapter(f.chain);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gatewaySubmit(gw, "dev-11",
                    reading("dev-11", new TestKeyPair(11102), "99", System.currentTimeMillis())))
                    .as("skipping the PUF gate does not skip the device signature").hasMessageContaining("device-signed");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> f.chain.validateTransaction(new Transaction.Builder()
                    .type(Transaction.Type.TELEMETRY).from(gatewayAddress()).to("dev-11").fee(5).nonce(f.chain.getNonce(gatewayAddress()) + 1)
                    .data(reading("dev-11", new TestKeyPair(11102), "99", System.currentTimeMillis()))
                    .sign(com.hybrid.blockchain.Config.getNodePrivateKey(), Crypto.derivePublicKey(com.hybrid.blockchain.Config.getNodePrivateKey()))))
                    .as("validators refuse it too").hasMessageContaining("not authorized");
            String txid = gatewaySubmit(gw, "dev-11", reading("dev-11", device, "7.25", System.currentTimeMillis()));
            assertThat(f.propose().getTransactions()).anyMatch(t -> t.getId().equals(txid));
            assertThat(f.chain.getState().getLatestReading(com.hybrid.blockchain.lifecycle.SensorReadings.sensorId("dev-11")))
                    .isEqualTo(7_250L);
        }
    }

    @Test
    @DisplayName("[HC-112] CoAP /telemetry accepts a device-signed reading and relays it")
    void coapAcceptsSignedReading() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair device = new TestKeyPair(11201);
            register(f, "dev-12", device, false);
            int port;
            try (java.net.DatagramSocket probe = new java.net.DatagramSocket(0)) { port = probe.getLocalPort(); }
            com.hybrid.blockchain.api.CoAPAdapter coap = new com.hybrid.blockchain.api.CoAPAdapter(f.chain, port);
            coap.start(true);
            try {
                org.eclipse.californium.core.CoapClient client = new org.eclipse.californium.core.CoapClient("coap://localhost:" + port + "/telemetry");
                client.setTimeout(5_000L);
                org.eclipse.californium.core.CoapResponse r = client.post(reading("dev-12", device, "3.5", System.currentTimeMillis()),
                        org.eclipse.californium.core.coap.MediaTypeRegistry.APPLICATION_JSON);
                assertThat(r).isNotNull();
                assertThat(r.getCode()).as(r.getResponseText()).isEqualTo(org.eclipse.californium.core.coap.CoAP.ResponseCode.CREATED);
                assertThat(pending(f, r.getResponseText().trim())).as("the reading is in the mempool").isNotNull();

                org.eclipse.californium.core.CoapResponse forged = client.post(reading("dev-12", new TestKeyPair(11202), "3.5",
                        System.currentTimeMillis()), org.eclipse.californium.core.coap.MediaTypeRegistry.APPLICATION_JSON);
                assertThat(forged.getCode()).isEqualTo(org.eclipse.californium.core.coap.CoAP.ResponseCode.BAD_REQUEST);
                client.shutdown();
            } finally {
                coap.stop();
            }
        }
    }

    @Test
    @DisplayName("[HC-110] several transactions of one sender in one block window: readings of two devices, two PROVISIONs")
    void severalPendingTransactionsPerSender() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair d1 = new TestKeyPair(11001), d2 = new TestKeyPair(11002);
            long n = f.chain.getNonce(OWNER.getAddress());
            Transaction p1 = management(f, provision("dev-a", d1, false), n + 1);
            Transaction p2 = management(f, provision("dev-b", d2, false), n + 2);
            f.chain.addTransaction(p1);
            f.chain.addTransaction(p2);   // second pending IOT_MANAGEMENT of the same owner
            f.propose();
            assertThat(status(f, "dev-a")).isEqualTo("PROVISIONING");
            assertThat(status(f, "dev-b")).isEqualTo("PROVISIONING");
            n = f.chain.getNonce(OWNER.getAddress());
            f.chain.addTransaction(management(f, activate("dev-a", d1), n + 1));
            f.chain.addTransaction(management(f, activate("dev-b", d2), n + 2));
            f.propose();

            com.hybrid.blockchain.api.MQTTAdapter gw = new com.hybrid.blockchain.api.MQTTAdapter(f.chain);
            long t = System.currentTimeMillis();
            String r1 = gatewaySubmit(gw, "dev-a", reading("dev-a", d1, "1.5", t));
            String r2 = gatewaySubmit(gw, "dev-b", reading("dev-b", d2, "2.5", t));
            Block b = f.propose();
            assertThat(b.getTransactions()).as("both readings in one block").anyMatch(x -> x.getId().equals(r1))
                    .anyMatch(x -> x.getId().equals(r2));
            assertThat(f.chain.getState().getLatestReading(com.hybrid.blockchain.lifecycle.SensorReadings.sensorId("dev-b"))).isEqualTo(2_500L);
        }
    }

    @Test
    @DisplayName("[HC-114] MQTT: a redelivered reading is relayed once; a retained one is not relayed")
    void mqttDropsRedeliveriesAndRetained() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair device = new TestKeyPair(11401);
            register(f, "dev-14", device, false);
            com.hybrid.blockchain.api.MQTTAdapter mqtt = new com.hybrid.blockchain.api.MQTTAdapter(f.chain);
            java.lang.reflect.Method h = com.hybrid.blockchain.api.MQTTAdapter.class
                    .getDeclaredMethod("handleMessage", String.class, byte[].class, boolean.class);
            h.setAccessible(true);
            byte[] r = reading("dev-14", device, "4.0", System.currentTimeMillis());
            String topic = "blockchain/iot/dev-14/telemetry";
            assertThat(h.invoke(mqtt, topic, r, false)).isEqualTo(com.hybrid.blockchain.api.MQTTAdapter.Outcome.SUBMITTED);
            assertThat(h.invoke(mqtt, topic, r, false)).as("QoS 1 redelivery").isEqualTo(com.hybrid.blockchain.api.MQTTAdapter.Outcome.DUPLICATE_DROPPED);
            assertThat(h.invoke(mqtt, topic, reading("dev-14", device, "4.1", System.currentTimeMillis()), true))
                    .isEqualTo(com.hybrid.blockchain.api.MQTTAdapter.Outcome.RETAINED_DROPPED);
            assertThat(f.propose().getTransactions().stream().filter(t -> t.getType() == Transaction.Type.TELEMETRY).count()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("[HC-120] MQTT and CoAP relaying at the same moment do not lose readings to a nonce race")
    void concurrentAdaptersShareOneNonceSequence() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            int devices = 6;
            TestKeyPair[] keys = new TestKeyPair[devices];
            long n = f.chain.getNonce(OWNER.getAddress());
            for (int i = 0; i < devices; i++) {
                keys[i] = new TestKeyPair(12001 + i);
                f.chain.addTransaction(management(f, provision("dev-r" + i, keys[i], false), ++n));
            }
            f.propose();
            for (int i = 0; i < devices; i++) f.chain.addTransaction(management(f, activate("dev-r" + i, keys[i]), ++n));
            f.propose();

            // two transports of one gateway node, as in a live gateway (found by the IoT lab run of 2026-10-25)
            com.hybrid.blockchain.api.AbstractIoTMessageAdapter mqtt = new com.hybrid.blockchain.api.MQTTAdapter(f.chain);
            com.hybrid.blockchain.api.AbstractIoTMessageAdapter coap = new com.hybrid.blockchain.api.CoAPAdapter(f.chain, 0);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            java.util.List<String> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            java.util.List<Thread> threads = new java.util.ArrayList<>();
            long t = System.currentTimeMillis();
            for (int i = 0; i < devices; i++) {
                final int d = i;
                final com.hybrid.blockchain.api.AbstractIoTMessageAdapter via = (i % 2 == 0) ? mqtt : coap;
                Thread th = new Thread(() -> {
                    try {
                        go.await();
                        gatewaySubmit(via, "dev-r" + d, reading("dev-r" + d, keys[d], d + ".5", t + d));
                    } catch (Exception e) {
                        errors.add("dev-r" + d + ": " + e.getMessage());
                    }
                });
                th.start();
                threads.add(th);
            }
            go.countDown();
            for (Thread th : threads) th.join(30_000);
            assertThat(errors).as("no reading refused").isEmpty();
            Block b = f.propose();
            assertThat(b.getTransactions().stream().filter(x -> x.getType() == Transaction.Type.TELEMETRY).count()).isEqualTo(devices);
        }
    }

    @Test
    @DisplayName("[HC-122] a reading for a device the gateway does not know yet is held and relayed once it does")
    void readingOfNotYetActiveDeviceIsHeld() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture(trustAcme())) {
            f.fund(OWNER.getAddress());
            f.fund(gatewayAddress());
            TestKeyPair device = new TestKeyPair(12201), known = new TestKeyPair(12202);
            register(f, "dev-k", known, false);
            // dev-h: provisioned, activation still on its way to this gateway (a block behind)
            f.chain.addTransaction(management(f, provision("dev-h", device, false), f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            com.hybrid.blockchain.api.MQTTAdapter gw = new com.hybrid.blockchain.api.MQTTAdapter(f.chain);
            long t = System.currentTimeMillis();

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gatewaySubmit(gw, "dev-h", reading("dev-h", device, "8.5", t)))
                    .isInstanceOf(com.hybrid.blockchain.api.AbstractIoTMessageAdapter.QueuedException.class);
            assertThat(gw.pendingCount()).isEqualTo(1);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gatewaySubmit(gw, "dev-k", reading("dev-k", device, "1", t)))
                    .as("a known device with a wrong signature is refused at once, not held").isInstanceOf(IllegalArgumentException.class);
            assertThat(gw.retryPending(System.currentTimeMillis())).as("still not active: nothing relayed").isZero();

            f.chain.addTransaction(management(f, activate("dev-h", device), f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            assertThat(gw.retryPending(System.currentTimeMillis())).isEqualTo(1);
            assertThat(gw.pendingCount()).isZero();
            f.propose();
            assertThat(f.chain.getState().getLatestReading(com.hybrid.blockchain.lifecycle.SensorReadings.sensorId("dev-h"))).isEqualTo(8_500L);

            // [HC-177] a device the gateway has no evidence for (never provisioned, nothing pending)
            // is refused at once: invented ids used to fill the hold queue
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gatewaySubmit(gw, "dev-never", reading("dev-never", device, "1", t)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unknown device");
            assertThat(gw.pendingCount()).isZero();

            // a held reading whose device never becomes active is dropped after the window
            TestKeyPair stalled = new TestKeyPair(12203);
            f.chain.addTransaction(management(f, provision("dev-p", stalled, false), f.chain.getNonce(OWNER.getAddress()) + 1));
            f.propose();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> gatewaySubmit(gw, "dev-p", reading("dev-p", stalled, "1", t)))
                    .isInstanceOf(com.hybrid.blockchain.api.AbstractIoTMessageAdapter.QueuedException.class);
            assertThat(gw.retryPending(System.currentTimeMillis() + com.hybrid.blockchain.api.AbstractIoTMessageAdapter.HOLD_WINDOW_MS + 1)).isZero();
            assertThat(gw.pendingCount()).isZero();
        }
    }

    @Test
    @DisplayName("[HC-107] TRUSTED_MANUFACTURERS: a malformed or duplicate entry stops the node instead of being skipped")
    void manufacturerListParsing() {
        String key = HexUtils.encode(MAKER.getPublicKey());
        assertThat(com.hybrid.blockchain.Config.parseManufacturers("acme:" + key + "; other:" + key)).containsOnlyKeys("acme", "other");
        assertThat(com.hybrid.blockchain.Config.parseManufacturers("")).isEmpty();
        for (String bad : new String[]{"acme", "acme:zz", ":" + key, "acme:" + key.substring(2), "acme:" + key + ";acme:" + key,
                "acme:04" + key.substring(2)}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.hybrid.blockchain.Config.parseManufacturers(bad))
                    .as(bad).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("[HC-107] the trust list is genesis state: different lists give different genesis blocks; none trusts nobody")
    void trustListIsConsensusState() throws Exception {
        try (LedgerPoCFixture a = new LedgerPoCFixture(trustAcme());
             LedgerPoCFixture b = new LedgerPoCFixture(Map.of(MFR, new TestKeyPair(10704).getPublicKey()));
             LedgerPoCFixture none = new LedgerPoCFixture()) {
            Block ga = a.chain.getChain().get(0), gb = b.chain.getChain().get(0), gn = none.chain.getChain().get(0);
            assertThat(ga.getHash()).isNotEqualTo(gb.getHash()).isNotEqualTo(gn.getHash());

            none.fund(OWNER.getAddress());
            none.chain.addTransaction(management(none, provision("dev-1", new TestKeyPair(10703)), none.chain.getNonce(OWNER.getAddress()) + 1));
            none.propose();
            assertThat(status(none, "dev-1")).as("no trusted manufacturer: PROVISION has no effect").isEqualTo("NONE");
        }
    }
}
