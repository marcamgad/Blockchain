# 04 — Proposed test plan (Phases 2–4), in reviewable stages

## Principles

- Every stage ends in a reviewable commit set and a recorded run. Nothing proceeds while the previous stage is red without an explanation.
- Each defect gets a failing test first, then the smallest fix, one commit per finding (HC-xxx). Consensus-visible changes go behind an activation height.
- **The laboratory reproduces the failures first.** HC-107 … HC-112 mean a Docker IoT lab built today would fail on its first reading. That failure is itself the first level-3 evidence, and it is recorded before any fix.
- All telemetry is synthetic and labelled `"synthetic": true` in the device payload and in every result file.
- Device keys are derived from a per-device seed (`seed = H("HC-LAB-DEVICE-v1", fleetSeed, index)`), so every device has its own key and runs are reproducible. Lab seeds are never used outside the lab.

## Stage 2a — Minimal lab that records today's behaviour (≈2 days)

Built on the existing harness (`gen.sh`, `run.sh`, `check.py`):

| Component | Implementation | New dependency? |
|---|---|---|
| 4 / 7 validators | existing compose files | no |
| Gateway | one more `hybridchain-node` with `NODE_ROLE=GATEWAY` (CoAP and MQTT on, not a validator) | no |
| MQTT broker | `eclipse-mosquitto:2` container, authentication and TLS off in 2a | **yes, Docker image pull (needs approval)** |
| Virtual devices | Java tool `harness.VirtualDeviceFleet` in test-classes, run like `EquivocationEvidenceTool`; uses `DeviceReading.sign`, Paho MQTT and Californium's CoAP client, all already in the build | no |
| Independent verifier | `check.py` extension that re-verifies device signatures from block data with a second implementation (Python `ecdsa`/`coincurve` would be a download; alternative: a small verifier written from the spec in Java, sharing no classes with `DeviceReading`) | download only for the Python option |
| Results | JSONL and Markdown per run, as today | no |

Device-fleet settings:
- number of devices;
- sampling interval;
- transport (MQTT, CoAP or REST);
- offline windows;
- clock drift;
- duplicate and replay rate;
- malicious fraction (forged signature, wrong device id, stale timestamp, revoked device).

The virtual devices share a few TCP connections. They exercise the protocol path, not one network
stack per device, and the reports will say so.

**Expected result of 2a:** L-1 fails (HC-107 … HC-109). Recorded, not hidden.

## Stage 2b — Fix the ingress path, one finding per commit (≈4–6 days)

Order: HC-107 (manufacturer trust through genesis configuration) → HC-109 → HC-108 → HC-111 →
HC-112 → HC-110 (pending-aware nonce first; batching in stage 2c) → HC-114 (gateway-only MQTT,
persistent session, deduplication, bounded queue) → HC-117 (authenticated reads) → device `seq`
counter (`HC-IOT-READING-v2`, activation height).

Each fix makes the corresponding lab check green.

### Lab integration checks

| ID | Check (expected behaviour) | Programme item |
|---|---|---|
| L-1 | valid device-signed reading, MQTT and CoAP, is included in a block and is contract-visible | 2.3-1 |
| L-2 | invalid signature rejected; nothing stored | 2.3-2 |
| L-3 | modified payload rejected | 2.3-3 |
| L-4 | exact duplicate: no second contract-visible effect; storage and fee effect documented | 2.3-4 |
| L-5 | an older signed reading cannot overwrite a newer one | 2.3-5 |
| L-6 | out-of-order readings follow the documented `seq` policy | 2.3-6 |
| L-7 | revoked device: new readings rejected | 2.3-7 |
| L-8 | re-provisioning with a new key: readings signed with the old key rejected | 2.3-8 |
| L-9 | gateway restart: buffered readings are delivered once, not corrupted | 2.3-9 |
| L-10 | broker restart: QoS 1 messages delivered after reconnect | 2.3-10 |
| L-11 | validator restart: committed readings and state root unchanged | 2.3-11 |
| L-12 | gateway A cannot submit as device B without B's key | 2.3-12 |
| L-13 | tenant X cannot read tenant Y's records (after HC-117) | 2.3-13 |
| L-14 | an invalid reading cannot trigger a contract action | 2.3-14 |
| L-15 | all honest validators end on the same block hashes, state root and sensor values | 2.3-15 |

Each check records expected and actual behaviour, the logs at failure (as the harness already
does), the metrics and the verdict.

## Stage 2c — Batch commitment (model B/E) (≈1 week, design review first)

A gateway collects device-signed readings and commits a Merkle root in one transaction per block.
The raw readings stay on the gateway. A proof API serves leaf + path + root + block. This needs a
short design document (format, activation height, retention) before any code.

## Stage 3 — Extreme testing (≈2–3 weeks; can run in parallel with 2c)

| Area | Work | Tooling |
|---|---|---|
| Byzantine consensus (programme 3.1) | harness scenarios: equivocating proposer, double voter (exists), mute leader, vote delay and reorder, kill after vote before persist, kill after persist before send, repeated view changes | harness. A small "Byzantine mode" switch in a test-only node build, never in the production jar |
| Invariants | checked after every phase: no conflicting finalised blocks; no honest double sign (signing records compared); no committed transaction lost; convergence | `check.py` |
| Crash consistency (3.2) | crash-point injection at each persistence boundary with a test-only hook (`Storage` batch boundaries, tip update, snapshot), then restart and compare with a **reference state machine** written separately from `Blockchain` (accounts, nonces, fees, supply) | JUnit; the reference model is new code with no shared classes |
| Crypto (3.3) | malformed, truncated and oversized keys and signatures; cross-domain reuse (block / vote / reading / attestation tags); ML-DSA provider failure; which paths are PQ | JUnit |
| Fuzzing / properties (3.4) | transaction, block, P2P message, `DeviceReading`, CoAP and MQTT payloads; encode/decode round trips; supply invariant (exists) | jqwik and/or Jazzer: **downloads, need approval**. A bounded run goes in CI |
| Mutation testing | consensus, accounting, ingress | PIT: **download, needs approval** |
| Resource exhaustion (3.5) | oversized payloads, connection storms, slowloris on P2P and REST, many invalid signatures, mempool flooding; only against the local lab | harness and a small load tool |
| Soak (3.6) | 1 h and 6 h on this laptop; 24 h if the machine can be left on. Record heap, GC, threads, file descriptors, disk, queues, error rate and state-root agreement every minute | `/api/v1/metrics` and `docker stats`, sampled to CSV |

## Stage 4 — Performance (≈1–2 weeks)

Workloads:
- transfers, UTXO, device registration, single telemetry, batches, contracts, hybrid-signature-heavy traffic, mixed traffic, invalid traffic;
- fleets of 100 → 1,000 → 10,000 virtual devices;
- 4 and 7 validators.

Metrics:
- accepted and rejected transactions per second;
- p50, p95 and p99 latency from device signing to block inclusion and to commit certificate. The device clock, gateway receipt, block timestamp and the observer's wall clock are recorded separately, and which steps a latency includes is stated;
- CPU, memory, disk and network per container.

Method:
- warm-up excluded;
- five runs per point, with variance reported;
- Docker resource limits fixed and recorded;
- protocol ceilings (02 §1.4) are kept apart from measurements;
- profiling with JFR (in the JDK, no download) before any optimisation.

Baselines are planned in two steps. The first is the "signed database" and "signed log"
baselines, which are cheap to build locally. Comparison with an established permissioned chain
(Fabric, Besu, CometBFT) needs their images and is only meaningful with equivalent semantics;
whether to do it will be decided after stage 4's own numbers exist.

**Host limits:**
- This laptop (4 cores, Docker VM 8 vCPU / 7.7 GB) can run 4–7 validators, a gateway, a broker and about 1,000 virtual devices. 10,000 devices is likely to be limited by the host, not the protocol, and that will be reported as such.
- The 60 s block time makes each data point slow: a 1,000-block run is about 17 hours.

## After the lab: Phases 5–9 (research)

These are not started yet, because their recommendations depend on what stages 2–4 show:
- the cryptocurrency, AI and finance dossiers;
- the competitor verification with primary sources;
- the feature matrix and roadmap.

Already clear from this stage:
- No financial or token feature should be built while HC-107 … HC-110 leave the core IoT path non-functional.
- The licence (C-22) decides adoption more than any feature does.

## Decisions needed before stage 2a

1. Approve pulling `eclipse-mosquitto:2` (Docker Hub).
2. Independent verifier: a separately written Java verifier (no download), or Python with `ecdsa` (pip download)?
3. Later stages: approve jqwik, Jazzer, PIT and OSV-scanner downloads, or skip the corresponding items and record them as limitations.
