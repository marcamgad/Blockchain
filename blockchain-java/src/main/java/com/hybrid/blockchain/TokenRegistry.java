package com.hybrid.blockchain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Native token registry for HybridChain multi-token support: registering token types, minting,
 * burning and transferring tokens. Balances live in {@link AccountState.Account#tokenBalances}.
 *
 * <p>[HC-175] Token metadata and minted supply are consensus state and live in
 * {@link AccountState} ({@link AccountState#getToken}), inside the state root. They used to be
 * node-local storage ({@code token:<id>}) with an in-memory cache, staged per block and simulated
 * per thread: a fork, a rolled-back stage, a checkpoint start or a new node disagreed on them.
 * Every mutating method now takes the state it changes; cloning, snapshots, rollbacks and the
 * state root cover the registry with the rest of the state. The read methods without a state
 * argument read the chain's committed state (REST, tests).
 */
public class TokenRegistry {

    private static final Logger log = LoggerFactory.getLogger(TokenRegistry.class);

    /** The committed state of the chain this registry belongs to (bound by {@link Blockchain}). */
    private volatile Supplier<AccountState> committed = () -> null;

    public TokenRegistry() { }

    /** Binds the read methods without a state argument to the chain's committed state. */
    void bind(Supplier<AccountState> committedState) {
        this.committed = committedState;
    }

    /**
     * Metadata for a registered token type. Instances held in a state are never mutated: writers
     * store a {@link #copy()}.
     */
    public static class TokenInfo {
        public final String tokenId;
        public final String name;
        public final String symbol;
        public final int decimals;
        public final long maxSupply;
        public final String owner;
        public long totalMinted;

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

        TokenInfo copy() {
            TokenInfo c = new TokenInfo(tokenId, name, symbol, decimals, maxSupply, owner);
            c.totalMinted = totalMinted;
            return c;
        }

        /** Fixed key order; also the canonical form hashed into the state root. */
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tokenId", tokenId);
            m.put("name", name);
            m.put("symbol", symbol);
            m.put("decimals", (long) decimals);
            m.put("maxSupply", maxSupply);
            m.put("owner", owner);
            m.put("totalMinted", totalMinted);
            return m;
        }

        static TokenInfo fromMap(Map<String, Object> raw) {
            TokenInfo info = new TokenInfo((String) raw.get("tokenId"), (String) raw.get("name"),
                    (String) raw.get("symbol"), ((Number) raw.get("decimals")).intValue(),
                    ((Number) raw.get("maxSupply")).longValue(), (String) raw.get("owner"));
            Object minted = raw.get("totalMinted");
            info.totalMinted = minted instanceof Number ? ((Number) minted).longValue() : 0L;
            return info;
        }
    }

    /**
     * Registers a new token type in {@code state}. Registering identical metadata again is a
     * no-op; different metadata for an existing id is refused.
     */
    public void registerToken(AccountState state, String tokenId, String name, String symbol,
                              int decimals, long maxSupply, String owner) throws Exception {
        if (tokenId == null || name == null || symbol == null || owner == null)
            throw new Exception("Token registration needs tokenId, name, symbol and owner");
        TokenInfo existing = state.getToken(tokenId);
        if (existing != null) {
            if (existing.name.equals(name) && existing.symbol.equals(symbol)
                    && existing.decimals == decimals && existing.maxSupply == maxSupply
                    && existing.owner.equals(owner)) {
                return; // Idempotent
            }
            throw new Exception("Token already registered with different metadata: " + tokenId);
        }
        state.putToken(new TokenInfo(tokenId, name, symbol, decimals, maxSupply, owner));
        log.debug("[TokenRegistry] Registered token: {} ({})", name, tokenId);
    }

    /** Mints {@code amount} of {@code tokenId} to {@code to} in {@code state}, within the cap. */
    public void mintToken(AccountState state, String tokenId, String to, long amount) throws Exception {
        TokenInfo info = requireToken(state, tokenId);
        long minted = Math.addExact(info.totalMinted, amount);
        if (info.maxSupply > 0 && minted > info.maxSupply) {
            throw new Exception("Minting would exceed max supply for token: " + tokenId);
        }
        state.creditToken(to, tokenId, amount);
        TokenInfo w = info.copy();
        w.totalMinted = minted;
        state.putToken(w);
        log.debug("[TokenRegistry] Minted {} of {} to {}", amount, tokenId, to);
    }

    /** Burns {@code amount} of {@code tokenId} from {@code from} in {@code state}. */
    public void burnToken(AccountState state, String tokenId, String from, long amount) throws Exception {
        TokenInfo info = requireToken(state, tokenId);
        state.debitToken(from, tokenId, amount);
        if (info.totalMinted >= amount) {
            TokenInfo w = info.copy();
            w.totalMinted -= amount;
            state.putToken(w);
        }
        log.debug("[TokenRegistry] Burned {} of {} from {}", amount, tokenId, from);
    }

    /** Transfers {@code amount} of {@code tokenId} from sender to recipient in {@code state}. */
    public void transferToken(AccountState state, String tokenId, String from, String to, long amount) throws Exception {
        requireToken(state, tokenId);
        if (amount < 0) throw new Exception("Negative token amount");
        // [HC-145] checked before the debit, so a failing transfer changes nothing (charged failure)
        if (!from.equals(to) && state.getTokenBalance(to, tokenId) > Long.MAX_VALUE - amount)
            throw new Exception("Token balance overflow for " + to);
        state.debitToken(from, tokenId, amount);
        state.creditToken(to, tokenId, amount);
        log.debug("[TokenRegistry] Transferred {} of {} from {} to {}", amount, tokenId, from, to);
    }

    /** The token balance of an address (0 if none). */
    public long getBalance(AccountState state, String address, String tokenId) {
        return state.getTokenBalance(address, tokenId);
    }

    /** The token in {@code state}, or null. */
    public TokenInfo getTokenInfo(AccountState state, String tokenId) {
        return state == null ? null : state.getToken(tokenId);
    }

    /** The token in the chain's committed state, or null. */
    public TokenInfo getTokenInfo(String tokenId) {
        return getTokenInfo(committed.get(), tokenId);
    }

    /** Whether the token is registered in {@code state}. */
    public boolean tokenExists(AccountState state, String tokenId) {
        return getTokenInfo(state, tokenId) != null;
    }

    /** Whether the token is registered in the chain's committed state. */
    public boolean tokenExists(String tokenId) {
        return getTokenInfo(tokenId) != null;
    }

    private TokenInfo requireToken(AccountState state, String tokenId) throws Exception {
        TokenInfo info = state.getToken(tokenId);
        if (info == null) {
            throw new Exception("Unknown token: " + tokenId);
        }
        return info;
    }
}
