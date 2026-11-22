# HybridChain

A permissioned blockchain for IoT data, written in Java 17. A small, fixed set of validators runs PBFT-style consensus, and devices sign their own sensor readings. Gateways relay those readings over MQTT or CoAP into the chain. It is a research prototype, not production software: see [Status](#status) before running it anywhere that matters.

Built by Marc Amgad.

## Author's note

I started this in November 2025 as a small proof-of-work chain in Node.js. That prototype is still in the repository root (`*.js`). I wanted to understand how a blockchain actually works, not just how to call one. The question that kept me going was a practical one. Can several organisations that share IoT devices keep one record of what those devices reported, without trusting a single server? And what does that cost on hardware as small as a gateway or a Raspberry Pi? The Java rewrite in `blockchain-java/` is where most of the work went.

What I learned, mostly the hard way:

- **Consensus has to be deterministic.** I first picked leaders by a reputation score that each node computed for itself. In the first live Docker test, the three surviving nodes after a leader crash picked three different leaders, and the chain stopped. Leader selection is now plain round-robin over the validator set. The failure is written up, with a small TLA+ model, in [`docs/formal/`](blockchain-java/docs/formal/).
- **"Zero-knowledge" code is easy to get wrong.** My range proof verified a commitment to a negative number and leaked every bit of the value, so I removed it ([decision record](blockchain-java/docs/decisions/O-7-unsound-zk-removal.md)).
- **Post-quantum signatures are affordable, but not free.** On the laptop below, an ML-DSA verification is about as fast as an ECDSA one, while signing is about 5 times slower. The real cost is size: a signature of about 2.4 KB on every transaction.
- **Tests that pass prove little on their own.** Several of my early tests asserted the buggy behaviour. Each fix now starts with a test that fails on the old code, and an audit proof-of-concept suite runs in CI.
- **Honest numbers beat impressive ones.** Earlier versions of this README quoted throughput and accuracy figures that no test backed up. The numbers below come from a script you can run yourself.

## What it does

- **Consensus:** PBFT-style. Three phases, view change on leader failure, round-robin leader, signed equivocation evidence and jailing, commit certificates, checkpoints.
- **Ledger:**
  - accounts in a Merkle Patricia Trie with a state root per block, plus a UTXO set;
  - an EIP-1559-style base fee (at most 1/8 change per block);
  - a fixed supply of 21 million: a reward of 50 per block, halving every 210,000 blocks;
  - user-created tokens.
- **Signatures:**
  - secp256k1 ECDSA;
  - ML-DSA (Dilithium) as a second signature, required for `hq` senders only: on a classical `hb` address it is bound to nothing, so it is not required there (HC-156);
  - `hq` addresses that bind both keys to the account.
- **IoT:**
  - a device lifecycle: provision with a manufacturer attestation, activate with the device's own signature, suspend, revoke;
  - device-signed readings (`DeviceReading`) relayed by gateway nodes over MQTT (Paho) and CoAP (Californium);
  - readings stored in state, where contracts can read them.
- **Contracts:** a small stack-based bytecode VM and a WASM engine (Chicory), both gas-metered. Actuator commands are queued and executed only six blocks later.
- **Networking:**
  - mutual-TLS P2P with an internal CA derived from `NETWORK_CA_SEED`;
  - gossip with de-duplication, and block sync;
  - a REST API with challenge-signed JWT login (Spring Boot).
- **Storage:** LevelDB, with values encrypted using AES-GCM (key from `STORAGE_AES_KEY`).
- **Advisory components that never change consensus:** a telemetry anomaly detector (z-score plus ARIMA), validator threat scoring, and federated-learning model updates.

## Benchmarks

Run them yourself (Java 17 and Maven; Linux, macOS, or Git Bash on Windows):

```bash
cd blockchain-java
scripts/bench.sh                      # 5 rounds, 100 senders x 10 transfers per block
ROUNDS=10 SENDERS=200 scripts/bench.sh
MVN_FLAGS=-o scripts/bench.sh         # offline, if the dependencies are already downloaded
```

The script runs [`NodeBenchmark`](blockchain-java/src/test/java/com/hybrid/blockchain/bench/NodeBenchmark.java). It records the CPU, RAM, OS and commit, and writes a file to `blockchain-java/docs/benchmarks/results/`. Every operation is warmed up first and then measured in independent rounds. The tables give the median and the range over the rounds.

**Hardware for the numbers below:**
- Intel Core i7-8565U (4 cores, 8 threads, 1.8 GHz base), 15.9 GB RAM, a laptop on AC power;
- Windows 11, Eclipse Temurin 17.0.18, heap 2 GB;
- run on 2026-11-20 at commit `c3c3ea0`.

Raw output: [`docs/benchmarks/results/2026-11-20-Intel-R-Core-TM-i7-8565U-CPU-1-80GHz.md`](blockchain-java/docs/benchmarks/results/2026-11-20-Intel-R-Core-TM-i7-8565U-CPU-1-80GHz.md).

**Primitives (single thread):**

| Operation | Median | Ops/s |
|---|---|---|
| SHA-256, 1 KiB | 4.3 µs | 234,000 |
| ECDSA secp256k1 sign | 224 µs | 4,460 |
| ECDSA secp256k1 verify | 351 µs | 2,850 |
| ML-DSA (Dilithium2) sign | 1.20 ms | 830 |
| ML-DSA (Dilithium2) verify | 227 µs | 4,410 |
| Signed transfer, full `Transaction.verify` | 233 µs | 4,290 |
| Schnorr ownership-proof verify (used for PUF telemetry) | 32 ms | 31 |

**Single-node block pipeline:** 1,000 signed transfers per block, from 100 senders.

| Stage | Median tx/s | Range |
|---|---|---|
| Admission to the mempool (`addTransaction`) | 2,130 | 1,460-2,480 |
| Block creation (`createBlock`: select and simulate) | 2,370 | 1,790-3,080 |
| Pre-vote check (`validateBlock`) | 88,000 | 78,000-141,000 |
| Apply (`applyBlock`: execute and commit to LevelDB) | 1,660 | 1,450-2,310 |
| **End to end, one node** | **630** | 570-860 |

How to read these numbers:

- **They describe one node in one process.** There is no network, no gossip and no PBFT message round. They are an upper bound for one validator, not the throughput of a network.
- **Measured before the audit fixes.** These figures are from `c3c3ea0`. Since then `hb` transactions need only ECDSA (HC-156), signatures are verified once per transaction (HC-148), and the pre-vote check executes the block (HC-140), so it is no longer as cheap as the table shows. Re-run `scripts/bench.sh` for current numbers.
- **The ownership-proof row is out of date:** verification now uses BouncyCastle and takes about 0.35 ms on the audit host (HC-178, `OwnershipProofFastPathTest`).
- **The block interval sets the network ceiling.** It is 60 s (`Config.TARGET_BLOCK_TIME_MS`), with at most 2,000 transactions per block, so a network commits at most about 33 transactions per second. The pipeline above is not the bottleneck.
- **Laptop numbers vary.** Turbo boost and thermal throttling move the range by about 30 %.

The other benchmarks are:
- [`LeaderDivergenceBenchmark`](blockchain-java/docs/benchmarks/phase1_results.md): reputation-weighted vs round-robin leader agreement, with a fixed seed;
- [`EdgeReadinessProbe`](blockchain-java/EDGE_DEPLOYMENT.md): per-operation cost for sizing a Raspberry Pi.

## Quick start

```bash
cd blockchain-java
mvn -DskipTests package        # builds target/blockchain-java-1.0-SNAPSHOT.jar
mvn verify                     # full test suite (about 840 tests, 6-8 minutes)
```

To run a local network, use the fault-injection harness. It starts 4 or 7 validators in Docker on one machine, with fresh random keys, and checks safety and liveness after each fault:

```bash
harness/fault-injection/run.sh 4 baseline
```

See [`harness/fault-injection/README.md`](blockchain-java/harness/fault-injection/README.md), and [`harness/iot-lab/`](blockchain-java/harness/iot-lab/) for a gateway with an MQTT broker and simulated devices.

**Key material:**
- Generate keys with `scripts/generate_keys.sh` ([key rotation guide](blockchain-java/docs/KEY_ROTATION.md)).
- Outside `DEBUG`, a node refuses to start without `NODE_PRIVATE_KEY`, `STORAGE_AES_KEY`, `NETWORK_CA_SEED` and `JWT_SECRET`.
- It also refuses any of those keys set to a value that has been published.
- Set `VALIDATOR_PUBKEYS`, the comma-separated validator public keys, identically on every node. A missing value is not rejected; it silently gives an empty validator set.

## Repository layout

| Path | What is there |
|---|---|
| `blockchain-java/src/main/java/com/hybrid/` | the node: `App` (entry point), `blockchain/` (ledger, VM, storage), `consensus/`, `p2p/`, `api/`, `security/`, `lifecycle/`, `identity/`, `ai/` |
| `blockchain-java/src/test/` | unit, integration and audit proof-of-concept tests |
| `blockchain-java/harness/` | Docker fault-injection harness and IoT lab |
| `blockchain-java/docs/` | architecture explainer, design records, formal model, audit reports, benchmark data |
| `*.js` (root) | the original Node.js prototype, kept for history; not maintained |

Good places to start reading:
- [`docs/HYBRIDCHAIN_EXPLAINED.md`](blockchain-java/docs/HYBRIDCHAIN_EXPLAINED.md): what each part does;
- [`docs/ARCHITECTURE_DEEP_DIVE.md`](blockchain-java/docs/ARCHITECTURE_DEEP_DIVE.md): byte layouts and protocol detail.

## Status

This is a single-developer research prototype. Every test result so far comes from one machine, including the Docker networks; there has been no multi-machine deployment.

A full audit in November 2026 (HEAD `c3c3ea0`) found serious problems in the core. Proof-of-concept tests reproduced them, for example:
- validators voted on a block before executing it, so one block that could not be applied halted the chain;
- an account could halt the chain with two token mints that together exceeded the token's cap;
- a block could carry an unsigned, sender-less transfer;
- a contract transaction could move the balance of any account that had no code;
- a contract call could increase its own gas.

All Critical and High findings and the Medium ones are fixed on the branch `fix/audit-2026-11` (HC-145 and HC-148 in part; the UTXO model, HC-176, awaits a design decision), one commit per finding (`fix(HC-xxx): ...`), each with a regression test. Most consensus-rule changes take effect from genesis (activation height 0), so an existing network must restart from fresh storage. The consensus changes still need a live multi-validator run, and there has still been no multi-machine deployment: run HybridChain only in a lab, or between operators who trust each other. Earlier audit rounds and their fixes are in [`docs/audit/`](blockchain-java/docs/audit/).

To report a security problem, open a GitHub issue that does not include exploit details, and ask for a private contact.

## License

Non-Commercial Source-Available License: see [LICENSE](LICENSE). It is not an OSI open-source licence; commercial use needs permission.
