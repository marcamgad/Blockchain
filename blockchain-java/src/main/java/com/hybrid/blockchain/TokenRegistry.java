package com.hybrid.blockchain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native token registry for HybridChain multi-token support.
 * Supports registering new token types, minting, burning, and transferring tokens
 * between accounts. Token balances are tracked in {@link AccountState.Account#tokenBalances}
 * alongside the native chain token under the key {@code "native"}.
 *
 * <p>Token metadata is persisted in {@link Storage} under the key prefix {@code "token:"}.
 */
public class TokenRegistry {

    private static final Logger log = LoggerFactory.getLogger(TokenRegistry.class);
    private static final String KEY_PREFIX = "token:";

    private final Storage storage;

    /** In-memory cache of token metadata. */
    private final Map<String, TokenInfo> tokenCache = new ConcurrentHashMap<>();

    /**
     * Constructs a TokenRegistry backed by the given storage.
     *
     * @param storage the storage instance for persisting token metadata
     */
    // ── [HC-024] per-block staging ────────────────────────────────────────────
    // Registry changes made while a block is applied are kept here and only persisted when the
    // block is accepted. Before, they were written to storage immediately, so a REJECTED block
    // still registered tokens (token-id squatting) and advanced totalMinted.
    private Map<String, TokenInfo> staged = null;

    /** Opens a staging area for the block about to be applied. */
    public synchronized void beginBlock() { staged = new HashMap<>(); }

    /** The block was accepted: publish and persist every staged change. */
    public synchronized void commitBlock() {
        if (staged == null) return;
        for (TokenInfo info : staged.values()) {
            tokenCache.put(info.tokenId, info);
            persistToken(info);
        }
        staged = null;
    }

    /** The block was rejected: drop every staged change. */
    public synchronized void rollbackBlock() { staged = null; }

    // ── [HC-174] block-building simulation layer ─────────────────────────────
    // createBlock simulates every candidate on a cloned state, but the registry was not cloned:
    // in simulation a TOKEN_MINT checked the cap against the COMMITTED totalMinted and never
    // advanced it, and a TOKEN_REGISTER stored nothing. Two mints exceeding the cap together were
    // both included, and every node then failed to apply the honest leader's block (chain halt).
    // While a simulation is open, simulated changes are kept here, visible only to the
    // simulating thread, and discarded at the end.
    private final ThreadLocal<Map<String, TokenInfo>> simulated = new ThreadLocal<>();

    /** Opens (or restarts) the simulation layer of the calling thread. */
    public synchronized void beginSimulation() { simulated.set(new HashMap<>()); }

    /** Discards the simulation layer of the calling thread. */
    public synchronized void endSimulation() { simulated.remove(); }

    /** Applies a simulated change, if a simulation is open; returns false otherwise. */
    private boolean simulate(TokenInfo info, long mintedDelta) {
        Map<String, TokenInfo> sim = simulated.get();
        if (sim == null) return false;
        TokenInfo copy = sim.get(info.tokenId);
        if (copy == null) {
            copy = new TokenInfo(info.tokenId, info.name, info.symbol, info.decimals, info.maxSupply, info.owner);
            copy.totalMinted = info.totalMinted;
        }
        copy.totalMinted = Math.addExact(copy.totalMinted, mintedDelta);
        sim.put(copy.tokenId, copy);
        return true;
    }

    /** Copy-on-write while staging, so the committed TokenInfo is never mutated in place. */
    private TokenInfo writable(TokenInfo info) {
        if (staged == null) return info;
        TokenInfo copy = staged.get(info.tokenId);
        if (copy == null) {
            copy = new TokenInfo(info.tokenId, info.name, info.symbol, info.decimals, info.maxSupply, info.owner);
            copy.totalMinted = info.totalMinted;
        }
        return copy;
    }

    private void store(TokenInfo info) {
        if (staged != null) {
            staged.put(info.tokenId, info);
        } else {
            tokenCache.put(info.tokenId, info);
            persistToken(info);
        }
    }

    public TokenRegistry(Storage storage) {
        this.storage = storage;
    }

    /**
     * Immutable metadata for a registered token type.
     */
    public static class TokenInfo {
        public final String tokenId;
        public final String name;
        public final String symbol;
        public final int decimals;
        public final long maxSupply;
        public final String owner;
        public volatile long totalMinted;

        public TokenInfo(String tokenId, String name, String symbol, int decimals, long maxSupply, String owner) {
            this.tokenId = tokenId;
            this.name = name;
            this.symbol = symbol;
            this.decimals = decimals;
            this.maxSupply = maxSupply;
            this.owner = owner;
            this.totalMinted = 0;
        }

        public long getTotalMinted() {
            return totalMinted;
        }
    }

    /**
     * Registers a new token type. Throws if a token with this ID already exists.
     *
     * @param tokenId   unique identifier for the token (e.g., "MYTOKEN")
     * @param name      human-readable token name
     * @param symbol    ticker symbol
     * @param decimals  number of decimal places
     * @param maxSupply maximum mintable supply (0 = unlimited)
     * @param owner     owner address that controls minting/burning
     * @throws Exception if the tokenId is already registered
     */
    public synchronized void registerToken(String tokenId, String name, String symbol,
                                            int decimals, long maxSupply, String owner) throws Exception {
        registerToken(tokenId, name, symbol, decimals, maxSupply, owner, false);
    }

    public synchronized void registerToken(String tokenId, String name, String symbol,
                                            int decimals, long maxSupply, String owner, boolean isSimulation) throws Exception {
        TokenInfo existing = getTokenInfo(tokenId);
        if (existing != null) {
            if (existing.name.equals(name) && existing.symbol.equals(symbol) && 
                existing.decimals == decimals && existing.maxSupply == maxSupply && 
                existing.owner.equals(owner)) {
                return; // Idempotent
            }
            throw new Exception("Token already registered with different metadata: " + tokenId);
        }
        TokenInfo info = new TokenInfo(tokenId, name, symbol, decimals, maxSupply, owner);
        if (!isSimulation) {
            store(info);   // [HC-024] staged while a block is being applied
            log.info("[TokenRegistry] Registered token: {} ({})", name, tokenId);
        } else {
            simulate(info, 0);   // [HC-174]
        }
    }

    /**
     * Mints {@code amount} tokens of the given type to the recipient address.
     * Enforces the {@code maxSupply} cap if set.
     *
     * @param state   the account state to credit
     * @param tokenId the token identifier
     * @param to      the recipient address
     * @param amount  the amount to mint
     * @throws Exception if the token does not exist or max supply would be exceeded
     */
    public synchronized void mintToken(AccountState state, String tokenId, String to, long amount) throws Exception {
        mintToken(state, tokenId, to, amount, false);
    }

    public synchronized void mintToken(AccountState state, String tokenId, String to, long amount, boolean isSimulation) throws Exception {
        TokenInfo info = requireToken(tokenId);
        if (info.maxSupply > 0 && info.totalMinted + amount > info.maxSupply) {
            throw new Exception("Minting would exceed max supply for token: " + tokenId);
        }
        state.creditToken(to, tokenId, amount);
        if (!isSimulation) {
            TokenInfo w = writable(info);
            w.totalMinted = Math.addExact(w.totalMinted, amount);
            store(w);
            log.info("[TokenRegistry] Minted {} of {} to {}", amount, tokenId, to);
        } else {
            simulate(info, amount);   // [HC-174]
        }
    }

    /**
     * Burns {@code amount} tokens of the given type from the sender address.
     *
     * @param state   the account state to debit
     * @param tokenId the token identifier
     * @param from    the address to burn from
     * @param amount  the amount to burn
     * @throws Exception if the token does not exist or the balance is insufficient
     */
    public synchronized void burnToken(AccountState state, String tokenId, String from, long amount) throws Exception {
        burnToken(state, tokenId, from, amount, false);
    }

    public synchronized void burnToken(AccountState state, String tokenId, String from, long amount, boolean isSimulation) throws Exception {
        requireToken(tokenId);
        state.debitToken(from, tokenId, amount);
        if (!isSimulation) {
            TokenInfo info = getTokenInfo(tokenId);
            if (info != null && info.totalMinted >= amount) {
                TokenInfo w = writable(info);
                w.totalMinted -= amount;
                store(w);
            }
            log.info("[TokenRegistry] Burned {} of {} from {}", amount, tokenId, from);
        } else {
            TokenInfo info = getTokenInfo(tokenId);
            if (info != null && info.totalMinted >= amount) simulate(info, -amount);   // [HC-174] same rule as apply
        }
    }

    /**
     * Transfers {@code amount} tokens from sender to recipient.
     *
     * @param state   the account state to update
     * @param tokenId the token identifier
     * @param from    the sender address
     * @param to      the recipient address
     * @param amount  the amount to transfer
     * @throws Exception if the token does not exist or the sender has insufficient balance
     */
    public synchronized void transferToken(AccountState state, String tokenId, String from, String to, long amount) throws Exception {
        requireToken(tokenId);
        state.debitToken(from, tokenId, amount);
        state.creditToken(to, tokenId, amount);
        log.info("[TokenRegistry] Transferred {} of {} from {} to {}", amount, tokenId, from, to);
    }

    /**
     * Returns the token balance of an address for a given token.
     *
     * @param state   the account state to query
     * @param address the account address
     * @param tokenId the token identifier
     * @return the balance, or 0 if the address or token is not found
     */
    /**
     * <p>Deliberately NOT synchronized on this registry's monitor: token balances live in
     * {@link AccountState}, a different object with its own concurrency control. Taking
     * the TokenRegistry lock here would guarantee nothing about AccountState's data while
     * adding lock coupling (and a lock-ordering hazard against the mint/burn/transfer
     * methods, which hold this monitor while calling into AccountState).
     */
    public long getBalance(AccountState state, String address, String tokenId) {
        return state.getTokenBalance(address, tokenId);
    }

    /**
     * Returns the metadata for a registered token.
     *
     * @param tokenId the token identifier
     * @return the TokenInfo, or null if not found
     */
    /**
     * <p>Synchronized on the same monitor as the mutating methods so the
     * check-cache → load-from-storage → populate-cache sequence is atomic with respect
     * to concurrent registration, and readers share a happens-before edge with writers.
     * (Reentrant: the mutating methods call this via {@code requireToken}.)
     */
    public synchronized TokenInfo getTokenInfo(String tokenId) {
        Map<String, TokenInfo> sim = simulated.get();
        if (sim != null && sim.containsKey(tokenId)) return sim.get(tokenId);   // [HC-174]
        if (staged != null && staged.containsKey(tokenId)) return staged.get(tokenId);   // [HC-024]
        TokenInfo cached = tokenCache.get(tokenId);
        if (cached != null) return cached;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = storage.get(KEY_PREFIX + tokenId, Map.class);
            if (raw == null) return null;
            TokenInfo info = deserializeToken(raw);
            tokenCache.put(tokenId, info);
            return info;
        } catch (Exception e) {
            log.warn("[TokenRegistry] Failed to load token {}: {}", tokenId, e.getMessage());
            return null;
        }
    }

    /**
     * Returns whether a token with the given ID is registered.
     *
     * @param tokenId the token identifier
     * @return true if the token exists
     */
    public synchronized boolean tokenExists(String tokenId) {
        return getTokenInfo(tokenId) != null;
    }

    private TokenInfo requireToken(String tokenId) throws Exception {
        TokenInfo info = getTokenInfo(tokenId);
        if (info == null) {
            throw new Exception("Unknown token: " + tokenId);
        }
        return info;
    }

    private void persistToken(TokenInfo info) {
        try {
            Map<String, Object> raw = new HashMap<>();
            raw.put("tokenId", info.tokenId);
            raw.put("name", info.name);
            raw.put("symbol", info.symbol);
            raw.put("decimals", info.decimals);
            raw.put("maxSupply", info.maxSupply);
            raw.put("owner", info.owner);
            raw.put("totalMinted", info.totalMinted);
            storage.put(KEY_PREFIX + info.tokenId, raw);
        } catch (Exception e) {
            log.error("[TokenRegistry] Failed to persist token {}: {}", info.tokenId, e.getMessage());
        }
    }

    private TokenInfo deserializeToken(Map<String, Object> raw) {
        String tokenId = (String) raw.get("tokenId");
        String name = (String) raw.get("name");
        String symbol = (String) raw.get("symbol");
        int decimals = ((Number) raw.get("decimals")).intValue();
        long maxSupply = ((Number) raw.get("maxSupply")).longValue();
        String owner = (String) raw.get("owner");
        long totalMinted = raw.containsKey("totalMinted") ? ((Number) raw.get("totalMinted")).longValue() : 0L;
        TokenInfo info = new TokenInfo(tokenId, name, symbol, decimals, maxSupply, owner);
        info.totalMinted = totalMinted;
        return info;
    }
}
