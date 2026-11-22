package com.hybrid.blockchain.security;

import com.hybrid.blockchain.Crypto;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-Signature (MultiSig) Control System
 * 
 * Enables multiple parties to jointly control critical operations:
 * - Device ownership transfers
 * - Firmware updates
 * - Private data collection management
 * - Smart contract execution
 * 
 * Features:
 * - M-of-N signature schemes (e.g., 2-of-3, 3-of-5)
 * - Proposal and approval workflow
 * - Time-based expiration
 * - Signature verification
 */
public class MultiSigManager {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MultiSigManager.class);

    private final Map<String, Wallet> wallets;
    private final Map<String, Proposal> proposals;

    public MultiSigManager() {
        this.wallets = new ConcurrentHashMap<>();
        this.proposals = new ConcurrentHashMap<>();
    }

    /**
     * Create a multi-signature wallet (overload with generated ID)
     */
    public String createWallet(List<String> owners, int requiredSignatures) {
        String walletId = "ms_" + UUID.randomUUID().toString().substring(0, 8);
        createWallet(walletId, owners, requiredSignatures);
        return walletId;
    }

    /**
     * Create a multi-signature wallet
     * 
     * @param walletId           Unique wallet identifier
     * @param owners             List of owner addresses
     * @param requiredSignatures Number of signatures required (M in M-of-N)
     */
    public void createWallet(String walletId, List<String> owners, int requiredSignatures) {
        if (owners.size() < requiredSignatures) {
            throw new IllegalArgumentException("Required signatures cannot exceed number of owners");
        }
        if (requiredSignatures < 1) {
            throw new IllegalArgumentException("Required signatures must be at least 1");
        }

        Wallet wallet = new Wallet(walletId, owners, requiredSignatures);
        wallets.put(walletId, wallet);
    }

    /**
     * Create a proposal for multi-sig approval
     */
    public String proposeTransaction(String walletId, String type, byte[] data) {
        Map<String, Object> dataMap = new HashMap<>();
        dataMap.put("payload", data);
        ProposalType pType;
        try {
            pType = ProposalType.valueOf(type);
        } catch (Exception e) {
            pType = ProposalType.EXECUTE_CONTRACT;
        }
        return createProposal(walletId, pType, dataMap, System.currentTimeMillis() + 3600000);
    }

    /**
     * Create a proposal for multi-sig approval
     * 
     * @param walletId       Wallet that controls this operation
     * @param proposalType   Type of operation
     * @param data           Operation-specific data
     * @param expirationTime When proposal expires (Unix timestamp)
     * @return Proposal ID
     */
    public String createProposal(
            String walletId,
            ProposalType proposalType,
            Map<String, Object> data,
            long expirationTime) {
        Wallet wallet = wallets.get(walletId);
        if (wallet == null) {
            throw new IllegalArgumentException("Wallet not found: " + walletId);
        }

        String proposalId = generateProposalId(walletId, proposalType, data);
        Proposal proposal = new Proposal(
                proposalId,
                walletId,
                proposalType,
                data,
                expirationTime,
                wallet.getRequiredSignatures());

        proposals.put(proposalId, proposal);
        return proposalId;
    }

    /**
     * Sign a proposal (overload with provided signature)
     */
    public void signProposal(String proposalId, String signerAddress, byte[] signature) {
        // [MSIG-1] This overload stored the given bytes as an owner's approval WITHOUT verifying
        // them: an owner address plus 64 random bytes counted as a valid signature. A signature
        // cannot be checked without the signer's public key, so this form is refused.
        throw new UnsupportedOperationException(
                "signProposal(id, address, signature) cannot verify the signature; use "
                + "signProposal(id, address, publicKey, signature)");
    }

    /**
     * Records an externally produced approval after verifying it.
     *
     * @param publicKey compressed secp256k1 key whose address must equal {@code signerAddress}
     * @param signature signature over {@link Proposal#getSigningMessage()}
     */
    public void signProposal(String proposalId, String signerAddress, byte[] publicKey, byte[] signature) {
        Proposal proposal = proposals.get(proposalId);
        if (proposal == null) throw new IllegalArgumentException("Proposal not found: " + proposalId);

        if (proposal.isExpired()) {
            throw new IllegalStateException("Proposal has expired");
        }
        if (proposal.isExecuted()) {
            throw new IllegalStateException("Proposal already executed");
        }

        Wallet wallet = wallets.get(proposal.getWalletId());
        if (wallet == null || !wallet.isOwner(signerAddress)) {
            throw new SecurityException("Signer is not a wallet owner");
        }
        if (publicKey == null || !com.hybrid.blockchain.Crypto.deriveAddress(publicKey).equals(signerAddress)) {
            throw new SecurityException("Public key does not belong to " + signerAddress);
        }
        if (!com.hybrid.blockchain.Crypto.verify(proposal.getSigningMessage(), signature, publicKey)) {
            throw new SecurityException("Invalid signature from " + signerAddress);
        }
        if (proposal.hasSigned(signerAddress)) {
            throw new IllegalStateException("Already signed by this address");
        }

        proposal.addSignature(signerAddress, signature);
        
        if (proposal.hasEnoughSignatures()) {
            executeProposal(proposalId);
        }
    }

    /**
     * Sign a proposal
     * 
     * @param proposalId    Proposal to sign
     * @param signerAddress Address of signer
     * @param privateKey    Private key for signing
     * @param publicKey     Public key for verification
     */
    public void signProposal(
            String proposalId,
            String signerAddress,
            BigInteger privateKey,
            byte[] publicKey) {
        Proposal proposal = proposals.get(proposalId);
        if (proposal == null) {
            throw new IllegalArgumentException("Proposal not found: " + proposalId);
        }

        if (proposal.isExpired()) {
            throw new IllegalStateException("Proposal has expired");
        }

        if (proposal.isExecuted()) {
            throw new IllegalStateException("Proposal already executed");
        }

        Wallet wallet = wallets.get(proposal.getWalletId());
        if (!wallet.isOwner(signerAddress)) {
            throw new SecurityException("Signer is not a wallet owner");
        }

        if (proposal.hasSigned(signerAddress)) {
            throw new IllegalStateException("Already signed by this address");
        }

        // Create signature
        byte[] message = proposal.getSigningMessage();
        byte[] signature = Crypto.sign(message, privateKey);

        // Verify signature
        if (!com.hybrid.blockchain.Crypto.verify(message, signature, publicKey)) {
            throw new SecurityException("Invalid signature");
        }

        proposal.addSignature(signerAddress, signature);
    }

    /**
     * Check if proposal has enough signatures and can be executed
     */
    public boolean canExecute(String proposalId) {
        Proposal proposal = proposals.get(proposalId);
        if (proposal == null) {
            return false;
        }

        return !proposal.isExpired() &&
                !proposal.isExecuted() &&
                proposal.hasEnoughSignatures();
    }

    /**
     * Get proposal details
     */
    public Proposal getProposal(String proposalId) {
        return proposals.get(proposalId);
    }

    /**
     * Get wallet details
     */
    public Wallet getWallet(String walletId) {
        return wallets.get(walletId);
    }

    /**
     * Get all proposals for a wallet
     */
    public List<Proposal> getProposalsForWallet(String walletId) {
        List<Proposal> walletProposals = new ArrayList<>();
        for (Proposal proposal : proposals.values()) {
            if (proposal.getWalletId().equals(walletId)) {
                walletProposals.add(proposal);
            }
        }
        return walletProposals;
    }

    /**
     * Get statistics
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("totalWallets", wallets.size());
        stats.put("totalProposals", proposals.size());

        int activeProposals = 0;
        int executedProposals = 0;
        int expiredProposals = 0;

        for (Proposal proposal : proposals.values()) {
            if (proposal.isExecuted()) {
                executedProposals++;
            } else if (proposal.isExpired()) {
                expiredProposals++;
            } else {
                activeProposals++;
            }
        }

        stats.put("activeProposals", activeProposals);
        stats.put("executedProposals", executedProposals);
        stats.put("expiredProposals", expiredProposals);

        return stats;
    }

    private String generateProposalId(String walletId, ProposalType type, Map<String, Object> data) {
        String combined = walletId + type.name() + System.currentTimeMillis() + data.hashCode();
        return Crypto.bytesToHex(Crypto.hash(combined.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /**
     * Multi-Signature Wallet
     */
    public static class Wallet {
        private final String walletId;
        private final List<String> owners;
        private final int requiredSignatures;

        public Wallet(String walletId, List<String> owners, int requiredSignatures) {
            this.walletId = walletId;
            this.owners = new ArrayList<>(owners);
            this.requiredSignatures = requiredSignatures;
        }

        public boolean isOwner(String address) {
            return owners.contains(address);
        }

        public String getWalletId() {
            return walletId;
        }

        public List<String> getOwners() {
            return new ArrayList<>(owners);
        }

        public int getRequiredSignatures() {
            return requiredSignatures;
        }

        public int getThreshold() {
            return requiredSignatures;
        }

        public int getTotalOwners() {
            return owners.size();
        }
    }

    /**
     * Multi-Signature Proposal
     */
    public static class Proposal {
        private final String proposalId;
        private final String walletId;
        private final ProposalType proposalType;
        private final Map<String, Object> data;
        private final long expirationTime;
        private final int requiredSignatures;
        private final Map<String, byte[]> signatures;
        private boolean executed;

        public Proposal(
                String proposalId,
                String walletId,
                ProposalType proposalType,
                Map<String, Object> data,
                long expirationTime,
                int requiredSignatures) {
            this.proposalId = proposalId;
            this.walletId = walletId;
            this.proposalType = proposalType;
            this.data = new HashMap<>(data);
            this.expirationTime = expirationTime;
            this.requiredSignatures = requiredSignatures;
            this.signatures = new ConcurrentHashMap<>();
            this.executed = false;
        }

        /**
         * [HC-180] Domain-separated and length-prefixed, with byte[] values as their bytes. The
         * message appended each value with StringBuilder.append(Object): a byte[] payload became
         * "[B@<identity hash>", so the owners' signatures bound nothing about what is executed (and
         * the message differed between JVMs), and fields had no separators.
         */
        public byte[] getSigningMessage() {
            List<byte[]> parts = new ArrayList<>();
            parts.add(utf8(proposalId));
            parts.add(utf8(walletId));
            parts.add(utf8(proposalType.name()));
            List<String> keys = new ArrayList<>(data.keySet());
            Collections.sort(keys);
            for (String key : keys) {
                Object v = data.get(key);
                parts.add(utf8(key));
                parts.add(v instanceof byte[] ? (byte[]) v : utf8(String.valueOf(v)));
            }
            return Crypto.hashWithDomain("HYBRIDCHAIN-MULTISIG-PROPOSAL-v1", parts.toArray(new byte[0][]));
        }

        private static byte[] utf8(String s) {
            return (s == null ? "" : s).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        public void addSignature(String signer, byte[] signature) {
            signatures.put(signer, signature);
        }

        public boolean hasSigned(String address) {
            return signatures.containsKey(address);
        }

        public boolean hasEnoughSignatures() {
            return signatures.size() >= requiredSignatures;
        }

        public boolean isExpired() {
            return System.currentTimeMillis() > expirationTime;
        }

        public void markExecuted() {
            this.executed = true;
        }

        // Getters
        public String getProposalId() {
            return proposalId;
        }

        public String getWalletId() {
            return walletId;
        }

        public ProposalType getProposalType() {
            return proposalType;
        }

        public Map<String, Object> getData() {
            return new HashMap<>(data);
        }

        public long getExpirationTime() {
            return expirationTime;
        }

        public int getRequiredSignatures() {
            return requiredSignatures;
        }

        public int getCurrentSignatures() {
            return signatures.size();
        }

        public int getSignatureCount() {
            return signatures.size();
        }

        public boolean isExecuted() {
            return executed;
        }

        public Set<String> getSigners() {
            return new HashSet<>(signatures.keySet());
        }

        public byte[] getPayload() {
            Object payload = data.get("payload");
            if (payload instanceof byte[]) {
                return (byte[]) payload;
            }
            return new byte[0];
        }
    }

    public enum ProposalType {
        TRANSFER_OWNERSHIP,
        UPDATE_FIRMWARE,
        MODIFY_COLLECTION,
        EXECUTE_CONTRACT,
        ADD_WALLET_OWNER,
        REMOVE_WALLET_OWNER,
        CHANGE_THRESHOLD,
        REVOKE_DEVICE,
        EMERGENCY_STOP,
        GOV
    }

    private com.hybrid.blockchain.Blockchain blockchain;
    public void setBlockchain(com.hybrid.blockchain.Blockchain cb) { this.blockchain = cb; }

    public boolean executeProposal(String proposalId) {
        if (!canExecute(proposalId)) return false;
        Proposal proposal = proposals.get(proposalId);
        
        try {
            if (proposal.getProposalType() == ProposalType.GOV) {
                String metadata = new String(proposal.getPayload(), java.nio.charset.StandardCharsets.UTF_8);
                if (metadata.startsWith("ADD_VALIDATOR:")) {
                    // [HC-180] no longer applied: a proposal is node-local state, so this changed the
                    // consensus membership of ONE node (another leader schedule and quorum than every
                    // other node). The validator set is part of genesis (HC-154); changing it needs a
                    // replicated, on-chain mechanism, which does not exist yet.
                    log.warn("[MultiSig] ADD_VALIDATOR proposal {} not applied: validator-set changes are not "
                            + "node-local operations", proposal.getProposalId());
                }
                // [HC-086] PARAMETER_CHANGE used to write Config.TARGET_BLOCK_TIME_MS here: a
                // node-local proposal changing one node's network parameter. Parameters are final
                // and change only through a protocol upgrade (docs/design/PROTOCOL_UPGRADES.md).
            }
        } catch (Exception e) {
            return false;
        }

        proposal.markExecuted();
        return true;
    }
}
