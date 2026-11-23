package com.hybrid.blockchain;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.iq80.leveldb.*;
import org.fusesource.leveldbjni.JniDBFactory;
import org.iq80.leveldb.impl.Iq80DBFactory;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Collections;

public class Storage implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Storage.class);
    public static class Checkpoint {
        private int blockHeight;
        private String blockHash;
        private String stateRoot;
        private String utxoRoot;

        public Checkpoint() {}
        public Checkpoint(int blockHeight, String blockHash, String stateRoot, String utxoRoot) {
            this.blockHeight = blockHeight;
            this.blockHash = blockHash;
            this.stateRoot = stateRoot;
            this.utxoRoot = utxoRoot;
        }
        public int getBlockHeight() { return blockHeight; }
        public String getBlockHash() { return blockHash; }
        public String getStateRoot() { return stateRoot; }
        public String getUtxoRoot() { return utxoRoot; }
        public void setBlockHeight(int blockHeight) { this.blockHeight = blockHeight; }
        public void setBlockHash(String blockHash) { this.blockHash = blockHash; }
        public void setStateRoot(String stateRoot) { this.stateRoot = stateRoot; }
        public void setUtxoRoot(String utxoRoot) { this.utxoRoot = utxoRoot; }
    }


    private final DB db;

    // [HC-089] One atomic write batch per block. While a batch is open on a thread, that thread's
    // writes go into it and reach the disk together (sync) at commitBatch(), or not at all.
    // Thread-local, so REST or adapter threads writing at the same time are not swept into it.
    private final ThreadLocal<WriteBatch> batch = new ThreadLocal<>();
    private final ThreadLocal<java.util.Set<String>> batchCacheKeys = new ThreadLocal<>();
    /** Read-your-writes for the batch's own thread (the LRU cache may evict a batched value). */
    private final ThreadLocal<Map<String, Object>> batchValues = new ThreadLocal<>();
    private static final Object DELETED = new Object();

    /**
     * [HC-160] Every database access holds the read side; {@link #close()} takes the write side. The
     * closed flag was a check-then-use: close() during a REST read inside db.get or an iterator was a
     * use-after-close in the LevelDB JNI binding (a process crash, not an exception).
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock dbGuard = new java.util.concurrent.locks.ReentrantReadWriteLock();

    private interface DbAction<T> {
        T run() throws Exception;
    }

    private <T> T guarded(DbAction<T> action) throws Exception {
        dbGuard.readLock().lock();
        try {
            ensureOpen();
            return action.run();
        } finally {
            dbGuard.readLock().unlock();
        }
    }

    /** [HC-160] Holds the read side for an iterator's lifetime (declare it before the iterator). */
    private final class IterationGuard implements AutoCloseable {
        IterationGuard() {
            dbGuard.readLock().lock();
            try {
                ensureOpen();
            } catch (RuntimeException e) {
                dbGuard.readLock().unlock();
                throw e;
            }
        }

        @Override
        public void close() {
            dbGuard.readLock().unlock();
        }
    }

    private <T> T guardedUnchecked(DbAction<T> action) {
        try {
            return guarded(action);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public void beginBatch() {
        ensureOpen();
        if (batch.get() != null) throw new IllegalStateException("a write batch is already open on this thread");
        batch.set(guardedUnchecked(db::createWriteBatch));
        batchCacheKeys.set(new java.util.HashSet<>());
        batchValues.set(new HashMap<>());
    }

    /** Writes everything since {@link #beginBatch} atomically, with a synchronous disk write. */
    public void commitBatch() throws IOException {
        WriteBatch b = batch.get();
        if (b == null) return;
        Map<String, Object> written = batchValues.get();
        try {
            try {
                guarded(() -> { db.write(b, new WriteOptions().sync(true)); return null; });
                // [HC-159] the batch is on disk: only now do other threads see its values
                if (written != null) {
                    for (Map.Entry<String, Object> e : written.entrySet()) {
                        if (e.getValue() == DELETED) cache.remove(e.getKey());
                        else cache.put(e.getKey(), e.getValue());
                    }
                }
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        } finally {
            batch.remove();
            batchCacheKeys.remove();
            batchValues.remove();
            b.close();
        }
    }

    /** Drops everything since {@link #beginBatch}, including the cache entries it touched. */
    public void abortBatch() {
        WriteBatch b = batch.get();
        if (b == null) return;
        java.util.Set<String> touched = batchCacheKeys.get();
        batch.remove();
        batchCacheKeys.remove();
        batchValues.remove();
        if (touched != null) touched.forEach(cache::remove);
        try { b.close(); } catch (IOException ignored) { }
    }

    private void dbPut(String cacheKey, byte[] key, byte[] value, WriteOptions options) {
        WriteBatch b = batch.get();
        if (b != null) {
            b.put(key, value);
            batchCacheKeys.get().add(cacheKey);
        } else if (options != null) {
            guardedUnchecked(() -> { db.put(key, value, options); return null; });   // [HC-160]
        } else {
            guardedUnchecked(() -> { db.put(key, value); return null; });
        }
    }

    private void dbDelete(String cacheKey, byte[] key) {
        WriteBatch b = batch.get();
        if (b != null) {
            b.delete(key);
            batchCacheKeys.get().add(cacheKey);
        } else {
            guardedUnchecked(() -> { db.delete(key); return null; });   // [HC-160]
        }
    }
    private final ObjectMapper mapper;
    private final Map<String, Object> cache;
    private final SecretKeySpec aesKey;
    private final String dbPath;
    private static final int GCM_IV_LENGTH = 12;
    private static final int GCM_TAG_LENGTH = 128; // in bits
    private final SecureRandom secureRandom = new SecureRandom();
    private volatile boolean closed = false;

    public Storage(String dbPath, byte[] aesKeyBytes) throws IOException {
        if (aesKeyBytes.length != 16 && aesKeyBytes.length != 24 && aesKeyBytes.length != 32) {
            throw new IllegalArgumentException("AES key must be 16, 24, or 32 bytes");
        }

        this.mapper = new ObjectMapper();
        this.cache = Collections.synchronizedMap(new LinkedHashMap<String, Object>(512, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                return size() > 512;
            }
        });
        this.aesKey = new SecretKeySpec(aesKeyBytes, "AES");

        this.dbPath = dbPath != null ? dbPath : "data";
        File folder = new File(this.dbPath);
        folder.mkdirs();

        Options options = new Options();
        options.createIfMissing(true);

        DBFactory factory;
        try {
            JniDBFactory.factory.pushMemoryPool(1048576);
            JniDBFactory.factory.popMemoryPool();
            factory = JniDBFactory.factory;
        } catch (Throwable t) {
            factory = Iq80DBFactory.factory;
        }
        this.db = factory.open(folder, options);
    }

    // Fallback constructor (dev / testing)
    public Storage(String dbPath) throws IOException {
      this(dbPath, Config.STORAGE_AES_KEY);
    }
    
    public String getDbPath() {
        return this.dbPath;
    }

    /**
     * [HC-041] AES-GCM with the storage key as Additional Authenticated Data. Before, a record
     * encrypted for one key decrypted cleanly under any other key, so anyone with write access to
     * the data directory could move records around (e.g. copy an old snapshot or a different meta
     * value over the current one) without knowing the encryption key.
     */
    private byte[] encrypt(byte[] data, String storedKey) throws Exception {
        byte[] iv = new byte[GCM_IV_LENGTH];
        secureRandom.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec spec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, spec);
        cipher.updateAAD(aad(storedKey));
        byte[] ciphertext = cipher.doFinal(data);
        byte[] encrypted = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, encrypted, 0, iv.length);
        System.arraycopy(ciphertext, 0, encrypted, iv.length, ciphertext.length);
        return encrypted;
    }

    private byte[] decrypt(byte[] data, String storedKey) throws Exception {
        if (data == null || data.length < GCM_IV_LENGTH) throw new IllegalArgumentException("Invalid encrypted data");
        byte[] iv = new byte[GCM_IV_LENGTH];
        System.arraycopy(data, 0, iv, 0, GCM_IV_LENGTH);
        byte[] ciphertext = new byte[data.length - GCM_IV_LENGTH];
        System.arraycopy(data, GCM_IV_LENGTH, ciphertext, 0, ciphertext.length);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec spec = new GCMParameterSpec(GCM_TAG_LENGTH, iv);
        cipher.init(Cipher.DECRYPT_MODE, aesKey, spec);
        cipher.updateAAD(aad(storedKey));
        return cipher.doFinal(ciphertext);
    }

    public void put(String key, Object value) {
        ensureOpen();
        if (key == null) return;
        try {
            // [HC-159] inside an open batch the value is visible to this thread only, and reaches the
            // shared cache when the batch commits: other threads used to read uncommitted values
            Map<String, Object> pending = batchValues.get();
            if (pending != null) pending.put(key, value);
            else cache.put(key, value);
            byte[] json = mapper.writeValueAsBytes(value);
            byte[] encrypted = encrypt(json, secureKey(key));
            dbPut(key, bytes(secureKey(key)), encrypted, null);
        } catch (Exception e) {
            throw new RuntimeException("Failed to store encrypted value", e);
        }
    }

    public <T> T get(String key, Class<T> clazz) {
        ensureOpen();
        if (key == null) return null;
        Map<String, Object> pending = batchValues.get();
        if (pending != null && pending.containsKey(key)) {
            Object v = pending.get(key);
            return v == DELETED ? null : sameType(v, clazz);
        }
        // [HC-159] one lookup: containsKey then get raced with an eviction (null for a key on disk)
        Object cached = cache.get(key);
        if (cached != null) return sameType(cached, clazz);
        try {
            String sk = secureKey(key);
            if (sk == null) return null;
            byte[] encrypted = guarded(() -> db.get(bytes(sk)));   // [HC-160]
            if (encrypted == null) return null;
            byte[] decrypted = decrypt(encrypted, sk);
            T value = mapper.readValue(decrypted, clazz);
            cache.put(key, value);
            return value;
        } catch (Exception e) {
            throw new RuntimeException("Failed to load encrypted value", e);
        }
    }

    /**
     * [HC-159] A cached value has the type it was stored with (a Long, a Block); the disk path
     * returns what Jackson decodes for {@code clazz} (an Integer for a small number). Callers saw
     * different types on a cache hit and a miss; a cached value of another type is converted the
     * way the disk path would decode it.
     */
    private <T> T sameType(Object v, Class<T> clazz) {
        if (v == null || clazz.isInstance(v) && (clazz != Object.class || !(v instanceof Number))) return clazz.cast(v);
        try {
            return mapper.readValue(mapper.writeValueAsBytes(v), clazz);   // exactly what a disk read decodes
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cached value of " + v.getClass() + " is not a " + clazz, e);
        }
    }

    public void del(String key) {
        ensureOpen();
        if (key == null) return;
        Map<String, Object> pending = batchValues.get();
        if (pending != null) pending.put(key, DELETED);   // [HC-159] the shared cache changes at commit
        else cache.remove(key);
        String sk = secureKey(key);
        if (sk != null) {
            dbDelete(key, bytes(sk));
        }
    }

    public void saveBlock(String hash, Block block) {
                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                        put(blockStorageKey(hash), block);
        put("height:" + block.getIndex(), hash);

        // Critical tip update; use sync write
        try {
            byte[] json = mapper.writeValueAsBytes(hash);
            byte[] encrypted = encrypt(json, secureKey("chain:tip"));
            WriteOptions syncOptions = new WriteOptions().sync(true);
            dbPut("chain:tip", bytes(secureKey("chain:tip")), encrypted, syncOptions);
            cache.put("chain:tip", hash);
        } catch (Exception e) {
            throw new RuntimeException("Failed to save chain tip with sync", e);
        }
    }

    /** Overload for tests that pass just the Block. */
    public void saveBlock(Block block) {
        saveBlock(block.getHash(), block);
    }

    public Block loadBlockByHash(String hash) {
        Block block = get(blockStorageKey(hash), Block.class);
        if (block != null) return block;
        return get("block:" + hash, Block.class);
    }

    /**
     * [HC-031] Deletes a block body under the key it is actually stored under (plus the legacy
     * "block:"+hash key). PrunedBlockchain used to delete only "block:"+hash, which never matched
     * blockStorageKey(hash), so pruning freed nothing.
     */
    public void deleteBlock(String hash) {
        if (hash == null) return;
        del(blockStorageKey(hash));
        del("block:" + hash);
    }

    public Block loadBlockByHeight(int height) {
        String hash = get("height:" + height, String.class);
        return hash != null ? loadBlockByHash(hash) : null;
    }

    public String loadTipHash() {
        return get("chain:tip", String.class);
    }

    public void saveUTXO(Map<String, ?> obj) {
        put("utxo:set", obj);
        del(STATE_AT);   // [HC-148] an explicit save replaces the pointer to a snapshot
    }

    public Map<String, Object> loadUTXO() {
        Map<String, Object> snap = pointedSnapshot();
        if (snap != null && snap.get("utxo") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> u = (Map<String, Object>) snap.get("utxo");
            return u;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = get("utxo:set", Map.class);
        return result;
    }

    public void saveState(AccountState state) {
        put("state:account", state.toJSON());
        del(STATE_AT);   // [HC-148] an explicit save replaces the pointer to a snapshot
    }

    public AccountState loadState() {
        Map<String, Object> snap = pointedSnapshot();
        if (snap != null && snap.get("state") instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> s = (Map<String, Object>) snap.get("state");
            return AccountState.fromMap(s);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> raw = get("state:account", Map.class);
        if (raw == null) return new AccountState();
        return AccountState.fromMap(raw);
    }

    // ── [HC-148] one full state write per block ──────────────────────────────

    /** Height whose snapshot holds the current state and UTXO set (instead of second full copies). */
    static final String STATE_AT = "state:at";

    /**
     * [HC-148] After a block, the current state and UTXO set are exactly the snapshot just written
     * for its height: record that height instead of writing both again in full (every block wrote
     * the whole state twice and the UTXO set twice). The old full records are deleted.
     */
    public void saveStateAt(int height) {
        put(STATE_AT, height);
        del("state:account");
        del("utxo:set");
    }

    private Map<String, Object> pointedSnapshot() {
        Number h = get(STATE_AT, Number.class);
        if (h == null) return null;
        @SuppressWarnings("unchecked")
        Map<String, Object> snap = get("snapshot:" + h.intValue(), Map.class);
        if (snap == null) throw new IllegalStateException("[HC-148] state points to missing snapshot " + h);
        return snap;
    }

    public void putMeta(String key, Object value) {
        put("meta:" + key, value);
    }

    public Object getMeta(String key) {
        Object value = get("meta:" + key, Object.class);
        if (value == null) return null;

        if (isNumericMetaKey(key)) {
            return value;
        }

        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }

        return value;
    }

    /**
     * Get the current size of the in-memory cache.
     * Useful for monitoring memory usage and cache effectiveness.
     * 
     * @return the number of entries in the cache
     */
    public int getCacheSize() {
        return cache.size();
    }

    @Override
    public void close() throws IOException {
        dbGuard.writeLock().lock();   // [HC-160] waits for in-flight reads, writes and iterators
        try {
            if (closed) return;
            closed = true;
            db.close();
        } finally {
            dbGuard.writeLock().unlock();
        }
    }
    public void saveSnapshot(
        int height,
        Map<String, Object> state,
        Map<String, Object> utxo
    ) throws IOException {
        Map<String, Object> snapshot = new HashMap<>();
        snapshot.put("height", height);
        snapshot.put("state", state);
        snapshot.put("utxo", utxo);
        snapshot.put("timestamp", System.currentTimeMillis());
        put("snapshot:" + height, snapshot);

        // Critical snapshot height update; use sync write
        try {
            byte[] json = mapper.writeValueAsBytes(height);
            byte[] encrypted = encrypt(json, secureKey("meta:lastSnapshotHeight"));
            WriteOptions syncOptions = new WriteOptions().sync(true);
            dbPut("meta:lastSnapshotHeight", bytes(secureKey("meta:lastSnapshotHeight")), encrypted, syncOptions);
            cache.put("meta:lastSnapshotHeight", height);
        } catch (Exception e) {
            throw new IOException("Failed to save lastSnapshotHeight with sync", e);
        }
    }

    // ─── Transaction Indexer ──────────────────────────────────────────────────

    /**
     * Indexes a transaction ID to its block hash and height for O(1) retrieval.
     *
     * @param txid        the transaction ID
     * @param blockHash   the hash of the block containing this transaction
     * @param blockHeight the height of the block
     * @throws IOException on storage failure
     */
    public void indexTransaction(String txid, String blockHash, int blockHeight) {
        Map<String, Object> loc = new HashMap<>();
        loc.put("blockHash", blockHash);
        loc.put("blockHeight", blockHeight);
        put("txidx:" + txid, loc);
    }

    /**
     * Indexes an address→txid mapping for address history queries.
     * Key format: {@code addridx:ADDRESS:TIMESTAMP_TXID} to preserve insertion order.
     *
     * @param address   the account address
     * @param txid      the transaction ID
     * @param timestamp the block timestamp in milliseconds
     * @throws IOException on storage failure
     */
    public void indexAddressTx(String address, String txid, long timestamp) {
        String sortKey = String.format("%016d_%s", timestamp, txid);
        put("addridx:" + address + ":" + sortKey, txid);
    }

    /**
     * Returns the block location of a transaction by its ID.
     *
     * @param txid the transaction ID
     * @return a map containing "blockHash" and "blockHeight", or null if not found
     * @throws IOException on storage failure
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getTransactionLocation(String txid) {
        return get("txidx:" + txid, Map.class);
    }

    /**
     * Returns a paginated list of transaction IDs for the given address.
     *
     * @param address the account address
     * @param limit   maximum number of results to return
     * @param cursor  pagination cursor (null for first page; use the last returned txid as cursor)
     * @return list of transaction IDs in reverse-chronological order
     */
    /** [HC-158] One page of an address's transactions, newest first, and the cursor of the next page. */
    public static final class AddressPage {
        public final java.util.List<String> txids;
        /** The sort key of the last item, to pass as the next cursor; null when this was the last page. */
        public final String nextCursor;

        AddressPage(java.util.List<String> txids, String nextCursor) {
            this.txids = txids;
            this.nextCursor = nextCursor;
        }
    }

    /**
     * [HC-158] Newest first. {@code cursor} is the {@link AddressPage#nextCursor} of the previous page
     * (the full sort key {@code <timestamp>_<txid>} of its last item). The cursor used to be a txid,
     * sought as {@code addridx:<addr>:<txid>} although the keys are {@code addridx:<addr>:<ts>_<txid>},
     * so the second page was empty or started at an unrelated time, and it ran oldest first.
     */
    public AddressPage getAddressTransactionPage(String address, int limit, String cursor) {
        java.util.List<String> result = new java.util.ArrayList<>();
        String prefix = "addridx:" + address + ":";
        String lastKey = null;
        try (IterationGuard guard = new IterationGuard(); DBIterator it = db.iterator()) {   // [HC-160]
            it.seek(bytes(prefix + (cursor == null ? "~" : cursor)));
            if (cursor == null && !it.hasPrev()) it.seekToLast();
            while (result.size() < limit && it.hasPrev()) {
                Map.Entry<byte[], byte[]> entry = it.prev();
                String k = asString(entry.getKey());
                if (!k.startsWith(prefix)) break;
                try {
                    result.add(mapper.readValue(decrypt(entry.getValue(), k), String.class));
                    lastKey = k.substring(prefix.length());
                } catch (Exception e) {
                    log.warn("[STORAGE] unreadable address index entry {}: {}", k, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[STORAGE] address history for {} failed: {}", address, e.getMessage());
        }
        return new AddressPage(result, result.size() < limit ? null : lastKey);
    }

    public java.util.List<String> getAddressTransactions(String address, int limit, String cursor) {
        if (cursor != null) return getAddressTransactionPage(address, limit, cursor).txids;   // [HC-158]
        java.util.List<String> result = new java.util.ArrayList<>();
        String prefix = "addridx:" + address + ":";

        try (IterationGuard guard = new IterationGuard(); DBIterator it = db.iterator()) {   // [HC-160]
            if (cursor == null) {
                // Iterating backwards to get newest first. 
                // Prefix + "~" is a safe way to jump to the end of the address's entries.
                it.seek(bytes(prefix + "~"));
                if (!it.hasPrev()) {
                    it.seekToLast();
                }
            } else {
                it.seek(bytes(prefix + cursor));
                if (it.hasNext()) it.next(); // skip cursor
            }

            int count = 0;
            while (count < limit) {
                if (cursor == null) {
                    if (!it.hasPrev()) break;
                    Map.Entry<byte[], byte[]> entry = it.prev();
                    String k = asString(entry.getKey());
                    if (!k.startsWith(prefix)) break;
                    try {
                        byte[] decrypted = decrypt(entry.getValue(), k);
                        result.add(mapper.readValue(decrypted, String.class));
                        count++;
                    } catch (Exception e) {}
                } else {
                    if (!it.hasNext()) break;
                    Map.Entry<byte[], byte[]> entry = it.next();
                    String k = asString(entry.getKey());
                    if (!k.startsWith(prefix)) break;
                    try {
                        byte[] decrypted = decrypt(entry.getValue(), k);
                        result.add(mapper.readValue(decrypted, String.class));
                        count++;
                    } catch (Exception e) {}
                }
            }
        } catch (Exception e) {
            // Best-effort
        }
        return result;
    }

    // ─── Transaction Receipts ─────────────────────────────────────────────────

    /**
     * Saves a transaction receipt, indexed by transaction ID.
     *
     * @param txid    the transaction ID
     * @param receipt the receipt to persist
     * @throws IOException on storage failure
     */
    public void saveReceipt(String txid, TransactionReceipt receipt) {
        put("receipt:" + txid, receipt);
    }

    /** Overload for tests that pass just the Receipt. */
    public void saveReceipt(TransactionReceipt receipt) {
        saveReceipt(receipt.getTxid(), receipt);
    }

    /**
     * Loads a transaction receipt by transaction ID.
     *
     * @param txid the transaction ID
     * @return the TransactionReceipt, or null if not found
     * @throws IOException on storage failure
     */
    public TransactionReceipt loadReceipt(String txid) {
        return get("receipt:" + txid, TransactionReceipt.class);
    }

    // ─── Device Telemetry ─────────────────────────────────────────────────────

    /**
     * Saves a telemetry record for a device at the given block height.
     *
     * @param deviceId    the device identifier
     * @param blockHeight the block height of the telemetry submission
     * @param txid        the telemetry transaction ID
     * @param data        the telemetry payload (or its SHA-256 hash if too large)
     * @throws IOException on storage failure
     */
    public void saveTelemetry(String deviceId, int blockHeight, String txid, byte[] data) {
        String sortKey = String.format("%010d_%s", blockHeight, txid);
        Map<String, Object> record = new HashMap<>();
        record.put("deviceId", deviceId);
        record.put("blockHeight", blockHeight);
        record.put("txid", txid);
        record.put("data", HexUtils.encode(data));
        put("telem:" + deviceId + ":" + sortKey, record);
    }

    /** 3-arg overload without txid for tests. */
    public void saveTelemetry(String deviceId, int blockHeight, byte[] data) {
        saveTelemetry(deviceId, blockHeight, "test-txid", data);
    }

    /** Simplified telemetry loader for tests that expect raw byte array back. */
    public byte[] loadTelemetry(String deviceId, int blockHeight) {
        java.util.List<Map<String, Object>> list = getTelemetry(deviceId, blockHeight, blockHeight);
        if (list == null || list.isEmpty()) return null;
        String enc = (String) list.get(0).get("data");
        return enc != null ? HexUtils.decode(enc) : null;
    }

    /**
     * Returns the telemetry records for a device within an inclusive block height range.
     *
     * @param deviceId  the device identifier
     * @param fromBlock inclusive start block height
     * @param toBlock   inclusive end block height
     * @return list of telemetry records as maps (fields: deviceId, blockHeight, txid, data)
     */
    @SuppressWarnings("unchecked")
    public java.util.List<Map<String, Object>> getTelemetry(String deviceId, int fromBlock, int toBlock) {
        java.util.List<Map<String, Object>> result = new java.util.ArrayList<>();
        String prefix = "telem:" + deviceId + ":";
        String startKey = prefix + String.format("%010d", fromBlock);
        String endKey = prefix + String.format("%010d", toBlock + 1);

        try (IterationGuard guard = new IterationGuard(); DBIterator it = db.iterator()) {   // [HC-160]
            it.seek(bytes(startKey));
            while (it.hasNext()) {
                Map.Entry<byte[], byte[]> entry = it.next();
                String k = asString(entry.getKey());
                if (!k.startsWith(prefix) || k.compareTo(endKey) >= 0) break;
                try {
                    byte[] decrypted = decrypt(entry.getValue(), k);
                    Map<String, Object> record = mapper.readValue(decrypted, Map.class);
                    result.add(record);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return result;
    }

    // ─── Checkpoints ─────────────────────────────────────────────────────────

    /**
     * Saves a checkpoint for fast synchronization.
     *
     * @param cp the Checkpoint to persist
     * @throws IOException on storage failure
     */
    public void saveCheckpoint(com.hybrid.blockchain.Checkpoint cp) {
        put("checkpoint:" + cp.getBlockHeight(), cp);
        putMeta("lastCheckpointHeight", cp.getBlockHeight());
    }

    /**
     * Loads the most recent checkpoint from storage.
     *
     * @return the latest Checkpoint, or null if none exists
     */
    public com.hybrid.blockchain.Checkpoint loadLatestCheckpoint() {
        Object latestHeight = getMeta("lastCheckpointHeight");
        if (latestHeight instanceof Number) {
            com.hybrid.blockchain.Checkpoint cp = loadCheckpointAtHeight(((Number) latestHeight).intValue());
            if (cp != null) return cp;
        } else if (latestHeight instanceof String) {
            try {
                com.hybrid.blockchain.Checkpoint cp = loadCheckpointAtHeight(Integer.parseInt((String) latestHeight));
                if (cp != null) return cp;
            } catch (NumberFormatException ignored) {}
        }

        String prefix = "checkpoint:";
        // [HC-160] the HIGHEST height, compared as a number: the keys are not zero-padded, and the
        // previous backwards scan returned the lexicographically last key (checkpoint:99 before
        // checkpoint:100)
        long bestHeight = -1;
        com.hybrid.blockchain.Checkpoint best = null;
        try (IterationGuard guard = new IterationGuard(); DBIterator it = db.iterator()) {
            it.seek(bytes(prefix));
            while (it.hasNext()) {
                Map.Entry<byte[], byte[]> entry = it.next();
                String k = asString(entry.getKey());
                if (!k.startsWith(prefix)) break;
                long h;
                try { h = Long.parseLong(k.substring(prefix.length())); } catch (NumberFormatException e) { continue; }
                if (h <= bestHeight) continue;
                try {
                    best = mapper.readValue(decrypt(entry.getValue(), k), com.hybrid.blockchain.Checkpoint.class);
                    bestHeight = h;
                } catch (Exception e) {
                    log.warn("[STORAGE] unreadable checkpoint {}: {}", k, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[STORAGE] checkpoint scan failed: {}", e.getMessage());
        }
        return best;
    }

    /**
     * Loads a checkpoint at the given block height.
     *
     * @param height the block height
     * @return the Checkpoint, or null if not found
     * @throws IOException on storage failure
     */
    public com.hybrid.blockchain.Checkpoint loadCheckpointAtHeight(int height) {
        return get("checkpoint:" + height, com.hybrid.blockchain.Checkpoint.class);
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    /** [HC-041] AAD = domain tag + the exact key bytes the record is stored under. */
    private static byte[] aad(String storedKey) {
        return ("HC-STORAGE-v2\u0000" + storedKey).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String secureKey(String key) {
        return key;
    }

    private static String asString(byte[] bytes) {
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String value) {
        return value == null ? null : value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean isNumericMetaKey(String key) {
        if (key == null) return false;
        return key.equals("difficulty")
                || key.equals("totalMinted")
                || key.equals("baseFee")
                || key.equals("lastSnapshotHeight")
                || key.startsWith("rep:");
    }

    private static String blockStorageKey(String hash) {
        if (hash == null) return null;
        return "block:" + Crypto.bytesToHex(Crypto.hash(("block:" + hash).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Storage is closed");
        }
    }
}
