# 01 — Baseline (Phase 0)

## Repository state

| Item | Value |
|---|---|
| Branch / commit | `main` @ `05a4ecb39580195ca2933c5d336ba979b042e00b` |
| Working tree | clean; 0 commits ahead of `origin/main` |
| Other branches | none (only `origin/main`) |
| Submodules | none |
| Licence | Non-Commercial Source-Available (see register C-22) |

### Tracked files that look generated or obsolete

| Path | Note |
|---|---|
| `scripts/__pycache__/*.pyc`, `scripts/security_toolkit/__pycache__/*.pyc` | compiled Python, should not be tracked |
| `blockchain-java/lib/jackson-*-2.15.2.jar` | old Jackson jars; the build uses 2.22.3 from the BOM. Unused by Maven, but they look like a dependency to readers and scanners |
| Repository root `*.js`, `package.json` | the earlier Node.js implementation; not part of the Java build |
| `scripts/iot_simulator.py` | a 15-line wrapper around `security_toolkit_runner`. The toolkit targets P2P port 6001; it is not a device simulator for the Java gateway path |
| `blockchain-java/*.txt` logs (`test_output*.txt`, `pbft_test2.txt`, …) | present on disk; ignored, not tracked |

## Environment

| Item | Value |
|---|---|
| Host | Windows 11 Home 10.0.26200, Intel i7-8565U (4 cores / 8 threads), 15.9 GB RAM |
| Java | OpenJDK 17.0.18 (2026-01-20) |
| Maven | 3.9.14, offline mode (`-o`) |
| Docker | Engine 29.3.1, linux/amd64, Docker Desktop VM 8 vCPU / 7.7 GB |
| Python | 3.13.7 (harness checker) |

This laptop limits the planned 10,000-device and 24-hour runs (see 04_TEST_PLAN).

## Build and test baseline

Command: `mvn -o clean verify` (compile, all tests, JaCoCo report and coverage gate). It was run
in `blockchain-java/` on 2026-10-25.

| Result | Value |
|---|---|
| Build | **SUCCESS** in 5 min 4 s |
| Tests | **746 run, 0 failures, 0 errors, 0 skipped** |
| Known failing tests | none |
| Known flaky tests | none observed in this run. Earlier: `ChallengeLoginTest` was order-dependent (fixed in `96de6dd`) |
| Compiler warnings | 1: `PeerNetworkTest:33` uses a deprecated `PeerManager.onPeerConnected` |
| Coverage gate | met |
| Line / branch coverage | **77.3 % / 64.1 %** |

Coverage by package (line / branch):

| Package | Line | Branch | | Package | Line | Branch |
|---|---|---|---|---|---|---|
| `com.hybrid` (production `App`) | **0.0** | 0.0 | | `consensus` | 90.7 | 74.1 |
| `blockchain` (core) | 77.0 | 63.0 | | `identity` | 77.7 | 59.1 |
| `api` | **52.4** | 47.4 | | `lifecycle` | 92.7 | 71.6 |
| `ai` | 87.7 | 74.4 | | `p2p` | 95.0 | 81.2 |
| `security` | 87.0 | 67.9 | | `privacy` | 77.3 | 61.1 |

Selected classes:

| Class | Line coverage | Note |
|---|---|---|
| `IoTRestAPI` | 34.3 % | |
| `PeerNode` | 50.7 % | |
| `AbstractIoTMessageAdapter` | 62.0 % | its success path is never asserted (HC-113) |
| `MQTTAdapter` | 70.7 % | |
| `CoAPAdapter` | 88.5 % | high line coverage without a single accepted reading |

**Test run configuration differs from production.** Surefire sets `-DDEBUG=true` and
`-DREQUIRE_QUANTUM_SIG=false`; production defaults are `DEBUG=false` and
`REQUIRE_QUANTUM_SIG=true`. Every test therefore validates ECDSA-only transactions that a
production node rejects. This is how HC-109 went unnoticed.

**Not run, for lack of tools offline:**
- dependency vulnerability scan (OSV);
- SpotBugs;
- mutation testing (PIT).

These plugins or CLIs are not in the local cache, and downloading them needs approval. The last
recorded scan is in `audit/evidence/osv_raw.json`. The dependency vulnerability state is
**unverified today**.

## Live fault-injection evidence (from 2026-10-24)

Both runs below are single-host Docker networks, so they say nothing about multiple machines or
independent operators.

| Run | Validators | Phases passed | Notes |
|---|---|---|---|
| `20261024T205908Z-N4` | 4 | 13 / 13 | the 10 % loss remained on v1–v3 after `loss/during`, so the later phases ran under it; fixed in `fae91f8` |
| `20261024T215848Z-N7` | 7 | 13 / 13 | leftover-netem check active, clean |

The raw results are in `harness/fault-injection/results/`, which git does not track.

## Feature inventory (actual implementation)

The production source is 22,153 lines in 95 files; the tests are 22,211 lines in 191 files.

| Feature | Status | Evidence / note |
|---|---|---|
| PBFT consensus (`consensus/PBFTConsensus`) | **Implemented** | static set; quorum ⌈(n+f+1)/2⌉; durable signing record; NEW_VIEW; per-view quorums. Level 4 |
| Account model + UTXO | Implemented | supply invariant property test (level 2) |
| State root | Implemented | `hashWithDomain("HYBRIDCHAIN-STATE-ROOT-v2", MPT account root, canonical hashes of SSI, lifecycle, sensor readings, …)` (`AccountState:584`). Accounts are provable via MPT proofs; the other sections are not. Golden test |
| LevelDB storage | Implemented | atomic `WriteBatch` per block (HC-089) |
| REST API | Implemented | plain HTTP (C-11); challenge-response login |
| P2P | Implemented | TCP, thread per connection, mTLS through the network CA |
| MQTT ingress (`api/MQTTAdapter`) | **Partial, broken in production** | HC-108/109/110/114 |
| CoAP ingress (`api/CoAPAdapter`) | **Partial, broken** | HC-112, plus everything MQTT has |
| Device lifecycle (`lifecycle/DeviceLifecycleManager`) | Implemented, **unreachable on a live network** | PROVISION needs a trusted manufacturer; no code registers one (HC-107) |
| Device-signed readings (`lifecycle/DeviceReading`) | **Implemented** | the validation rule is tested at level 2 |
| `TELEMETRY_BATCH` | Partial | readings are unauthenticated, logged but not used in state (HC-116) |
| DIDs / verifiable credentials (`identity/`) | Implemented | DID revocation enforced in `resolveDID` |
| JWT auth, challenge login | Implemented | |
| mTLS | Implemented | network CA from `NETWORK_CA_SEED`, a shared secret (C-16) |
| WASM contracts (Chicory) | Implemented | floating point and SIMD refused (HC-098) |
| Bytecode VM (`Interpreter`) | Implemented | |
| ZK proofs (`privacy/ZKProofSystem`) | Partial | custom Schnorr ownership proof (C-18); range and threshold proofs removed (O-7) |
| Post-quantum signatures | Partial | ML-DSA-65 (BouncyCastle 1.86) on transactions; bound to the address only for `hq` accounts (C-17); P2P/TLS/blocks are classical |
| Anomaly detection | Advisory only | runs after a block is accepted, never in the state transition (HC-026) |
| Federated learning | Partial | updates and commits on-chain; aggregation is node-local |
| Differential privacy | Weak | fails open at ε ≤ 0, no privacy accounting (C-8, still open) |
| Fee prediction / threat scoring (`ai/`) | Heuristic | not trained models; see Phase 6 later |
| Governance / multisig | **Unwired** | `MultiSigManager.executeProposal` is never called (C-14) |
| Checkpoint broadcast, FL model broadcast | **Dormant in production** | `Blockchain.peerNode` is never set by the production `App` |
| Hardware sensors (`HardwareManager`) | Simulated | contracts read sensor values from chain state (HC-058) |

## Configuration defaults that matter for IoT

| Setting | Default | Source |
|---|---|---|
| `REQUIRE_QUANTUM_SIG` | `true` | `Config.java:42` |
| `NODE_ROLE` | `OBSERVER` (harness: `VALIDATOR`) | `Config.java:155` |
| `COAP_PORT` | 5683; CoAP starts only for `GATEWAY` | `Config.java:158`, `IoTRestAPI:90` |
| `MQTT_BROKER_URL` | `tcp://localhost:1883`; MQTT starts on **every** node | `MQTTAdapter`, `IoTRestAPI:89` |
| `BASE_FEE_INITIAL` | 0; floor 1 after the first block | `Config.java:94`, `FeeMarket:55` |
| `TARGET_BLOCK_TIME_MS` | 60,000 (final) | `Config` |
| `MAX_BLOCK_SIZE` / `MAX_TRANSACTIONS_PER_BLOCK` | 2 MiB / 2,000 | `Config` |
| `MAX_NONCE_GAP` | 100 | `Config.java:160` |
| `DeviceReading.MAX_SKEW_MS` | ±10 min against block time | `DeviceReading:33` |
| Ingress rate limit | 200 burst, 100/min per source | `RateLimiter.Presets.apiLimiter` |
| Mempool | 1,000 transactions, no time-based expiry | `Mempool:50` |

## Re-verification of earlier findings

Each regression test named below ran in today's baseline and passed. Status is checked against
the current source, not taken from the earlier register.

| ID | Subject | Current status | Evidence level |
|---|---|---|---|
| C-1 / HC-095 | vote state not durable | fixed | 2 (`SigningRecordTest`) and 4 (restart phases) |
| C-2 / HC-096 | sync trusts one peer | fixed | 2 (`SyncPeerSelectorTest`) |
| C-3 / HC-097 | replayed reading rolls value back | fixed | 2 (`ReadingReplayTest`) |
| C-4 / HC-094 | proposer equivocation not slashable | **open** | 1 |
| C-5 / HC-098 | floating-point WASM | fixed | 2. An ARM64 golden-root comparison is not done |
| C-6 / HC-099 | WebSocket unbounded, origin `*` | **open**: `WebSocketConfig:21` still `setAllowedOrigins("*")` | 1 |
| C-7 / HC-100 | SECURITY.md is a template | **open**: unchanged | 1 |
| C-8 / HC-101 | DP fails open | **open**: `DPMechanism:26,44` return raw values when ε ≤ 0 | 1 |
| C-9 / HC-102 | cross-view quorums | fixed (jail is still permanent: open) | 2 (`SameViewQuorumTest`) |
| C-10 / HC-103 | no lower bound on block time | fixed | 2 (`ProposalVotingTest` e) and 4 (clock-skew ±30 s) |
| C-11 | plain HTTP | **open**: no `server.ssl` configuration | 1 |
| C-12 | no multi-machine evidence | **open** | — |
| C-13 | no load, soak or crash testing | **open** (fault injection exists, no soak or crash-point tests) | — |
| C-14 | static validators, unwired governance | **open** | 1 |
| C-15 | no independent review | **open** | — |
| C-16 | shared network secrets | **open** | 1 |
| C-17 | PQ covers `hq` accounts only | **open** (by design) | 1 |
| C-18 | custom Schnorr proof | **open** | 1 |
| C-19 | ≈4.6 tx/s ceiling | **open**; re-measured for telemetry in 02_IOT_THEORY (4.28 tx/s) | 2 (measured sizes) |
| C-20 | production `App` untested | **open**: 0 % coverage | 2 (JaCoCo) |
| C-21 | platform out of support | **open**: Spring Boot 3.5.16 (OSS support ended 2026-06), Java 17 | 1 |
| C-22 | non-commercial licence | **open** | 1 |
| C-23 / HC-104 | client transactions not gossiped | fixed | 2 and 4 (equivocation phase) |
| C-24 / HC-105 | lagging view never catches up | fixed | 2 and 4 |
| C-25 / HC-106 | sync requests deduplicated | fixed | 2 and 4 |

## Reproducibility limitations

- All live evidence comes from one laptop: one Docker host, one operator, simulated network faults.
- Timing-dependent phases (liveness timeouts) depend on host load. The harness records timestamps but not host CPU load.
- The harness results directory is not tracked. Evidence lives in the findings register and in these documents.
- No physical device, MQTT broker deployment, or second machine has been used yet.
