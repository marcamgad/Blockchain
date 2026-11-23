package com.hybrid.blockchain;

// FIX 6: Unified locking strategy — single ReentrantReadWriteLock over a TreeMap.
// Rationale: ConcurrentHashMap provides per-slot safety but compound operations
// (eviction + add, replacement check + insert) cannot be made atomic without an
// external lock. Using a single RWLock over a TreeMap gives atomic compound ops,
// deterministic iteration order, and avoids the confusion of two concurrency layers.

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

/**
 * Thread-safe transaction memory pool for HybridChain.
 *
 * <p>Locking contract:
 * <ul>
 *   <li><b>Write lock</b>: {@link #add}, {@link #tryAdd}, {@link #remove}, {@link #drain}, {@link #clear}</li>
 *   <li><b>Read lock</b>: {@link #getTop}, {@link #getReadyTransactions}, {@link #toArray}, {@link #size}</li>
 * </ul>
 * All compound invariants (replacement policy, eviction, nonce ordering) are
 * enforced atomically within the appropriate lock scope.
 */
public class Mempool {

    private final int maxSize;

    /** Sorted by txId for deterministic iteration; protected by {@link #rwLock}. */
    private final TreeMap<String, Transaction> map;

    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock.ReadLock  readLock  = rwLock.readLock();
    private final ReentrantReadWriteLock.WriteLock writeLock = rwLock.writeLock();

    // AUDIT-FIX: FIX-8 — volatile reference so Blockchain can wire in live state
    // for nonce-gap Sybil protection. Null-safe; check is skipped when unset.
    private volatile java.util.function.Supplier<AccountState> stateSupplier = null;

    /**
     * Wire in a fixed AccountState (tests). Production uses {@link #setStateSupplier}: Blockchain
     * replaces its state object on restart/rollback/fork, so a captured reference goes stale.
     */
    public void setStateRef(AccountState state) { this.stateSupplier = state == null ? null : () -> state; }

    /** [HC-027] Always read the CURRENT committed state for nonce-gap checks. */
    public void setStateSupplier(java.util.function.Supplier<AccountState> supplier) { this.stateSupplier = supplier; }

    // ── [HC-161, HC-162] per-entry metadata, kept in step with {@link #map} ──
    /** Canonical encoded size per tx id (transactions are immutable once signed). */
    private final Map<String, Integer> sizes = new HashMap<>();
    /** When each tx id was admitted to this pool (local clock, for expiry). */
    private final Map<String, Long> admittedAt = new HashMap<>();
    /** sender -> nonce -> tx id. */
    private final Map<String, TreeMap<Long, String>> bySender = new HashMap<>();

    /**
     * [HC-161] How long a transaction may wait without being included. A transaction whose
     * predecessor never arrives can never become ready, and used to stay for ever.
     */
    public static final long TX_TTL_MS = 60L * 60 * 1000;
    /** [HC-162] A replacement must pay at least this much more (per cent of the replaced fee, and at least 1). */
    public static final int REPLACEMENT_BUMP_PERCENT = 10;

    private void putEntry(Transaction tx) {
        map.put(tx.getId(), tx);
        sizes.put(tx.getId(), Math.max(1, tx.serializeCanonical().length));
        admittedAt.put(tx.getId(), System.currentTimeMillis());
        // [HC-176] a UTXO spend has no nonce: it is not in the per-sender nonce index
        if (tx.getFrom() != null && tx.getType() != Transaction.Type.UTXO)
            bySender.computeIfAbsent(tx.getFrom(), k -> new TreeMap<>()).put(tx.getNonce(), tx.getId());
    }

    private Transaction removeEntry(String id) {
        Transaction tx = map.remove(id);
        sizes.remove(id);
        admittedAt.remove(id);
        if (tx != null && tx.getFrom() != null && tx.getType() != Transaction.Type.UTXO) {
            TreeMap<Long, String> nonces = bySender.get(tx.getFrom());
            if (nonces != null) {
                nonces.remove(tx.getNonce(), id);
                if (nonces.isEmpty()) bySender.remove(tx.getFrom());
            }
        }
        return tx;
    }

    /** [HC-162] Fee per canonical byte, from the cached size: no re-encoding per comparison. */
    private double feeDensity(Transaction tx) {
        Integer size = sizes.get(tx.getId());
        return (double) tx.getFee() / (size != null ? size : Math.max(1, tx.serializeCanonical().length));
    }

    /**
     * [HC-161] Drops every entry that can no longer be included: its nonce is already committed (by
     * another transaction: a replacement that reached other nodes first, or a superseded one), or it
     * waited longer than {@link #TX_TTL_MS}. Called after each applied block.
     *
     * @return the number of entries dropped
     */
    public int purgeStale(AccountState committed, long now) {
        writeLock.lock();
        try {
            List<String> stale = new ArrayList<>();
            for (Transaction tx : map.values()) {
                boolean used = committed != null && tx.getFrom() != null && tx.getType() != Transaction.Type.UTXO
                        && tx.getNonce() <= committed.getNonce(tx.getFrom());
                Long at = admittedAt.get(tx.getId());
                if (used || (at != null && now - at > TX_TTL_MS)) stale.add(tx.getId());
            }
            stale.forEach(this::removeEntry);
            return stale.size();
        } finally {
            writeLock.unlock();
        }
    }

    /** [HC-162] The pending transactions of one sender, by nonce (a copy), without scanning the pool. */
    public List<Transaction> pendingFrom(String sender) {
        readLock.lock();
        try {
            TreeMap<Long, String> nonces = bySender.get(sender);
            List<Transaction> out = new ArrayList<>();
            if (nonces != null) for (String id : nonces.values()) out.add(map.get(id));
            return out;
        } finally {
            readLock.unlock();
        }
    }

    public Mempool(int maxSize) {
        this.maxSize = maxSize > 0 ? maxSize : 1000;
        this.map = new TreeMap<>();
    }

    public Mempool() {
        this(1000);
    }

    // ── Write operations ──────────────────────────────────────────────────────

    /**
     * Adds a transaction to the mempool, enforcing all replacement and eviction
     * policies atomically.
     *
     * @param tx the transaction to add
     * @return {@code true} if the transaction was accepted
     * @throws IllegalArgumentException if the transaction is invalid, already present,
     *                                  has a stale timestamp, is a low-fee replacement,
     *                                  or the pool is full with a better transaction present
     */
    public boolean add(Transaction tx) {
        writeLock.lock();
        try {
            return addInternal(tx);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Attempts to add a transaction within the given timeout, returning {@code false}
     * if the write lock cannot be acquired in time. Useful for callers that cannot
     * block indefinitely (e.g., network ingest handlers).
     *
     * @param tx        the transaction to add
     * @param timeoutMs maximum milliseconds to wait for the write lock
     * @return {@code true} if accepted; {@code false} if the lock timed out
     * @throws IllegalArgumentException if the transaction fails validation checks
     * @throws InterruptedException     if the calling thread is interrupted while waiting
     */
    public boolean tryAdd(Transaction tx, long timeoutMs) throws InterruptedException {
        if (!writeLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
            return false;
        }
        try {
            return addInternal(tx);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Removes a transaction by ID. Protected by write lock so it cannot race
     * with concurrent {@link #add} calls.
     *
     * @param txid the transaction ID to remove
     */
    public void remove(String txid) {
        writeLock.lock();
        try {
            removeEntry(txid);
        } finally {
            writeLock.unlock();
        }
    }

    public List<Transaction> drain(int n) {
        writeLock.lock();
        try {
            List<Transaction> top = topInternal(n);
            for (Transaction tx : top) {
                removeEntry(tx.getId());
            }
            return top;
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Removes the specified transactions from the pool.
     *
     * @param txs the transactions to remove
     */
    public void drain(Collection<Transaction> txs) {
        if (txs == null) return;
        writeLock.lock();
        try {
            for (Transaction tx : txs) {
                removeEntry(tx.getId());
            }
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Clears all pending transactions.
     */
    public void clear() {
        writeLock.lock();
        try {
            map.clear();
            sizes.clear();
            admittedAt.clear();
            bySender.clear();
        } finally {
            writeLock.unlock();
        }
    }

    // ── Read operations ───────────────────────────────────────────────────────

    /**
     * Returns (without removing) the top {@code n} transactions by fee density.
     *
     * @param n maximum number of transactions to return
     * @return ordered list (highest fee-density first)
     */
    public List<Transaction> getTop(int n) {
        readLock.lock();
        try {
            return topInternal(n);
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Returns up to {@code n} transactions that are sequentially ready to execute
     * given the current committed {@link AccountState} (nonce continuity enforced).
     *
     * @param n     maximum transactions to return
     * @param state the current committed account state (used for nonce lookup)
     * @return list of ready transactions, ordered by fee density
     */
    public List<Transaction> getReadyTransactions(int n, AccountState state) {
        readLock.lock();
        try {
            // Group transactions by sender and sort by nonce
            Map<String, List<Transaction>> bySender = new HashMap<>();
            List<Transaction> systemTxs = new ArrayList<>();
            
            for (Transaction tx : map.values()) {
                if (tx.getFrom() == null || tx.getType() == Transaction.Type.UTXO) {   // [HC-176] no nonce: ready now
                    systemTxs.add(tx);
                } else {
                    bySender.computeIfAbsent(tx.getFrom(), k -> new ArrayList<>()).add(tx);
                }
            }

            for (List<Transaction> txs : bySender.values()) {
                txs.sort(Comparator.comparingLong(Transaction::getNonce));
            }

            // Fee-density comparator for the priority queue
            Comparator<Transaction> feeDensityComp = Comparator.<Transaction>comparingDouble(this::feeDensity).reversed();   // [HC-162]

            PriorityQueue<Transaction> candidateQueue = new PriorityQueue<>(feeDensityComp);
            Map<String, Integer> senderNextIndex = new HashMap<>();

            // Initial candidates for each sender (must be baseNonce + 1)
            for (Map.Entry<String, List<Transaction>> entry : bySender.entrySet()) {
                String sender = entry.getKey();
                List<Transaction> txs = entry.getValue();
                long baseNonce = state.getNonce(sender);
                
                for (int i = 0; i < txs.size(); i++) {
                    if (txs.get(i).getNonce() == baseNonce + 1) {
                        candidateQueue.add(txs.get(i));
                        senderNextIndex.put(sender, i + 1);
                        break;
                    }
                }
            }
            
            // All system transactions are immediately ready
            candidateQueue.addAll(systemTxs);

            List<Transaction> ready = new ArrayList<>();
            while (!candidateQueue.isEmpty() && ready.size() < n) {
                Transaction tx = candidateQueue.poll();
                ready.add(tx);

                if (tx.getFrom() != null) {
                    String sender = tx.getFrom();
                    int nextIdx = senderNextIndex.getOrDefault(sender, -1);
                    List<Transaction> txs = bySender.get(sender);
                    if (nextIdx != -1 && nextIdx < txs.size()) {
                        Transaction nextTx = txs.get(nextIdx);
                        if (nextTx.getNonce() == tx.getNonce() + 1) {
                            candidateQueue.add(nextTx);
                            senderNextIndex.put(sender, nextIdx + 1);
                        }
                    }
                }
            }
            return ready;
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Returns a snapshot of all transactions currently in the pool.
     *
     * @return defensive copy of all pending transactions
     */
    public List<Transaction> toArray() {
        readLock.lock();
        try {
            return new ArrayList<>(map.values());
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Returns the current number of pending transactions.
     *
     * @return pool size
     */
    public int size() {
        readLock.lock();
        try {
            return map.size();
        } finally {
            readLock.unlock();
        }
    }

    /** [HC-163] A pending transaction by id, or null (no scan). */
    public Transaction get(String txid) {
        readLock.lock();
        try {
            return map.get(txid);
        } finally {
            readLock.unlock();
        }
    }

    public boolean contains(String txid) {
        readLock.lock();
        try {
            return map.containsKey(txid);
        } finally {
            readLock.unlock();
        }
    }

    public int getSize() {
        return size();
    }

    // ── Internal helpers (caller must hold the appropriate lock) ──────────────

    private boolean addInternal(Transaction tx) {
        if (tx == null || tx.getId() == null)
            throw new IllegalArgumentException("Invalid tx");
        // [HC-016] the mempool only holds sender-signed transactions
        if (tx.getFrom() == null)
            throw new IllegalArgumentException("system transactions are not accepted into the mempool");
        long now = System.currentTimeMillis();
        if (Math.abs(now - tx.getTimestamp()) > 1000L * 60 * 60 * 24)
            throw new IllegalArgumentException("Transaction too old");
        if (map.containsKey(tx.getId()))
            throw new IllegalArgumentException("tx already in mempool");

        // AUDIT-FIX: FIX-8 — Sybil nonce-gap rejection (prevents mempool flooding)
        java.util.function.Supplier<AccountState> sup = this.stateSupplier;
        AccountState snap = sup == null ? null : sup.get();
        if (snap != null && tx.getFrom() != null && tx.getNonce() > 0) {
            long currentNonce = snap.getNonce(tx.getFrom());
            if (tx.getNonce() > currentNonce + Config.MAX_NONCE_GAP) {
                throw new IllegalArgumentException(
                    "nonce gap exceeds maximum: tx.nonce=" + tx.getNonce()
                    + " currentNonce=" + currentNonce
                    + " maxGap=" + Config.MAX_NONCE_GAP);
            }
        }

        // Nonce replacement: evict same-sender/same-nonce tx only if the new fee is meaningfully
        // higher. [HC-162] by the per-sender index (was a full scan), and with a minimum bump: a
        // +1 replacement re-triggered the scan at almost no cost.
        TreeMap<Long, String> senderNonces = bySender.get(tx.getFrom());
        String sameNonceId = senderNonces == null ? null : senderNonces.get(tx.getNonce());
        Transaction existing = sameNonceId == null ? null : map.get(sameNonceId);
        if (existing != null && existing.getType() == Transaction.Type.ACCOUNT && tx.getType() == Transaction.Type.ACCOUNT) {
            long bump = Math.max(1, existing.getFee() * REPLACEMENT_BUMP_PERCENT / 100);
            if (tx.getFee() < existing.getFee() + bump)
                throw new IllegalArgumentException("Replacement fee too low (needs at least " + (existing.getFee() + bump) + ")");
            removeEntry(sameNonceId);
        }

        // Eviction: remove the lowest-fee-density tx when pool is full
        if (map.size() >= maxSize) {
            String worstId = null;
            double worstFeePerByte = Double.MAX_VALUE;
            for (Map.Entry<String, Transaction> entry : map.entrySet()) {
                Transaction etx = entry.getValue();
                double feePerByte = feeDensity(etx);   // [HC-162] cached size
                if (feePerByte < worstFeePerByte) {
                    worstFeePerByte = feePerByte;
                    worstId = entry.getKey();
                }
            }
            double newFeePerByte = (double) tx.getFee() / Math.max(1, tx.serializeCanonical().length);
            if (newFeePerByte <= worstFeePerByte)
                throw new IllegalArgumentException("mempool full and fee too low");
            if (worstId != null)
                removeEntry(worstId);
        }

        putEntry(tx);
        return true;
    }

    private List<Transaction> topInternal(int n) {
        return map.values().stream()
                .sorted(Comparator.<Transaction>comparingDouble(this::feeDensity).reversed())   // [HC-162]
                .limit(n)
                .collect(Collectors.toList());
    }
}
