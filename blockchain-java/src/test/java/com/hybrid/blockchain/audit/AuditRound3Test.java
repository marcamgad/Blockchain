package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.AccountState;
import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Interpreter;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.OpCode;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Regression tests for the findings of the 2026-11 total-coverage audit (HC-123 to HC-187,
 * {@code audit/AUDIT_REPORT.md}). Each test failed on the code before its fix.
 */
class AuditRound3Test {

    /** [HC-141] The only transaction without a sender is the block's single MINT. */
    @Test
    void hc141_senderlessAccountTransferIsRejectedInABlock() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair thief = new TestKeyPair(14101);
            f.fund(thief.getAddress());
            long supplyBefore = LedgerPoCFixture.totalSupply(f.chain);
            int heightBefore = f.chain.getHeight();
            Transaction free = new Transaction.Builder().type(Transaction.Type.ACCOUNT)
                    .to(thief.getAddress()).amount(1_000_000_000_000L).build();   // no sender, no signature
            Block b = f.build(List.of(free), 0);

            assertThat(catchThrowable(() -> f.chain.validateBlock(b))).as("pre-vote check").isNotNull();
            assertThat(catchThrowable(() -> f.commitAndApply(b))).as("apply").isNotNull();
            assertThat(LedgerPoCFixture.totalSupply(f.chain)).isEqualTo(supplyBefore);
            assertThat(f.chain.getHeight()).isEqualTo(heightBefore);
        }
    }

    /** The VM's address key: first 8 bytes of SHA-256(address), as Blockchain fills the registry. */
    static long key(String address) {
        return ByteBuffer.wrap(Crypto.hash(address.getBytes(StandardCharsets.UTF_8)), 0, 8).getLong();
    }

    /** Longs become PUSH &lt;8 bytes&gt;; OpCodes are emitted as-is. */
    static byte[] code(Object... ops) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (Object o : ops) {
            if (o instanceof OpCode) {
                b.write(((OpCode) o).getByte());
            } else {
                b.write(OpCode.PUSH.getByte());
                b.writeBytes(ByteBuffer.allocate(8).putLong((Long) o).array());
            }
        }
        return b.toByteArray();
    }

    /** [HC-142] Transaction data is never run as code at an address that has no code. */
    @Test
    void hc142_aCallToAnAddressWithoutCodeCannotMoveItsBalance() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair victim = new TestKeyPair(14201), attacker = new TestKeyPair(14202);
            f.fund(victim.getAddress());
            f.fund(attacker.getAddress());
            long victimBefore = f.chain.getState().getBalance(victim.getAddress());
            // CALL pops: gas, to, value, inOffset, inLen, outOffset, outLen (pushed in reverse)
            byte[] bytecode = code(0L, 0L, 0L, 0L, victimBefore, key(attacker.getAddress()), 0L, OpCode.CALL, OpCode.STOP);
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            Transaction tx = new Transaction.Builder().type(Transaction.Type.CONTRACT).from(attacker.getAddress())
                    .to(victim.getAddress()).amount(0).fee(fee).nonce(f.chain.getNonce(attacker.getAddress()) + 1)
                    .data(bytecode).sign(attacker.getPrivateKey(), attacker.getPublicKey());

            assertThat(catchThrowable(() -> f.chain.addTransaction(tx))).as("admission").isNotNull();
            // a proposer that includes it anyway: the block must not move the victim's balance
            Block b = f.build(List.of(tx), 0);
            catchThrowable(() -> f.commitAndApply(b));
            assertThat(f.chain.getState().getBalance(victim.getAddress())).isEqualTo(victimBefore);
        }
    }

    /** [HC-142] The amount of a contract call moves from the sender to the contract. */
    @Test
    void hc142_aContractCallMovesItsAmount() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair user = new TestKeyPair(14203);
            f.fund(user.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(user.getAddress());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.CONTRACT).from(user.getAddress())
                    .amount(0).fee(fee).nonce(++n).data(code(OpCode.STOP))
                    .sign(user.getPrivateKey(), user.getPublicKey()));
            f.propose();
            String contract = f.chain.getState().getAllAddresses().stream()
                    .filter(a -> f.chain.getState().getAccount(a) != null && f.chain.getState().getAccount(a).getCode() != null)
                    .findFirst().orElseThrow();
            long userBefore = f.chain.getState().getBalance(user.getAddress());
            fee = Math.max(1, f.chain.getCurrentBaseFee());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.CONTRACT).from(user.getAddress())
                    .to(contract).amount(7).fee(fee).nonce(++n).data(new byte[0])
                    .sign(user.getPrivateKey(), user.getPublicKey()));
            f.propose();
            assertThat(f.chain.getState().getBalance(contract)).isEqualTo(7);
            assertThat(f.chain.getState().getBalance(user.getAddress())).isEqualTo(userBefore - 7 - fee);
        }
    }

    /** [HC-149] A CALL can never give the caller more gas than its limit. */
    @Test
    void hc149_negativeCallGasIsRejected() throws Exception {
        AccountState st = new AccountState();
        String a = "hb" + "aa".repeat(20), b = "hb" + "bb".repeat(20);
        st.ensure(a);
        st.ensure(b);
        st.setCode(b, new byte[]{OpCode.STOP.getByte()});
        Interpreter.BlockchainContext ctx = new Interpreter.BlockchainContext(1L, 1, "hbcaller", a, 0, st, null, "h");
        ctx.addressRegistry.put(key(b), b);
        Interpreter vm = new Interpreter(code(0L, 0L, 0L, 0L, 0L, key(b), -2_000_000_000L, OpCode.CALL, OpCode.STOP), 10_000, ctx);
        Throwable t = catchThrowable(vm::execute);
        assertThat(t).isInstanceOf(Exception.class);
        assertThat(vm.getGasRemaining()).isLessThanOrEqualTo(10_000L);
    }

    /** [HC-150] Overflowing memory bounds fail as an ordinary exception, never as an Error. */
    @Test
    void hc150_overflowingBoundsFailAsAnException() {
        AccountState st = new AccountState();
        Interpreter.BlockchainContext ctx = new Interpreter.BlockchainContext(1L, 1, "hbcaller", "hbself", 0, st, null, "h");
        // RETURN pops offset (top) then length: offset + length wraps negative
        for (OpCode op : new OpCode[]{OpCode.RETURN, OpCode.REVERT}) {
            Interpreter vm = new Interpreter(code(0x7FFFFFFF7FFFFFFFL, 0x80000081L, op), 10_000, ctx);
            Throwable t = catchThrowable(vm::execute);
            assertThat(t).as(op.name()).isInstanceOf(Exception.class).hasMessageContaining("out of bounds");
        }
        // LOG pops topic, length, offset
        Interpreter log = new Interpreter(code(0x7FFFFFFF7FFFFFFFL, 0x80000081L, 1L, OpCode.LOG), 10_000, ctx);
        assertThat(catchThrowable(log::execute)).isInstanceOf(Exception.class).hasMessageContaining("out of bounds");
        // negative length
        Interpreter neg = new Interpreter(code(-5L, 0L, OpCode.RETURN), 10_000, ctx);
        assertThat(catchThrowable(neg::execute)).isInstanceOf(Exception.class);
    }

    /** [HC-150] Nested CALLs are bounded in depth: a long chain of contracts cannot overflow the JVM stack. */
    @Test
    void hc150_callDepthIsBounded() throws Exception {
        AccountState st = new AccountState();
        Interpreter.BlockchainContext ctx = new Interpreter.BlockchainContext(1L, 1, "hbcaller", "hbroot", 0, st, null, "h");
        int n = Interpreter.MAX_CALL_DEPTH + 10;
        String[] addr = new String[n];
        for (int i = 0; i < n; i++) {
            addr[i] = "hb" + String.format("%040x", i + 1);
            st.ensure(addr[i]);
            ctx.addressRegistry.put(key(addr[i]), addr[i]);
        }
        // contract i calls contract i+1 with all its gas and stores the call's result in slot 1
        for (int i = 0; i < n; i++) {
            byte[] c = i + 1 < n
                    ? code(1L, 0L, 0L, 0L, 0L, 0L, key(addr[i + 1]), 50_000_000L, OpCode.CALL, OpCode.SSTORE, OpCode.STOP)
                    : code(1L, 1L, OpCode.SSTORE, OpCode.STOP);
            st.setCode(addr[i], c);
        }
        Interpreter vm = new Interpreter(code(0L, 0L, 0L, 0L, 0L, key(addr[0]), 50_000_000L, OpCode.CALL, OpCode.STOP), 100_000_000L, ctx);
        Throwable t = catchThrowable(vm::execute);
        assertThat(t).as("no Error escapes").isNull();
        assertThat(st.getAccountStorage(addr[n - 1]).getOrDefault(1L, 0L)).as("the deepest contract never ran").isZero();
    }

    /**
     * [HC-174] Two mints that together exceed a token's cap: the honest leader must build a block
     * that every node can apply (it includes only the mint that fits).
     */
    @Test
    void hc174_theLeaderNeverIncludesMintsBeyondTheCap() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(17401);
            f.fund(a.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(a.getAddress());
            String meta = "{\"tokenId\":\"T174\",\"name\":\"t\",\"symbol\":\"T\",\"decimals\":0,\"maxSupply\":10}";
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_REGISTER).from(a.getAddress())
                    .to(a.getAddress()).amount(0).fee(fee).nonce(++n).data(meta.getBytes(StandardCharsets.UTF_8))
                    .sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            for (int i = 0; i < 2; i++) {
                f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_MINT).from(a.getAddress())
                        .to(a.getAddress()).amount(6).fee(fee).nonce(++n).data("T174".getBytes(StandardCharsets.UTF_8))
                        .sign(a.getPrivateKey(), a.getPublicKey()));
            }
            int heightBefore = f.chain.getHeight();
            Block b = f.propose();   // createBlock, commit, apply: must not throw
            assertThat(f.chain.getHeight()).isEqualTo(heightBefore + 1);
            // [HC-145] the mint over the cap is included as a charged failure (fee paid, no tokens);
            // before HC-145 it was dropped. Either way the cap holds and every node applies the block.
            assertThat(b.getTransactions().stream().filter(t -> t.getType() == Transaction.Type.TOKEN_MINT).count()).isEqualTo(2);
            assertThat(f.chain.getTokenRegistry().getTokenInfo("T174").totalMinted).isEqualTo(6);
            assertThat(f.chain.getState().getTokenBalance(a.getAddress(), "T174")).isEqualTo(6);
            // the chain keeps going: the next proposal is applicable too
            f.propose();
            assertThat(f.chain.getHeight()).isEqualTo(heightBefore + 2);
        }
    }

    /**
     * [HC-140] The pre-vote check executes the block: a proposal whose state root no execution
     * produces, or that holds an inapplicable transaction, is refused before any vote; an honest
     * block passes and leaves the live state untouched.
     */
    @Test
    void hc140_thePreVoteCheckExecutesTheBlock() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            String v0 = LedgerPoCFixture.VALIDATORS[0].getAddress();
            Block bad = f.build(List.of(LedgerPoCFixture.mint(v0, f.scheduledReward())), 0);
            bad.setStateRoot("ab".repeat(32));
            bad.setHash(bad.calculateHash());
            bad.setSignature(Crypto.sign(bad.signingDigest(), LedgerPoCFixture.VALIDATORS[0].getPrivateKey()));
            f.chain.validateBlock(bad);   // structurally fine
            assertThat(catchThrowable(() -> f.chain.verifyExecution(bad))).hasMessageContaining("state root");

            String rootBefore = f.chain.getState().calculateStateRoot();
            Block good = f.build(List.of(LedgerPoCFixture.mint(v0, f.scheduledReward())), 0);
            f.chain.verifyExecution(good);
            assertThat(f.chain.getState().calculateStateRoot()).as("dry run leaves the live state alone").isEqualTo(rootBefore);
            f.commitAndApply(good);   // and the block it accepted really applies
        }
    }

    /**
     * [HC-173] Parsing a sensor reading is O(payload): an exponent of 40 million used to make
     * every validator compute for about 90 s per transaction. The results are unchanged.
     */
    @Test
    void hc173_hugeExponentsParseInstantly() {
        com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli("1.5".getBytes(StandardCharsets.UTF_8));   // class loading, not timed
        String[] slow = {"1e40000000", "-1e40000000", "1e-40000000", "{\"value\":9e999999}", "123.4e-99999999"};
        for (String p : slow) {
            long t0 = System.nanoTime();
            Long v = com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli(p.getBytes(StandardCharsets.UTF_8));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertThat(ms).as(p + " took " + ms + " ms").isLessThan(200);
            if (p.contains("e-")) assertThat(v).as(p).isEqualTo(0L);
            else assertThat(v).as(p).isNull();
        }
        assertThat(com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli("21.5".getBytes(StandardCharsets.UTF_8))).isEqualTo(21_500L);
        assertThat(com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli("{\"value\":-0.0015}".getBytes(StandardCharsets.UTF_8))).isEqualTo(-2L);
        assertThat(com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli("9.3e15".getBytes(StandardCharsets.UTF_8))).isNull();   // > Long.MAX_VALUE milli
        assertThat(com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli("9.2e15".getBytes(StandardCharsets.UTF_8))).isEqualTo(9_200_000_000_000_000_000L);
    }

    /** [HC-143] The leader fills a block by the same size measure the validators check. */
    @Test
    void hc143_aFullHonestBlockPassesTheSizeCheck() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair[] senders = {new TestKeyPair(14301), new TestKeyPair(14302)};
            byte[] data = new byte[60_000];
            // [HC-145] an honest sender pays the size fee for 60 KB of data (the flat base fee was enough before)
            long fee = com.hybrid.blockchain.Blockchain.minimumFee(Math.max(1, f.chain.getCurrentBaseFee()), data.length);
            for (TestKeyPair s : senders) {
                while (f.chain.getState().getBalance(s.getAddress()) < 16 * fee) f.fund(s.getAddress());
            }
            for (TestKeyPair s : senders) {
                long nonce = f.chain.getNonce(s.getAddress());
                for (int i = 0; i < 15; i++) {
                    f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(s.getAddress())
                            .to("hb" + "00".repeat(20)).amount(0).fee(fee).nonce(++nonce).data(data)
                            .sign(s.getPrivateKey(), s.getPublicKey()));
                }
            }
            Block b = f.chain.createBlock(LedgerPoCFixture.VALIDATORS[0].getAddress(), 2000);
            b.setValidatorId(LedgerPoCFixture.VALIDATORS[0].getAddress());
            b.sign(LedgerPoCFixture.VALIDATORS[0].getPrivateKey());
            assertThat(b.getTransactions().size()).as("the block is full, not empty").isGreaterThan(10);
            f.chain.validateBlock(b);   // must not throw "exceeds limit"
            f.commitAndApply(b);
        }
    }

    /** [HC-170] The federated-learning pool is bounded: free identities cannot fill node memory. */
    @Test
    void hc170_theUpdatePoolIsBounded() {
        com.hybrid.blockchain.ai.FederatedLearningManager fl = com.hybrid.blockchain.ai.FederatedLearningManager.getInstance();
        fl.reset();
        try {
            int max = com.hybrid.blockchain.ai.FederatedLearningManager.MAX_PARTICIPANTS;
            for (int i = 0; i < max; i++) fl.submitUpdate("p" + i, new double[]{0.1, 0.2});
            assertThat(catchThrowable(() -> fl.submitUpdate("one-too-many", new double[]{0.1, 0.2})))
                    .as("a new participant beyond the bound").isInstanceOf(IllegalStateException.class);
            fl.submitUpdate("p0", new double[]{0.3, 0.4});   // a known participant may replace its update
            assertThat(fl.getPendingUpdateCount()).isEqualTo(max);
        } finally {
            fl.reset();
        }
    }

    /** [HC-170] A FEDERATED_UPDATE transaction from an account that is not a validator does not reach the FL pool. */
    @Test
    void hc170_onlyValidatorsContributeThroughTransactions() throws Exception {
        com.hybrid.blockchain.ai.FederatedLearningManager fl = com.hybrid.blockchain.ai.FederatedLearningManager.getInstance();
        fl.reset();
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair stranger = new TestKeyPair(17001);
            f.fund(stranger.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.FEDERATED_UPDATE).from(stranger.getAddress())
                    .fee(fee).nonce(f.chain.getNonce(stranger.getAddress()) + 1)
                    .data("[0.5,0.5]".getBytes(StandardCharsets.UTF_8)).sign(stranger.getPrivateKey(), stranger.getPublicKey()));
            f.propose();
            assertThat(fl.getPendingUpdateCount()).as("a self-made identity is not an FL participant").isZero();
        } finally {
            fl.reset();
        }
    }

    /** [HC-137] A FEDERATED_COMMIT from an account that is not a validator does not replace the model. */
    @Test
    void hc137_onlyAValidatorsCommitReplacesTheModel() throws Exception {
        com.hybrid.blockchain.ai.FederatedLearningManager fl = com.hybrid.blockchain.ai.FederatedLearningManager.getInstance();
        fl.reset();
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair stranger = new TestKeyPair(13701);
            f.fund(stranger.getAddress());
            double[] poisoned = {9.0, 9.0, 9.0};
            String hash = com.hybrid.blockchain.ai.FederatedLearningManager.modelHash(poisoned);
            String payload = "{\"modelHash\":\"" + hash + "\",\"model\":[9.0,9.0,9.0],\"round\":5}";
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.FEDERATED_COMMIT).from(stranger.getAddress())
                    .fee(fee).nonce(f.chain.getNonce(stranger.getAddress()) + 1)
                    .data(payload.getBytes(StandardCharsets.UTF_8)).sign(stranger.getPrivateKey(), stranger.getPublicKey()));
            f.propose();
            assertThat(fl.getCurrentModelHash()).as("a self-made account cannot replace the model").isNotEqualTo(hash);

            // a validator's broadcast is applied only for a model hash committed on chain by a validator
            assertThat(fl.applyBroadcastModel(hash, poisoned, 6, null)).as("hash never committed by a validator").isFalse();
            assertThat(fl.getCurrentModelHash()).isNotEqualTo(hash);
        } finally {
            fl.reset();
        }
    }

    /** [HC-146] Token amounts are not checked against the native coin balance at admission. */
    @Test
    void hc146_tokenAmountsDoNotNeedNativeCoins() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(14601);
            f.fund(a.getAddress());   // a few dozen native coins
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(a.getAddress());
            String meta = "{\"tokenId\":\"T146\",\"name\":\"t\",\"symbol\":\"T\",\"decimals\":0,\"maxSupply\":0}";
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_REGISTER).from(a.getAddress())
                    .to(a.getAddress()).fee(fee).nonce(++n).data(meta.getBytes(StandardCharsets.UTF_8))
                    .sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_MINT).from(a.getAddress())
                    .to(a.getAddress()).amount(1_000_000).fee(fee).nonce(++n).data("T146".getBytes(StandardCharsets.UTF_8))
                    .sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            assertThat(f.chain.getState().getTokenBalance(a.getAddress(), "T146")).isEqualTo(1_000_000);
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_TRANSFER).from(a.getAddress())
                    .to("hb" + "11".repeat(20)).amount(1_049).fee(fee).nonce(++n).data("T146".getBytes(StandardCharsets.UTF_8))
                    .sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            assertThat(f.chain.getState().getTokenBalance("hb" + "11".repeat(20), "T146")).isEqualTo(1_049);
        }
    }

    /**
     * [HC-144] Under PBFT a committed block is final: a second certified block at the same height
     * (a safety failure) must not replace it, whatever its hash.
     */
    @Test
    void hc144_aFinalBlockIsNeverReplaced() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            String to = LedgerPoCFixture.VALIDATORS[0].getAddress();
            f.commitAndApply(f.build(List.of(LedgerPoCFixture.mint(to, f.scheduledReward())), 0));
            long ts = f.chain.getLatestBlock().getTimestamp();
            long r = f.scheduledReward();
            Block a = LedgerPoCFixture.build(f.chain, List.of(LedgerPoCFixture.mint(to, r)), 0, ts + 1);
            Block b = LedgerPoCFixture.build(f.chain, List.of(LedgerPoCFixture.mint(to, r)), 0, ts + 2);
            Block low = a.getHash().compareTo(b.getHash()) < 0 ? a : b;
            Block high = low == a ? b : a;
            f.commitAndApply(low);
            long minted = f.chain.getTotalMinted();
            long baseFee = f.chain.getCurrentBaseFee();

            Throwable t = catchThrowable(() -> f.commitAndApply(high));
            assertThat(t).as("a conflicting certified block is reported, not adopted").isNotNull();
            assertThat(f.chain.getLatestBlock().getHash()).isEqualTo(low.getHash());
            assertThat(f.chain.getTotalMinted()).isEqualTo(minted);
            assertThat(f.chain.getCurrentBaseFee()).isEqualTo(baseFee);
        }
    }

    /**
     * [HC-147] A node that starts from a quorum-signed checkpoint must restore the supply counter
     * and the base fee of that height (they decide the next reward and the fee floor).
     */
    @Test
    void hc147_checkpointStartRestoresTheChainCounters() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            String to = LedgerPoCFixture.VALIDATORS[0].getAddress();
            for (int i = 0; i < 3; i++) f.commitAndApply(f.build(List.of(LedgerPoCFixture.mint(to, f.scheduledReward())), 0));
            Block tip = f.chain.getLatestBlock();
            long minted = f.chain.getTotalMinted();
            long baseFee = f.chain.getCurrentBaseFee();
            assertThat(minted).isPositive();

            com.hybrid.blockchain.Checkpoint cp = new com.hybrid.blockchain.Checkpoint((int) tip.getIndex(), tip.getHash(),
                    tip.getStateRoot(), Crypto.bytesToHex(f.chain.getUTXOSet().canonicalHash()), tip.getTimestamp(), null);
            byte[] digest = Crypto.hexToBytes(cp.computeCheckpointHash());
            for (int i = 0; i < 3; i++) {
                TestKeyPair v = LedgerPoCFixture.VALIDATORS[i];
                cp.getValidatorSignatures().put(v.getAddress(), Crypto.bytesToHex(Crypto.sign(digest, v.getPrivateKey())));
            }
            f.storage.saveCheckpoint(cp);
            // a store that holds the checkpoint and its snapshot, but no tip and no chain counters
            f.storage.del("chain:tip");
            f.storage.del("meta:lastSnapshotHeight");
            f.storage.del("meta:totalMinted");
            f.storage.del("meta:baseFee");

            com.hybrid.blockchain.Blockchain restarted = new com.hybrid.blockchain.Blockchain(f.storage,
                    new com.hybrid.blockchain.Mempool(100), f.consensus);
            restarted.init();
            assertThat(restarted.getLatestBlock().getHash()).as("started from the checkpoint").isEqualTo(tip.getHash());
            assertThat(restarted.getTotalMinted()).isEqualTo(minted);
            assertThat(restarted.getCurrentBaseFee()).isEqualTo(baseFee);
        }
    }

    /**
     * [HC-175] The token registry is replicated state: reverting the block that registered and
     * minted a token removes it with the rest of that block, and the registry is in the state root.
     */
    @Test
    void hc175_theTokenRegistryIsStateInTheRoot() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(17501);
            f.fund(a.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(a.getAddress());
            String meta = "{\"tokenId\":\"T175\",\"name\":\"t\",\"symbol\":\"T\",\"decimals\":0,\"maxSupply\":10}";
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_REGISTER).from(a.getAddress())
                    .to(a.getAddress()).fee(fee).nonce(++n).data(meta.getBytes(StandardCharsets.UTF_8))
                    .sign(a.getPrivateKey(), a.getPublicKey()));
            String rootWithoutToken = f.chain.getState().calculateStateRoot();
            Block reg = f.propose();
            assertThat(reg.getTransactions()).anyMatch(t -> t.getType() == Transaction.Type.TOKEN_REGISTER);
            assertThat(f.chain.getTokenRegistry().tokenExists("T175")).isTrue();

            // the registry is part of the root: the same state without the entry hashes differently
            AccountState without = AccountState.fromMap(withoutTokens(f.chain.getState().toJSON()));
            assertThat(without.calculateStateRoot()).isNotEqualTo(f.chain.getState().calculateStateRoot());
            assertThat(f.chain.getState().cloneState().getToken("T175")).as("travels with clones and snapshots").isNotNull();

            // a block that is reverted takes its registration with it (a losing fork branch)
            f.chain.revertTipForTest();
            assertThat(f.chain.getTokenRegistry().tokenExists("T175")).as("registered only in a reverted block").isFalse();
            assertThat(f.chain.getState().calculateStateRoot()).isEqualTo(rootWithoutToken);
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> withoutTokens(java.util.Map<String, Object> json) {
        json.remove("tokens");
        return json;
    }

    /**
     * [HC-145] A token transaction that passes validation but fails in execution (here: the second of
     * two transfers that together exceed the balance) is included as a charged failure: the sender
     * pays the fee and uses the nonce. It used to be dropped from the block for free, after costing
     * the leader a full re-simulation.
     */
    @Test
    void hc145_aFailingTokenTransactionIsCharged() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(14501);
            f.fund(a.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(a.getAddress());
            String meta = "{\"tokenId\":\"T145\",\"name\":\"t\",\"symbol\":\"T\",\"decimals\":0,\"maxSupply\":0}";
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_REGISTER).from(a.getAddress())
                    .to(a.getAddress()).fee(fee).nonce(++n).data(meta.getBytes(StandardCharsets.UTF_8)).sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_MINT).from(a.getAddress())
                    .to(a.getAddress()).amount(100).fee(fee).nonce(++n).data("T145".getBytes(StandardCharsets.UTF_8)).sign(a.getPrivateKey(), a.getPublicKey()));
            f.propose();
            String to = "hb" + "45".repeat(20);
            for (int i = 0; i < 2; i++) {
                f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.TOKEN_TRANSFER).from(a.getAddress())
                        .to(to).amount(80).fee(fee).nonce(++n).data("T145".getBytes(StandardCharsets.UTF_8)).sign(a.getPrivateKey(), a.getPublicKey()));
            }
            long nativeBefore = f.chain.getState().getBalance(a.getAddress());
            Block b = f.propose();
            assertThat(b.getTransactions().stream().filter(t -> t.getType() == Transaction.Type.TOKEN_TRANSFER).count())
                    .as("both included: the second as a charged failure").isEqualTo(2);
            assertThat(f.chain.getState().getTokenBalance(to, "T145")).isEqualTo(80);
            assertThat(f.chain.getState().getTokenBalance(a.getAddress(), "T145")).isEqualTo(20);
            assertThat(f.chain.getState().getBalance(a.getAddress())).as("two fees paid").isEqualTo(nativeBefore - 2 * fee);
            assertThat(f.chain.getNonce(a.getAddress())).isEqualTo(n);
        }
    }

    /** [HC-157] What is hashed is persisted: the root survives a serialisation round trip; no negative debit. */
    @Test
    void hc157_reputationRoundTripsAndNegativeDebitsFail() throws Exception {
        AccountState s = new AccountState();
        String a = "hb" + "57".repeat(20);
        s.credit(a, 10);
        s.setAccountReputation(a, 0.9);
        assertThat(AccountState.fromMap(s.toJSON()).calculateStateRoot()).isEqualTo(s.calculateStateRoot());
        assertThat(s.cloneState().calculateStateRoot()).isEqualTo(s.calculateStateRoot());
        s.creditToken(a, "T", 5);
        assertThat(catchThrowable(() -> s.debitToken(a, "T", -5))).isInstanceOf(IllegalArgumentException.class);
        assertThat(s.getTokenBalance(a, "T")).isEqualTo(5);
    }

    /** A commit certificate for {@code b} from validators 1..3 (a quorum of 4) in view 0, as sync receives it. */
    private static Block certify(Block b) {
        List<Block.CommitSignature> cert = new java.util.ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            TestKeyPair v = LedgerPoCFixture.VALIDATORS[i];
            com.hybrid.blockchain.consensus.PBFTConsensus.PBFTMessage m = new com.hybrid.blockchain.consensus.PBFTConsensus.PBFTMessage(
                    com.hybrid.blockchain.consensus.PBFTConsensus.Phase.COMMIT, 0, b.getIndex(), b.getHash(), v.getAddress());
            m.sign(v.getPrivateKey());
            cert.add(new Block.CommitSignature(v.getAddress(), 0, com.hybrid.blockchain.HexUtils.encode(m.signature)));
        }
        b.setCommitCertificate(cert);
        return b;
    }

    /** [HC-136] A block applied by sync (certificate, no local vote) advances consensus progress. */
    @Test
    void hc136_aSyncedBlockAdvancesConsensus() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            String to = LedgerPoCFixture.VALIDATORS[0].getAddress();
            Block b = certify(f.build(List.of(LedgerPoCFixture.mint(to, f.scheduledReward())), 0));
            f.chain.applyBlock(b);   // the sync path: no markCommitted by the caller
            assertThat(f.chain.getHeight()).isEqualTo(b.getIndex());
            assertThat(f.consensus.getLastCommittedSeq()).isEqualTo(b.getIndex());
        }
    }

    /** [HC-128] A certified block that fails to apply is not recorded as committed. */
    @Test
    void hc128_aFailedApplyRecordsNoCommit() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            String v0 = LedgerPoCFixture.VALIDATORS[0].getAddress();
            Block tip = f.chain.getLatestBlock();
            Block bad = new Block(tip.getIndex() + 1, tip.getTimestamp() + 1, new java.util.ArrayList<>(), tip.getHash(),
                    tip.getDifficulty(), "ab".repeat(32));   // no execution produces this root
            bad.setValidatorId(v0);
            bad.setSignature(Crypto.sign(bad.signingDigest(), LedgerPoCFixture.VALIDATORS[0].getPrivateKey()));
            certify(bad);
            long before = f.consensus.getLastCommittedSeq();
            assertThat(catchThrowable(() -> f.chain.applyBlock(bad))).isNotNull();
            assertThat(f.consensus.getLastCommittedSeq()).isEqualTo(before);
        }
    }

    /** [HC-136] A node outside the validator set never times out into VIEW_CHANGEs. */
    @Test
    void hc136_aNonValidatorCastsNoViewChange() {
        java.util.Map<String, byte[]> vs = new java.util.LinkedHashMap<>();
        for (TestKeyPair k : LedgerPoCFixture.VALIDATORS) vs.put(k.getAddress(), k.getPublicKey());
        TestKeyPair gateway = new TestKeyPair(13601);
        com.hybrid.blockchain.consensus.PBFTConsensus pbft =
                new com.hybrid.blockchain.consensus.PBFTConsensus(vs, gateway.getAddress(), gateway.getPrivateKey());
        try {
            com.hybrid.blockchain.consensus.PBFTConsensus.PBFTMessenger messenger =
                    org.mockito.Mockito.mock(com.hybrid.blockchain.consensus.PBFTConsensus.PBFTMessenger.class);
            pbft.setMessenger(messenger);
            pbft.triggerViewChange();
            org.mockito.Mockito.verifyNoInteractions(messenger);
            assertThat(pbft.getViewNumber()).isZero();
        } finally {
            pbft.shutdown();
        }
    }
}
