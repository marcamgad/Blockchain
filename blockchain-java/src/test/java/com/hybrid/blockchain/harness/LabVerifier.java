package com.hybrid.blockchain.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * IoT lab: an INDEPENDENT verifier of device-signed readings (TEST code).
 *
 * <p>Written from the wire specification, not from the production classes: it uses none of
 * {@code Crypto}, {@code HexUtils} or {@code DeviceReading}, only the JDK, Jackson and
 * BouncyCastle's raw ECDSA primitive. A reading on chain is accepted here iff:</p>
 * <ol>
 *   <li>the envelope is {@code {"deviceId","payload"(hex),"timestamp","signature"(hex, 64 bytes r||s)}};</li>
 *   <li>digest = SHA-256( "HC-IOT-READING-v1" || 0x00 || for each part: uint32_be(len) || part ),
 *       parts = deviceId (UTF-8), payload, timestamp (int64 big-endian);</li>
 *   <li>the signature verifies on secp256k1 against the device key the LAB generated (not the key
 *       the chain holds), with s in the lower half of the group order.</li>
 * </ol>
 * <p>The lab therefore checks the chain against ground truth it controls.</p>
 */
public final class LabVerifier {

    private static final X9ECParameters K1 = org.bouncycastle.asn1.sec.SECNamedCurves.getByName("secp256k1");
    private static final ECDomainParameters DOMAIN = new ECDomainParameters(K1.getCurve(), K1.getG(), K1.getN(), K1.getH());
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper JSON = new ObjectMapper();

    private LabVerifier() {
    }

    /** The parsed envelope, or null if {@code data} is not one. */
    public static JsonNode envelope(byte[] data) {
        try {
            JsonNode n = JSON.readTree(data);
            if (n == null || !n.isObject() || !n.has("deviceId") || !n.has("payload") || !n.has("timestamp") || !n.has("signature"))
                return null;
            return n;
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] digest(String deviceId, byte[] payload, long timestamp) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update("HC-IOT-READING-v1".getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        for (byte[] part : new byte[][]{deviceId.getBytes(StandardCharsets.UTF_8), payload,
                ByteBuffer.allocate(8).putLong(timestamp).array()}) {
            sha.update(ByteBuffer.allocate(4).putInt(part.length).array());
            sha.update(part);
        }
        return sha.digest();
    }

    /** True iff {@code envelope} is a reading of {@code deviceId} signed by {@code devicePubKey} (compressed). */
    public static boolean verify(JsonNode envelope, String deviceId, byte[] devicePubKey) {
        try {
            if (envelope == null || !deviceId.equals(envelope.get("deviceId").asText())) return false;
            byte[] payload = HEX.parseHex(envelope.get("payload").asText());
            byte[] sig = HEX.parseHex(envelope.get("signature").asText());
            if (sig.length != 64) return false;
            BigInteger r = new BigInteger(1, Arrays.copyOfRange(sig, 0, 32));
            BigInteger s = new BigInteger(1, Arrays.copyOfRange(sig, 32, 64));
            if (r.signum() <= 0 || s.signum() <= 0 || r.compareTo(DOMAIN.getN()) >= 0
                    || s.compareTo(DOMAIN.getN().shiftRight(1)) > 0) return false;   // low-S only
            ECDSASigner v = new ECDSASigner();
            v.init(false, new ECPublicKeyParameters(K1.getCurve().decodePoint(devicePubKey), DOMAIN));
            return v.verifySignature(digest(deviceId, payload, envelope.get("timestamp").asLong()), r, s);
        } catch (Exception e) {
            return false;
        }
    }
}
