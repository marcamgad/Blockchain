package com.hybrid.blockchain.privacy;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [HC-179] The off-chain half of private data collections: collection keys, ciphertexts and the
 * salts of the on-chain commitments. It is node-local and never part of {@code AccountState}
 * (state, snapshots, checkpoints and the state root carry only members and salted commitments).
 * Before, the raw AES key was serialised next to the ciphertext into the replicated state, so every
 * node and every snapshot could decrypt everything.
 *
 * <p>One vault per JVM, shared by every copy of the state (a block simulation clones the state
 * through its JSON form, which no longer carries the key). It is held in memory: a node that
 * restarts must re-import collection keys ({@link PrivateDataCollection#fromKey}) and its data.
 */
final class PrivateDataVault {

    static final PrivateDataVault NODE = new PrivateDataVault();

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKey> keys = new ConcurrentHashMap<>();
    /** collectionId \0 key -> IV || AES-GCM ciphertext and tag */
    private final Map<String, byte[]> ciphertexts = new ConcurrentHashMap<>();
    /** collectionId \0 key -> salt of the on-chain commitment */
    private final Map<String, byte[]> salts = new ConcurrentHashMap<>();

    private PrivateDataVault() {
    }

    static String slot(String collectionId, String key) {
        return collectionId + '\0' + key;
    }

    SecretKey key(String collectionId) {
        return keys.computeIfAbsent(collectionId, id -> generateKey());
    }

    void importKey(String collectionId, byte[] raw) {
        keys.put(collectionId, new SecretKeySpec(raw.clone(), "AES"));
    }

    SecretKey rotateKey(String collectionId) {
        SecretKey k = generateKey();
        keys.put(collectionId, k);
        return k;
    }

    byte[] ciphertext(String slot) {
        return ciphertexts.get(slot);
    }

    byte[] salt(String slot) {
        return salts.get(slot);
    }

    void put(String slot, byte[] ciphertext, byte[] salt) {
        ciphertexts.put(slot, ciphertext);
        salts.put(slot, salt);
    }

    void remove(String slot) {
        ciphertexts.remove(slot);
        salts.remove(slot);
    }

    Iterable<String> slotsOf(String collectionId) {
        String prefix = collectionId + '\0';
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String s : ciphertexts.keySet()) if (s.startsWith(prefix)) out.add(s);
        return out;
    }

    static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static SecretKey generateKey() {
        try {
            KeyGenerator g = KeyGenerator.getInstance("AES");
            g.init(256, RANDOM);
            return g.generateKey();
        } catch (Exception e) {
            throw new IllegalStateException("Key generation failed", e);
        }
    }
}
