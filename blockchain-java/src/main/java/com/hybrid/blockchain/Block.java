package com.hybrid.blockchain;

import java.nio.charset.StandardCharsets;
import java.util.List;

public class Block {

    public int index;
    public long timestamp;
    public String prevHash;
    public String getPreviousHash() { return prevHash; }
    public List<Transaction> transactions;
    public long nonce;
    public int difficulty;
    public String hash;
    public String stateRoot;
    public String txRoot;
    private String validatorId;
    private byte[] signature;
    private int blockSizeBytes;
    /**
     * [HC-046] The COMMIT signatures of a quorum for this block. NOT part of the hash: the
     * signers sign the hash. It travels with the block (gossip, storage, sync) so any node can
     * check that 2f+1 validators committed it, instead of trusting one leader signature.
     */
    private List<CommitSignature> commitCertificate;

    /** One validator's COMMIT vote: signature over PBFTMessage(COMMIT, view, index, hash, id). */
    public static class CommitSignature {
        public String validatorId;
        public long view;
        public String signature;   // hex

        public CommitSignature() {
        }

        public CommitSignature(String validatorId, long view, String signature) {
            this.validatorId = validatorId;
            this.view = view;
            this.signature = signature;
        }
    }

    public Block() {
    }

    public Block(int index, long timestamp, List<Transaction> transactions, String prevHash, int difficulty,
            String stateRoot) {
        this.index = index;
        this.timestamp = timestamp;
        this.transactions = transactions;
        this.prevHash = prevHash;
        this.nonce = 0;
        this.difficulty = difficulty;
        this.stateRoot = stateRoot;
        this.txRoot = calculateTxRoot();
        this.hash = calculateHash();
    }

    public String calculateTxRoot() {
        if (transactions == null || transactions.isEmpty()) {
            return Crypto.bytesToHex(new byte[32]);
        }
        List<byte[]> leaves = new java.util.ArrayList<>();
        for (Transaction tx : transactions) {
            leaves.add(Crypto.hash(tx.serializeCanonical()));
        }
        return Crypto.bytesToHex(MerkleTree.computeRoot(leaves));
    }

    /**
     * [HC-091] What the proposer signs: hashWithDomain("HYBRIDCHAIN-BLOCK-SIG-v1", blockHash,
     * validatorId). Before, the proposer signed the bare block hash (SHA-256 of the header): the
     * only signed structure without a domain tag, and the proposer id was not covered. Blocks below
     * {@link Config#BLOCK_SIG_V2_ACTIVATION_HEIGHT} keep the old form.
     */
    public byte[] signingDigest() {
        return signingDigest(Config.NETWORK_ID);
    }

    /**
     * [HC-129] The proposer's digest on network {@code networkId}: from
     * {@link Config#CHAIN_ID_SIG_ACTIVATION_HEIGHT} the network id is covered too, so a block
     * signed on a test network is not a valid proposal on production with the same keys.
     */
    public byte[] signingDigest(int networkId) {
        byte[] headerHash = Crypto.hash(serializeCanonical());
        if (index < Config.BLOCK_SIG_V2_ACTIVATION_HEIGHT) return headerHash;
        byte[] proposer = (validatorId == null ? "" : validatorId).getBytes(StandardCharsets.UTF_8);
        if (index < Config.CHAIN_ID_SIG_ACTIVATION_HEIGHT)
            return Crypto.hashWithDomain("HYBRIDCHAIN-BLOCK-SIG-v1", headerHash, proposer);
        return Crypto.hashWithDomain("HYBRIDCHAIN-BLOCK-SIG-v2", headerHash, proposer,
                java.nio.ByteBuffer.allocate(4).putInt(networkId).array());
    }

    /** [HC-091] Signs as proposer; set {@code validatorId} first (it is part of the signed digest). */
    public void sign(java.math.BigInteger privateKey) {
        if (validatorId == null) throw new IllegalStateException("set validatorId before signing a block");
        this.signature = Crypto.sign(signingDigest(), privateKey);
    }

    public String calculateHash() {
        return Crypto.bytesToHex(Crypto.hash(serializeCanonical()));
    }

    public byte[] serializeCanonical() {
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream dos = new java.io.DataOutputStream(baos);

            dos.writeInt(index);
            dos.writeLong(timestamp);

            byte[] ph = HexUtils.decode(prevHash);
            dos.writeInt(ph.length);
            dos.write(ph);

            dos.writeLong(nonce);
            dos.writeInt(difficulty);

            byte[] sr = HexUtils.decode(stateRoot);
            dos.writeInt(sr.length);
            dos.write(sr);

            byte[] tr = HexUtils.decode(txRoot);
            dos.writeInt(tr.length);
            dos.write(tr);

            dos.flush();
            return baos.toByteArray();
        } catch (java.io.IOException e) {
            throw new RuntimeException("Serialization failed", e);
        }
    }

    public void mine(int targetDifficulty, long maxNonce) {
        String targetPrefix = "0".repeat(Math.max(0, targetDifficulty));
        do {
            if (this.nonce >= maxNonce)
                throw new RuntimeException("Nonce limit exceeded");
            this.nonce++;
            this.hash = calculateHash();
        } while (!this.hash.startsWith(targetPrefix));
    }

    public boolean hasValidTransactions() {
        if (transactions == null) return true;
        for (Transaction tx : transactions) {
            if (!tx.verify())
                return false;
        }
        return true;
    }

    public int getIndex() {
        return index;
    }

    public String getHash() {
        return hash;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public String getPrevHash() {
        return prevHash;
    }

    public int getDifficulty() {
        return difficulty;
    }

    public long getNonce() {
        return nonce;
    }

    public List<Transaction> getTransactions() {
        return transactions;
    }

    public void setHash(String hash) {
        this.hash = hash;
    }

    public String getValidatorId() {
        return validatorId;
    }

    public void setValidatorId(String validatorId) {
        this.validatorId = validatorId;
    }

    public byte[] getSignature() {
        return signature;
    }

    public void setSignature(byte[] signature) {
        this.signature = signature;
    }

    public String getStateRoot() {
        return stateRoot;
    }

    public void setStateRoot(String stateRoot) {
        this.stateRoot = stateRoot;
        this.hash = calculateHash();
    }

    public String getTxRoot() {
        return txRoot;
    }

    public void setTxRoot(String txRoot) {
        this.txRoot = txRoot;
        this.hash = calculateHash();
    }

    public List<CommitSignature> getCommitCertificate() {
        return commitCertificate;
    }

    public void setCommitCertificate(List<CommitSignature> commitCertificate) {
        this.commitCertificate = commitCertificate;
    }

    public int getBlockSizeBytes() {
        return blockSizeBytes;
    }

    public void setBlockSizeBytes(int blockSizeBytes) {
        this.blockSizeBytes = blockSizeBytes;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
        this.hash = calculateHash();
    }

    public void setIndex(int index) {
        this.index = index;
        this.hash = calculateHash();
    }

    public void setPreviousHash(String prevHash) {
        this.prevHash = prevHash;
        this.hash = calculateHash();
    }
}
