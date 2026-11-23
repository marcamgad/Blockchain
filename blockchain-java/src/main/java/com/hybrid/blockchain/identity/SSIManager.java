package com.hybrid.blockchain.identity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class SSIManager {
    private static final Logger log = LoggerFactory.getLogger(SSIManager.class);

    private static final ObjectMapper mapper = new ObjectMapper();

    // On-chain DID registry: DID -> DID Document
    private Map<String, DecentralizedIdentifier> didRegistry;

    // Credential store: Subject DID -> List of VCs
    private Map<String, List<VerifiableCredential>> credentialStore;

    // Device ID to DID mapping for quick lookup
    private Map<String, String> deviceToDID;

    // Revoked DIDs
    private Set<String> revokedDIDs;

    // Delegation: Master DID -> Set of Delegate DIDs
    private Map<String, Set<String>> delegationMap;

    public void restore(SSIManager other) {
        SSIManager copy = SSIManager.fromMap(other.toJSON());
        this.didRegistry.clear();
        this.didRegistry.putAll(copy.didRegistry);
        this.credentialStore.clear();
        this.credentialStore.putAll(copy.credentialStore);
        this.deviceToDID.clear();
        this.deviceToDID.putAll(copy.deviceToDID);
        this.revokedDIDs.clear();
        this.revokedDIDs.addAll(copy.revokedDIDs);
    }

    public SSIManager() {
        this.didRegistry = new ConcurrentHashMap<>();
        this.credentialStore = new ConcurrentHashMap<>();
        this.deviceToDID = new ConcurrentHashMap<>();
        this.revokedDIDs = ConcurrentHashMap.newKeySet();
        this.delegationMap = new ConcurrentHashMap<>();
    }

    /**
     * Registers a new Decentralized Identifier (DID) with the provided metadata.
     * Overload for test/legacy use.
     */
    public String registerDID(String deviceId, byte[] publicKey, String owner) {
        return registerDID(deviceId, publicKey, owner, System.currentTimeMillis());
    }

    /**
     * Register a new DID for an IoT device
     */
    public String registerDID(String deviceId, byte[] publicKey, String owner, long timestamp) {
        if (deviceToDID.containsKey(deviceId)) {
            throw new IllegalStateException("Device " + deviceId + " already has a DID");
        }

        DecentralizedIdentifier didDoc = new DecentralizedIdentifier(deviceId, publicKey, owner, timestamp);
        String did = didDoc.getDid();

        didRegistry.put(did, didDoc);
        deviceToDID.put(deviceId, did);

        log.info("[SSI] Registered DID: {} for device: {}", did, deviceId);
        return did;
    }

    /**
     * Resolve a DID to its DID Document
     */
    public DecentralizedIdentifier resolveDID(String did) {
        if (did == null) return null;
        if (revokedDIDs.contains(did)) {
            throw new SecurityException("DID has been revoked: " + did);
        }

        DecentralizedIdentifier didDoc = didRegistry.get(did);
        if (didDoc == null) {
            throw new IllegalArgumentException("DID not found: " + did);
        }

        return didDoc;
    }

    /**
     * Get DID for a device ID
     */
    public String getDIDForDevice(String deviceId) {
        return deviceToDID.get(deviceId);
    }

    /**
     * Transfer ownership of a device with strict signature verification.
     */
    public void transferOwnership(String did, String newOwner, byte[] signature) {
        DecentralizedIdentifier didDoc = resolveDID(did);
        // Verification: Current owner must sign the intent to transfer
        // [HC-040] Signed digest binds BOTH the DID and the new owner (domain-separated,
        // length-prefixed). The old raw "transfer:<did>:<newOwner>" string was truncated to its
        // first 32 bytes by ECDSA, so the signature never covered newOwner.
        byte[] message = transferOwnershipDigest(did, newOwner);

        if (!didDoc.verifySignature(message, signature)) {
            throw new SecurityException("Invalid ownership transfer signature for " + did);
        }

        didDoc.setController(newOwner);
        log.info("[SSI] Transferred ownership of {} to {}", did, newOwner);
    }

    /**
     * Add a delegate to a DID. Delegates can perform actions on behalf of the master.
     */
    public void addDelegate(String masterDid, String delegateDid, byte[] masterSignature) {
        DecentralizedIdentifier masterDoc = resolveDID(masterDid);
        resolveDID(delegateDid);

        byte[] message = delegationDigest(masterDid, delegateDid);   // [HC-040]
        if (!masterDoc.verifySignature(message, masterSignature)) {
            throw new SecurityException("Invalid delegation signature from master " + masterDid);
        }

        delegationMap.computeIfAbsent(masterDid, k -> ConcurrentHashMap.newKeySet()).add(delegateDid);
        log.info("[SSI] Added delegate {} to master {}", delegateDid, masterDid);
    }

    public boolean isDelegate(String masterDid, String potentialDelegateDid) {
        Set<String> delegates = delegationMap.get(masterDid);
        return delegates != null && delegates.contains(potentialDelegateDid);
    }

    /**
     * Issue a Verifiable Credential to a device
     */
    public VerifiableCredential issueCredential(
            String issuerDID,
            String subjectDID,
            Map<String, Object> claims,
            BigInteger issuerPrivateKey,
            byte[] issuerPublicKey) {
        
        resolveDID(issuerDID);
        resolveDID(subjectDID);

        VerifiableCredential vc = new VerifiableCredential(issuerDID, subjectDID, claims);

        if (claims.containsKey("credentialType")) {
            vc.addType(claims.get("credentialType").toString());
        } else if (claims.containsKey("type")) {
            vc.addType(claims.get("type").toString());
        }

        if (claims.containsKey("expirationMs")) {
            long expirationMs = Long.parseLong(claims.get("expirationMs").toString());
            vc.setExpiration(expirationMs);
        }

        vc.sign(issuerPrivateKey, issuerPublicKey);
        credentialStore.computeIfAbsent(subjectDID, k -> new ArrayList<>()).add(vc);

        return vc;
    }

    /**
     * Verify a device has a specific credential type
     */
    public boolean hasCredential(String deviceDID, String credentialType) {
        List<VerifiableCredential> credentials = credentialStore.get(deviceDID);
        if (credentials == null) return false;

        return credentials.stream()
                .anyMatch(vc -> !vc.isExpired() && vc.getCredentialType().equals(credentialType));
    }

    /**
     * Get all credentials for a device
     */
    public List<VerifiableCredential> getCredentials(String deviceDID) {
        return credentialStore.getOrDefault(deviceDID, new ArrayList<>());
    }

    /**
     * Check if an address is the owner of a DID
     */
    public boolean isOwner(String did, String address) {
        try {
            DecentralizedIdentifier didDoc = resolveDID(did);
            return didDoc.getController().equals(address);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Get all DIDs owned by an address
     */
    public List<String> getDIDsOwnedBy(String address) {
        List<String> owned = new ArrayList<>();
        for (Map.Entry<String, DecentralizedIdentifier> entry : didRegistry.entrySet()) {
            if (entry.getValue().getController().equals(address)) {
                owned.add(entry.getKey());
            }
        }
        return owned;
    }

    /**
     * Verify a signature using a DID's public key
     */
    public boolean verifyDIDSignature(String did, byte[] message, byte[] signature) {
        try {
            DecentralizedIdentifier didDoc = resolveDID(did);
            return didDoc.verifySignature(message, signature);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Revoke a DID
     */
    public void revokeDID(String did, String reason) {
        revokeDIDInternal(did, reason);
    }

    /** [HC-145] Snapshot of one device's DID entries; the returned action restores them. */
    public Runnable checkpointDevice(String deviceId) {
        String did = deviceToDID.get(deviceId);
        DecentralizedIdentifier doc = did == null ? null : didRegistry.get(did);
        boolean revoked = did != null && revokedDIDs.contains(did);
        Set<String> revokedBefore = new HashSet<>(revokedDIDs);
        return () -> {
            String now = deviceToDID.get(deviceId);
            if (now != null && !now.equals(did)) {   // registered by the failed action
                didRegistry.remove(now);
                if (!revokedBefore.contains(now)) revokedDIDs.remove(now);
            }
            if (did == null) {
                deviceToDID.remove(deviceId);
            } else {
                deviceToDID.put(deviceId, did);
                if (doc != null) didRegistry.put(did, doc);
                if (revoked) revokedDIDs.add(did); else revokedDIDs.remove(did);
            }
        };
    }

    private void revokeDIDInternal(String did, String reason) {
        DecentralizedIdentifier didDoc = resolveDID(did);
        revokedDIDs.add(did);
        deviceToDID.remove(didDoc.getDeviceId());
        log.info("[SSI] Revoked DID: {} Reason: {}", did, reason);
    }

    /**
     * Check if a DID is revoked
     */
    public boolean isDIDRevoked(String did) {
        return revokedDIDs.contains(did);
    }

    /**
     * Restore state from a map (loaded from blockchain storage)
     */
    @SuppressWarnings("unchecked")
    public static SSIManager fromMap(Map<String, Object> json) {
        SSIManager manager = new SSIManager();
        if (json == null) return manager;

        try {
            // Restore DID registry
            if (json.containsKey("didRegistry")) {
                Map<String, Object> registryMap = (Map<String, Object>) json.get("didRegistry");
                for (Map.Entry<String, Object> entry : registryMap.entrySet()) {
                    DecentralizedIdentifier didDoc = mapper.convertValue(entry.getValue(), DecentralizedIdentifier.class);
                    manager.didRegistry.put(entry.getKey(), didDoc);
                }
            }

            // [HC-093] the persisted device -> DID map is authoritative. It used to be rebuilt from the
            // registry for EVERY DID, so a device whose DID was revoked (and unmapped) was mapped
            // again after a restart: a different state root, and different validity for
            // re-registering that device, on restarted nodes. Derive it only for data without it.
            if (json.containsKey("deviceToDID")) {
                Map<String, String> mappings = mapper.convertValue(json.get("deviceToDID"), new TypeReference<Map<String, String>>() {});
                manager.deviceToDID.putAll(mappings);
            } else {
                for (DecentralizedIdentifier didDoc : manager.didRegistry.values()) {
                    if (didDoc != null && didDoc.getDeviceId() != null && didDoc.getDid() != null) {
                        manager.deviceToDID.put(didDoc.getDeviceId(), didDoc.getDid());
                    }
                }
            }

            // Restore Credentials
            if (json.containsKey("credentialStore")) {
                Map<String, Object> storeMap = (Map<String, Object>) json.get("credentialStore");
                for (Map.Entry<String, Object> entry : storeMap.entrySet()) {
                    String jsonStr = mapper.writeValueAsString(entry.getValue());
                    List<VerifiableCredential> vcs = mapper.readValue(jsonStr, new TypeReference<List<VerifiableCredential>>() {});
                    manager.credentialStore.put(entry.getKey(), vcs);
                }
            }

            // Restore Revoked DIDs
            if (json.containsKey("revokedDIDs")) {
                List<String> revoked = (List<String>) json.get("revokedDIDs");
                manager.revokedDIDs.addAll(revoked);
            }

        } catch (Exception e) {
            log.error("[SSI] Failed to restore SSIManager state: {}", e.getMessage());
        }

        return manager;
    }

    /**
     * Serialize state for blockchain storage
     */
    public Map<String, Object> toJSON() {
        Map<String, Object> json = new HashMap<>();

        // Serialize DID registry (convert objects to maps for JSON generic storage)
        Map<String, Object> dids = new HashMap<>();
        for (Map.Entry<String, DecentralizedIdentifier> entry : didRegistry.entrySet()) {
            dids.put(entry.getKey(), entry.getValue());
        }
        json.put("didRegistry", dids);

        // Serialize credentials
        json.put("credentialStore", credentialStore);

        // Device to DID map
        json.put("deviceToDID", deviceToDID);

        // Revoked DIDs
        json.put("revokedDIDs", new ArrayList<>(new java.util.TreeSet<>(revokedDIDs)));   // [HC-090] sorted, not hash order

        return json;
    }

    /**
     * Get statistics
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("totalDIDs", didRegistry.size());
        stats.put("revokedDIDs", revokedDIDs.size());
        stats.put("activeDIDs", didRegistry.size() - revokedDIDs.size());
        int totalCredentials = credentialStore.values().stream().mapToInt(List::size).sum();
        stats.put("totalCredentials", totalCredentials);
        return stats;
    }

    /** The digest a DID controller signs to transfer ownership of {@code did} to {@code newOwner}. */
    public static byte[] transferOwnershipDigest(String did, String newOwner) {
        return com.hybrid.blockchain.Crypto.hashWithDomain("HC-SSI-TRANSFER-v1", did, newOwner);
    }

    /** The digest a master DID signs to delegate to {@code delegateDid}. */
    public static byte[] delegationDigest(String masterDid, String delegateDid) {
        return com.hybrid.blockchain.Crypto.hashWithDomain("HC-SSI-DELEGATE-v1", masterDid, delegateDid);
    }
}
