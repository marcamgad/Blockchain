package com.hybrid.blockchain.privacy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.hybrid.blockchain.Crypto;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Private Data Collection for confidential IoT data
 *
 * Allows authorized members to read/write encrypted data while maintaining
 * public commitments for integrity verification.
 *
 * <p>[HC-179] What is replicated (in {@code AccountState}) is only the member list and, per key, a
 * salted commitment {@link #commitment}. The collection key, the ciphertexts and the salts are
 * node-local ({@link PrivateDataVault}). Before: the raw key was serialised into the state next to
 * the ciphertext, encryption was AES-ECB (equal blocks visible, no integrity), and the "public hash"
 * was SHA-256 of the plaintext (a low-entropy value such as a reading could be guessed from it).
 * Data is now AES-256-GCM with a fresh 96-bit IV per write, bound to (collection, key).
 *
 * <p>Use cases:
 * - Private sensor readings (health data, location, etc.)
 * - Confidential device configurations
 * - Secure inter-device communication
 */
public class PrivateDataCollection {
    private static final Logger log = LoggerFactory.getLogger(PrivateDataCollection.class);

    private static final int IV_BYTES = 12, TAG_BITS = 128, SALT_BYTES = 32;

    private final String collectionId;
    private final List<String> authorizedMembers; // Addresses allowed to access
    private final Map<String, byte[]> publicHashes; // on-chain salted commitments
    private final PrivateDataVault vault = PrivateDataVault.NODE;

    /**
     * Create a new private data collection
     *
     * @param collectionId      Unique identifier
     * @param authorizedMembers List of addresses allowed to access
     */
    public PrivateDataCollection(String collectionId, List<String> authorizedMembers) {
        this.collectionId = collectionId;
        this.authorizedMembers = new ArrayList<>(authorizedMembers);
        this.publicHashes = new ConcurrentHashMap<>();
        vault.key(collectionId);
    }

    /** [HC-179] The on-chain value for one item: a salted, domain-separated commitment. */
    public static byte[] commitment(String collectionId, String key, byte[] salt, byte[] data) {
        return Crypto.hashWithDomain("HC-PDC-COMMIT-v1", utf8(collectionId), utf8(key), salt, data);
    }

    /** [HC-179] What a member signs to write {@code data} under {@code key}. */
    public static byte[] writeDigest(String collectionId, String key, byte[] data) {
        return Crypto.hashWithDomain("HC-PDC-WRITE-v1",
                Integer.toString(com.hybrid.blockchain.Config.NETWORK_ID).getBytes(StandardCharsets.UTF_8),
                utf8(collectionId), utf8(key), Crypto.hash(data));
    }

    /**
     * [HC-179] Authenticated write: the caller is the address of {@code callerPublicKey}, which must
     * have signed {@link #writeDigest}. The String-caller overload trusts its argument (the layer
     * calling it must have authenticated the caller).
     */
    public void writePrivateData(String key, byte[] data, byte[] callerPublicKey, byte[] signature) {
        if (callerPublicKey == null || signature == null
                || !Crypto.verify(writeDigest(collectionId, key, data), signature, callerPublicKey))
            throw new SecurityException("Write to " + collectionId + " is not signed by its caller");
        writePrivateData(key, data, Crypto.deriveAddress(callerPublicKey));
    }

    /**
     * Write private data (only authorized members)
     *
     * @param key    Data key
     * @param data   Raw data (will be encrypted)
     * @param caller Address of caller (already authenticated by the caller of this method)
     */
    public void writePrivateData(String key, byte[] data, String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Caller not authorized for collection: " + collectionId);
        }
        byte[] salt = PrivateDataVault.randomBytes(SALT_BYTES);
        vault.put(PrivateDataVault.slot(collectionId, key), encrypt(key, data, vault.key(collectionId)), salt);
        publicHashes.put(key, commitment(collectionId, key, salt, data));
        log.info("[PrivateData] Written to collection {} key: {}", collectionId, key);
    }

    /**
     * Read private data (only authorized members)
     *
     * @param key    Data key
     * @param caller Address of caller
     * @return Decrypted data
     */
    public byte[] readPrivateData(String key, String caller) {
        return readPrivateDataOptional(key, caller).orElse(null);
    }

    public Optional<byte[]> readPrivateDataOptional(String key, String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Caller not authorized for collection: " + collectionId);
        }
        byte[] encrypted = vault.ciphertext(PrivateDataVault.slot(collectionId, key));
        if (encrypted == null || !publicHashes.containsKey(key)) {
            return Optional.empty();
        }
        return Optional.of(decrypt(key, encrypted, vault.key(collectionId)));
    }

    /**
     * Verify data integrity against the on-chain commitment. Needs the salt, which this node holds
     * only if it holds the data: a non-member cannot test guesses against the commitment.
     */
    public boolean verifyDataIntegrity(String key, byte[] claimedData) {
        byte[] salt = vault.salt(PrivateDataVault.slot(collectionId, key));
        return salt != null && verifyDataIntegrity(key, claimedData, salt);
    }

    /** Verification by someone given the data and its salt by a member. */
    public boolean verifyDataIntegrity(String key, byte[] claimedData, byte[] salt) {
        byte[] publicHash = publicHashes.get(key);
        return publicHash != null && claimedData != null && salt != null
                && java.security.MessageDigest.isEqual(publicHash, commitment(collectionId, key, salt, claimedData));
    }

    /**
     * Get the public commitment for a key (anyone can access)
     */
    public byte[] getPublicHash(String key) {
        return publicHashes.get(key);
    }

    /**
     * Check if data exists
     */
    public boolean hasData(String key) {
        return publicHashes.containsKey(key);
    }

    /**
     * Add authorized member
     */
    public void addAuthorizedMember(String address, String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Only authorized members can add new members");
        }

        if (!authorizedMembers.contains(address)) {
            authorizedMembers.add(address);
            log.info("[PrivateData] Added member {} to collection {}", address, collectionId);
        }
    }

    /**
     * Remove authorized member. [HC-179] The collection is re-keyed (this node's data re-encrypted):
     * a removed member keeps the old key but cannot decrypt anything written or held from now on.
     */
    public void removeAuthorizedMember(String address, String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Only authorized members can remove members");
        }

        if (authorizedMembers.remove(address)) {
            SecretKey old = vault.key(collectionId);
            SecretKey fresh = vault.rotateKey(collectionId);
            for (String slot : vault.slotsOf(collectionId)) {
                String key = slot.substring(collectionId.length() + 1);
                vault.put(slot, encrypt(key, decrypt(key, vault.ciphertext(slot), old), fresh), vault.salt(slot));
            }
        }
        log.info("[PrivateData] Removed member {} from collection {}", address, collectionId);
    }

    /**
     * Check if address is authorized
     */
    public boolean isAuthorized(String address) {
        return authorizedMembers.contains(address);
    }

    /**
     * Get collection ID
     */
    public String getCollectionId() {
        return collectionId;
    }

    /**
     * Get authorized members (read-only)
     */
    public List<String> getAuthorizedMembers() {
        return new ArrayList<>(authorizedMembers);
    }

    /**
     * Get number of data items
     */
    public int getDataCount() {
        return publicHashes.size();
    }

    /**
     * Delete data
     */
    public void deleteData(String key, String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Caller not authorized for collection: " + collectionId);
        }

        vault.remove(PrivateDataVault.slot(collectionId, key));
        publicHashes.remove(key);
        log.info("[PrivateData] Deleted from collection {} key: {}", collectionId, key);
    }

    // Encryption/Decryption: AES-256-GCM, IV || ciphertext+tag, bound to (collection, key)

    private byte[] aad(String key) {
        return Crypto.hashWithDomain("HC-PDC-AAD-v1", utf8(collectionId), utf8(key));
    }

    private byte[] encrypt(String key, byte[] data, SecretKey k) {
        try {
            byte[] iv = PrivateDataVault.randomBytes(IV_BYTES);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(key));
            byte[] ct = cipher.doFinal(data);
            byte[] out = new byte[IV_BYTES + ct.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(ct, 0, out, IV_BYTES, ct.length);
            return out;
        } catch (Exception e) {
            throw new RuntimeException("Encryption failed", e);
        }
    }

    private byte[] decrypt(String key, byte[] encrypted, SecretKey k) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(TAG_BITS, encrypted, 0, IV_BYTES));
            cipher.updateAAD(aad(key));
            return cipher.doFinal(encrypted, IV_BYTES, encrypted.length - IV_BYTES);
        } catch (Exception e) {
            throw new RuntimeException("Decryption failed", e);
        }
    }

    private static byte[] utf8(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Export collection key (for sharing with new members, out of band)
     * Only authorized members can export
     */
    public byte[] exportKey(String caller) {
        if (!isAuthorized(caller)) {
            throw new SecurityException("Caller not authorized to export key");
        }
        return vault.key(collectionId).getEncoded();
    }

    /**
     * Create collection from existing key (a member's node importing a shared key)
     */
    public static PrivateDataCollection fromKey(
            String collectionId,
            List<String> authorizedMembers,
            byte[] keyBytes) {
        PrivateDataVault.NODE.importKey(collectionId, keyBytes);
        return new PrivateDataCollection(collectionId, authorizedMembers);
    }

    /** [HC-179] From replicated state: members and commitments only (the key is node-local). */
    public static PrivateDataCollection fromState(
            String collectionId,
            List<String> authorizedMembers,
            Map<String, byte[]> publicHashes) {
        PrivateDataCollection collection = new PrivateDataCollection(collectionId, authorizedMembers);
        collection.publicHashes.putAll(publicHashes);
        return collection;
    }

    /** On-chain commitments, sorted by key (deterministic state). */
    public Map<String, String> exportPublicHashesBase64() {
        Map<String, String> exported = new TreeMap<>();
        for (Map.Entry<String, byte[]> entry : publicHashes.entrySet()) {
            exported.put(entry.getKey(), Base64.getEncoder().encodeToString(entry.getValue()));
        }
        return exported;
    }

    /**
     * Get statistics
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("collectionId", collectionId);
        stats.put("authorizedMembers", authorizedMembers.size());
        stats.put("dataItems", publicHashes.size());
        return stats;
    }
}
