package com.hybrid.blockchain.bench;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Mempool;
import com.hybrid.blockchain.Storage;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.consensus.PBFTConsensus;
import com.hybrid.blockchain.privacy.ZKProofSystem;
import com.hybrid.blockchain.security.QuantumResistantCrypto;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Re-runnable benchmark of one node: crypto primitives and the single-node block pipeline
 * (admission, block creation, pre-vote validation, apply). Run it with
 * {@code scripts/bench.sh}, which also records the hardware.
 *
 * <p>What it does NOT measure: network, gossip, PBFT message rounds, disk fsync behaviour under
 * load from other processes. The pipeline numbers are an upper bound for one node, not network
 * throughput.
 *
 * <p>Method: every operation is warmed up, then measured in {@code ROUNDS} independent rounds.
 * The report gives the median and the min-max over the rounds.
 */
@Tag("benchmark")
public class NodeBenchmark {

    static final int ROUNDS = Integer.getInteger("bench.rounds", 5);
    static final int SENDERS = Integer.getInteger("bench.senders", 100);
    static final int TX_PER_SENDER = Integer.getInteger("bench.txPerSender", 10);

    private final StringBuilder report = new StringBuilder();

    private void line(String fmt, Object... args) {
        String s = String.format(fmt, args);
        System.out.println("[BENCH] " + s);
        report.append(s).append('\n');
    }

    private static double median(double[] v) {
        double[] c = v.clone();
        Arrays.sort(c);
        return c.length % 2 == 1 ? c[c.length / 2] : (c[c.length / 2 - 1] + c[c.length / 2]) / 2;
    }

    private static double min(double[] v) { return Arrays.stream(v).min().orElse(0); }
    private static double max(double[] v) { return Arrays.stream(v).max().orElse(0); }

    interface Op { void run() throws Exception; }

    /** Microsecond per operation: warm-up, then ROUNDS rounds of {@code iters} calls. */
    private void micro(String label, int iters, Op op) throws Exception {
        for (int i = 0; i < Math.max(1, iters); i++) op.run();          // warm-up = one full round
        double[] usPerOp = new double[ROUNDS];
        for (int r = 0; r < ROUNDS; r++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) op.run();
            usPerOp[r] = (System.nanoTime() - t0) / 1e3 / iters;
        }
        double med = median(usPerOp);
        line("| %-38s | %10.1f | %10.0f | %9.1f-%-9.1f |", label, med, 1e6 / med, min(usPerOp), max(usPerOp));
    }

    @Test
    void run() throws Exception {
        line("HybridChain node benchmark");
        line("java=%s %s, os=%s %s, cores=%d, maxHeapMB=%d",
                System.getProperty("java.vendor"), System.getProperty("java.version"),
                System.getProperty("os.name"), System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory() >> 20);
        line("config: DEBUG=%s REQUIRE_QUANTUM_SIG=%s rounds=%d senders=%d txPerSender=%d",
                System.getProperty("DEBUG"), System.getProperty("REQUIRE_QUANTUM_SIG"), ROUNDS, SENDERS, TX_PER_SENDER);
        line("");
        cryptoPrimitives();
        line("");
        pipeline();

        String out = System.getProperty("bench.out");
        if (out != null && !out.isBlank()) {
            Path p = Paths.get(out);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, report.toString(), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
    }

    private void cryptoPrimitives() throws Exception {
        line("## Primitives (one thread)");
        line("| %-38s | %10s | %10s | %19s |", "operation", "us/op med", "ops/s", "us/op min-max");
        line("|%s|%s|%s|%s|", "-".repeat(40), "-".repeat(12), "-".repeat(12), "-".repeat(21));

        TestKeyPair k = new TestKeyPair(4242);
        BigInteger priv = k.getPrivateKey();
        byte[] pub = k.getPublicKey();
        byte[] kb = new byte[1024];
        byte[] digest = Crypto.hash("bench".getBytes(StandardCharsets.UTF_8));
        byte[] sig = Crypto.sign(digest, priv);

        micro("SHA-256, 1 KiB", 20_000, () -> Crypto.hash(kb));
        micro("ECDSA secp256k1 sign", 500, () -> Crypto.sign(digest, priv));
        micro("ECDSA secp256k1 verify", 500, () -> Crypto.verify(digest, sig, pub));

        KeyPair dk = QuantumResistantCrypto.generateDilithiumKeyPair(2);
        byte[] dsig = QuantumResistantCrypto.signDilithium(digest, dk.getPrivate());
        micro("ML-DSA (Dilithium2) sign", 200, () -> QuantumResistantCrypto.signDilithium(digest, dk.getPrivate()));
        micro("ML-DSA (Dilithium2) verify", 200, () -> QuantumResistantCrypto.verifyDilithium(digest, dsig, dk.getPublic()));

        Transaction tx = new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(k.getAddress())
                .to("hb" + "00".repeat(20)).amount(1).fee(1).nonce(1).sign(priv, pub);
        micro("signed transfer: Transaction.verify", 500, tx::verify);
        micro("signed transfer: canonical encode", 5_000, tx::serializeCanonical);

        ZKProofSystem.OwnershipProof proof = ZKProofSystem.OwnershipProof.create(priv.toByteArray(), pub);
        micro("ZK ownership proof verify (Schnorr)", 20, () -> proof.verify(pub));
    }

    private void pipeline() throws Exception {
        int perBlock = SENDERS * TX_PER_SENDER;
        line("## Single-node block pipeline (%d signed transfers per block, %d senders)", perBlock, SENDERS);
        line("Stages are timed separately; 'end to end' = admission + createBlock + validateBlock + apply.");

        Path dir = Files.createTempDirectory("bench-node-");
        TestKeyPair[] validators = {new TestKeyPair(1), new TestKeyPair(2), new TestKeyPair(3), new TestKeyPair(4)};
        Map<String, byte[]> vs = new LinkedHashMap<>();
        for (TestKeyPair v : validators) vs.put(v.getAddress(), v.getPublicKey());
        TestKeyPair leader = validators[0];
        Storage storage = new Storage(dir.toString(), HexUtils.decode("00112233445566778899001122334455"));
        PBFTConsensus consensus = new PBFTConsensus(vs, leader.getAddress(), leader.getPrivateKey());
        Blockchain chain = new Blockchain(storage, new Mempool(Math.max(10_000, perBlock * 2)), consensus);
        try {
            chain.init();
            long fee = Math.max(1, chain.getCurrentBaseFee());
            long perSenderNeed = (long) (ROUNDS + 1) * TX_PER_SENDER * (1 + fee * 4) + 10;   // headroom for base-fee rises

            // Setup (not timed): the leader earns block rewards, then funds every sender.
            while (chain.getState().getBalance(leader.getAddress()) < perSenderNeed * SENDERS + 1_000) {
                propose(chain, consensus, leader);
            }
            TestKeyPair[] senders = new TestKeyPair[SENDERS];
            for (int i = 0; i < SENDERS; i++) senders[i] = new TestKeyPair(900_000 + i);
            int funded = 0;
            while (funded < SENDERS) {
                int batch = 0;
                long nonce = chain.getNonce(leader.getAddress());
                while (funded < SENDERS && batch < 15) {
                    addWithRetry(chain, new Transaction.Builder().type(Transaction.Type.ACCOUNT)
                            .from(leader.getAddress()).to(senders[funded].getAddress()).amount(perSenderNeed)
                            .fee(Math.max(1, chain.getCurrentBaseFee())).nonce(++nonce)
                            .sign(leader.getPrivateKey(), leader.getPublicKey()));
                    funded++;
                    batch++;
                }
                propose(chain, consensus, leader);
            }

            // Warm-up round (not reported), then ROUNDS measured rounds.
            double[] admit = new double[ROUNDS], create = new double[ROUNDS], validate = new double[ROUNDS],
                    apply = new double[ROUNDS], e2e = new double[ROUNDS];
            for (int r = -1; r < ROUNDS; r++) {
                Thread.sleep(1200);   // let every sender's rate-limit bucket refill (not timed)
                long admitNs = 0;
                List<Transaction> txs = new ArrayList<>(perBlock);
                long blockFee = Math.max(1, chain.getCurrentBaseFee());
                for (TestKeyPair s : senders) {
                    long n = chain.getNonce(s.getAddress());
                    for (int j = 0; j < TX_PER_SENDER; j++) {
                        txs.add(new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(s.getAddress())
                                .to(leader.getAddress()).amount(1).fee(blockFee).nonce(++n)
                                .sign(s.getPrivateKey(), s.getPublicKey()));
                    }
                }
                for (Transaction t : txs) {          // signing is the client's work: not timed
                    admitNs += addWithRetry(chain, t);
                }
                long t1 = System.nanoTime();
                Block b = chain.createBlock(leader.getAddress(), 2000);
                b.setValidatorId(leader.getAddress());
                b.sign(leader.getPrivateKey());
                long t2 = System.nanoTime();
                chain.validateBlock(b);
                long t3 = System.nanoTime();
                consensus.markCommitted(b.getHash(), b.getIndex(), b.getValidatorId());
                chain.applyBlock(b);
                long t4 = System.nanoTime();

                int included = (int) b.getTransactions().stream().filter(t -> t.getType() == Transaction.Type.ACCOUNT).count();
                if (included != perBlock) throw new IllegalStateException("block holds " + included + " of " + perBlock + " transfers");
                if (r < 0) continue;
                admit[r] = perBlock / (admitNs / 1e9);
                create[r] = perBlock / ((t2 - t1) / 1e9);
                validate[r] = perBlock / ((t3 - t2) / 1e9);
                apply[r] = perBlock / ((t4 - t3) / 1e9);
                e2e[r] = perBlock / ((admitNs + t4 - t1) / 1e9);
            }
            line("| %-38s | %12s | %21s |", "stage", "tx/s median", "tx/s min-max");
            line("|%s|%s|%s|", "-".repeat(40), "-".repeat(14), "-".repeat(23));
            row("admission (addTransaction)", admit);
            row("createBlock (select + simulate)", create);
            row("validateBlock (pre-vote check)", validate);
            row("applyBlock (execute + commit)", apply);
            row("end to end, one node", e2e);
            line("final height %d", chain.getHeight());
        } finally {
            try { chain.shutdown(); } catch (Exception ignored) { }
            try { FileUtils.deleteDirectory(dir.toFile()); } catch (Exception ignored) { }
        }
    }

    /**
     * Admits one transaction and returns the nanoseconds spent inside {@code addTransaction}.
     * The per-sender rate limiter (burst 20, +10 per second) can refuse a call; the wait before the
     * retry is not counted.
     */
    private static long addWithRetry(Blockchain chain, Transaction t) throws Exception {
        while (true) {
            long t0 = System.nanoTime();
            try {
                chain.addTransaction(t);
                return System.nanoTime() - t0;
            } catch (Exception e) {
                if (!"Rate limit exceeded for sender".equals(e.getMessage())) throw e;
                Thread.sleep(250);
            }
        }
    }

    private void row(String label, double[] v) {
        line("| %-38s | %12.0f | %10.0f-%-10.0f |", label, median(v), min(v), max(v));
    }

    private static void propose(Blockchain chain, PBFTConsensus consensus, TestKeyPair leader) throws Exception {
        Block b = chain.createBlock(leader.getAddress(), 2000);
        b.setValidatorId(leader.getAddress());
        b.sign(leader.getPrivateKey());
        consensus.markCommitted(b.getHash(), b.getIndex(), b.getValidatorId());
        chain.applyBlock(b);
    }
}
