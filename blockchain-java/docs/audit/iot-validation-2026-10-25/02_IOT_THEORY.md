# 02 — Is the IoT architecture appropriate? (Phase 1)

All statements below are tied to source locations at commit `05a4ecb`. Each claim gives its
evidence level (see 00_README). The measured numbers come from probes run against the real
classes; the probes are quoted in 03_FINDINGS.

## 1.1 What the code actually supports

The project's own design, readable from `DeviceReading`, `AbstractIoTMessageAdapter` and
`Config.NodeRole`, is **model B/C**:

1. The device holds a secp256k1 key.
2. The device signs `H("HC-IOT-READING-v1", deviceId, payload, timestamp)`.
3. A gateway (`NODE_ROLE=GATEWAY`, CoAP and MQTT) wraps the signed envelope in a `TELEMETRY` transaction, signs it with the gateway's own key, and pays the fee.
4. Validators re-verify the device signature against the key in the device's DID.

No device ever needs blockchain access, an account, a fee balance or a nonce. That is the right
shape for IoT.

| Model | What the device must do | Required on device | Verdict |
|---|---|---|---|
| **A** MCU talks to a validator directly | build a full transaction: 8,132-byte hybrid ML-DSA-65 transaction, fee account, nonce tracking, JWT login, HTTP | ML-DSA signing (≈4 KB secret key, ≈3.3 KB signatures), JSON, TCP/HTTP, persistent nonce | **Unsuitable.** No evidence a constrained MCU can carry this; the Java validator certainly cannot run there |
| **B** device signs, gateway relays | one ECDSA signature over a 32-byte digest and a 396-byte JSON envelope; a clock good to ±10 min | secp256k1 signing (available on Cortex-M class parts in common libraries), RTC or time sync | **Appropriate with changes:** HC-107 … HC-112 must be fixed first, and a per-device counter added (see 1.3) |
| **C** gateway validates and submits | as B; the gateway does authentication, batching and fees | edge Linux box (Pi-class or better) | **Appropriate with changes:** the same fixes, plus batching. Today a gateway gets one reading per 60 s block included (HC-110) |
| **D** several organisations run gateways and validators | as B/C | — | **Not yet determined.** Static validator set (C-14), shared `NETWORK_CA_SEED` and other network-wide secrets (C-16), no multi-machine run (C-12) |
| **E** large fleet, only significant events on-chain | as B, plus off-chain storage of raw readings | — | **Appropriate in theory, and the only model that scales** (see 1.4). Not implemented: `TELEMETRY_BATCH` carries unauthenticated readings and no commitment (HC-116) |

**Where the full node belongs:** on a server or a capable edge gateway, never on the device. The
earlier edge study (`EDGE_DEPLOYMENT.md`) measured the Java node on Raspberry Pi-class hardware.
That supports validators or gateways on Pi 4/5-class boards, not on sensors.

## 1.2 One telemetry event, step by step

Only the device-signed, gateway-relayed path is traced: it is the design the code intends.

| # | Step | Component (source) | Trusted data | Crypto | Validation rule | On failure | Replay protection | Status |
|---|---|---|---|---|---|---|---|---|
| 1 | Device identity is created | `DeviceLifecycleManager.provisionDevice` (`:310`) via `IOT_MANAGEMENT PROVISION` | manufacturer public key | ECDSA attestation by the manufacturer | manufacturer must be in `trustedManufacturers` | `SecurityException` | device id unique | **Broken on a live network**: nothing adds manufacturers (HC-107). Attestation message encoding ambiguous (HC-115) |
| 2 | Activation binds owner, key and DID | `activateDevice(...caller, deviceSignature)` (`:398`) | attested key | device signs `activationDigest(deviceId, owner)` | caller == owner; key == attested key; device signature valid | `SecurityException` | one-way PROVISIONING→ACTIVE | Level 2 (`HC-047` tests) |
| 3 | Device signs a reading | `DeviceReading.sign` (`:62`) | device clock | ECDSA secp256k1, domain `HC-IOT-READING-v1` | — | — | timestamp only | design sound; no counter |
| 4 | Transport | `MQTTAdapter`, `CoAPAdapter` | broker or UDP endpoint | none at the transport (no TLS, DTLS or broker auth configured) | 64 KiB cap, 100/min per device id | message logged and dropped | none at the transport | HC-114 |
| 5 | Gateway checks the reading | `AbstractIoTMessageAdapter.submitDeviceTx` (`:78`) | node wall clock | ECDSA verify against the DID key | `DeviceReading.verify` at wall-clock time | `IllegalArgumentException` | ±10 min window | Level 2 (reject side only, HC-113) |
| 6 | Gateway builds the transaction | same | committed nonce | ECDSA by the gateway (**no ML-DSA**) | — | — | gateway nonce = committed + 1 | **HC-108** fee 0, **HC-109** no ML-DSA, **HC-110** one per block |
| 7 | Admission and gossip | `Blockchain.submitTransaction` → `addTransaction` → `PeerNode.broadcastTransaction` | — | `Transaction.verify` (`:337`) | full `validateTransaction` | client gets 400 or 5.00 | mempool keyed by txid | Level 2 (HC-104) |
| 8 | Consensus | `PBFTConsensus` | ⌈(n+f+1)/2⌉ validators | ECDSA votes, commit certificate | leader check, timeliness, per-view quorum | view change | durable signing record | **Level 4** (live runs, n = 4 and 7) |
| 9 | Execution | `Blockchain.validateTransaction` `TELEMETRY` (`:551`) and apply (`:1482`) | block timestamp | re-verifies the device signature against the DID (revoked DID → `resolveDID` throws) | device ACTIVE; sender is the owner, the device, or relays a valid `DeviceReading` | transaction skipped from the block | ±10 min against block time; reading time strictly increasing per sensor (`AccountState.recordReading:496`, HC-097) | Level 2. PUF devices broken (HC-111) |
| 10 | Persistence | `storage.saveTelemetry` (deferred until block accepted), sensor value in state root v2 | — | state root `HYBRIDCHAIN-STATE-ROOT-v2` | atomic block batch (HC-089) | block rejected as a whole | — | Level 2 |
| 11 | Retrieval | `GET /api/v1/devices/{id}/telemetry` (`IoTRestAPI:711`), `GET /blocks/...` | — | none | range limits | 400/500 | — | **no authorisation**: every `GET /api/**` is public (HC-117) |
| 12 | Independent verification | anyone holding the block | validator public keys | block hash and commit certificate; device signature inside the transaction | re-run `DeviceReading.verify` against the DID **as of that height** | — | — | possible in principle. Needs the DID document at that height, which no API serves with a proof (only accounts have MPT proofs) |

### Five properties the system must keep apart

| Property | What provides it here | Limit |
|---|---|---|
| Device **identity** | manufacturer attestation (step 1) and device consent signature at activation (step 2) | the manufacturer trust list is empty on a live network (HC-107); the key lives in device software unless a secure element is used, and nothing attests that |
| Message **authenticity** | device ECDSA signature, verified at the gateway and by every validator | sound (level 2). The **owner** may also submit telemetry without a device signature; that data is stored but is *not* contract-visible (`isDeviceAuthenticated`, `Blockchain:1789`). The distinction is correct but undocumented for users |
| **Freshness** | device timestamp within ±10 min of block time; strictly newer than the last accepted reading per sensor | depends on device clocks. An exact duplicate relayed twice is two transactions: both stored, the second does not change the contract value. A device that buffers for > 10 min offline loses those readings. No sequence number or epoch |
| **Physical truth** | nothing; a signature cannot prove calibration or an untampered sensor | must be stated in any pilot claim. Anomaly detection is advisory only, by design (HC-026) |
| Record **integrity** | block hash chain, commit certificate (q signatures), state root | sound; level 4 for agreement across validators in the live runs |

## 1.3 MQTT and CoAP integration (static audit, level 1 unless noted)

| Topic | Finding |
|---|---|
| MQTT auth and authz | no username/password or TLS options; default `tcp://localhost:1883`. Anyone who can publish to the broker reaches ingress. Data authenticity still holds through the device signature, but the gateway's fee budget and rate-limit budget are open to anyone (HC-114) |
| Topics, tenants | `blockchain/iot/+/telemetry` and `+/mgmt`; device id taken from the topic. No tenant prefix |
| QoS, duplicates | `subscribe(topic)` uses Paho's default QoS. Duplicates are not suppressed at ingress: a redelivered message becomes a second transaction (and is then rejected or wasted by HC-110) |
| Ordering, reconnect | `setAutomaticReconnect(true)` but `setCleanSession(true)` with `MemoryPersistence`: messages published while the node is disconnected are **lost** |
| Retained messages | not handled: a retained stale reading is re-processed on every reconnect (within the ±10 min window it is accepted again as a new transaction) |
| Which nodes subscribe | MQTT starts on **every** node, validators included (`IoTRestAPI:89`). With a shared broker, every node would submit every reading |
| Backpressure | `submitDeviceTx` is `synchronized` and runs on the Paho callback thread; a slow chain blocks the MQTT client |
| CoAP | starts only for `GATEWAY`. `/telemetry` demands a `value` field that a valid envelope cannot carry (HC-112). No DTLS. Rate limit keyed by device id or remote endpoint |
| Payload limits | 64 KiB at ingress; `DeviceReading.parse` rejects unknown fields; malformed JSON → 400 or log |
| Revocation | DID revocation and device status are both enforced at validation (step 9) |
| Replay independent of transport | per-sensor reading time (HC-097) plus the ±10 min window. A per-device counter would give ordering without trusting device clocks and is **recommended** (see the test plan, item L-6) |

**Recommended freshness design:**
- A monotonically increasing `seq` per device, inside the signed digest. A new domain tag (`HC-IOT-READING-v2`) and an activation height keep this backward compatible.
- An `epoch` that increases on re-provisioning, so the old key's readings can never be re-accepted.
- Accept `seq > last_seq` regardless of clock; keep the timestamp only as a sanity bound.
- Make the offline window explicit: drop it, or allow a configurable longer window *only* together with `seq`.

## 1.4 Should every reading be on-chain?

**Measured inputs** (probe S1–S4, 2026-10-25):

| Quantity | Value |
|---|---|
| Device envelope | 396 B |
| Telemetry transaction, ECDSA only | 1,092 B serialized |
| Telemetry transaction, hybrid ML-DSA-65 | 8,132 B serialized |
| Block | 2 MiB or 2,000 transactions, every 60 s |
| Network ceiling, hybrid | **257 tx per block = 4.28 tx/s** |
| Network ceiling, ECDSA only | 1,920 tx per block = 32 tx/s |

These are protocol ceilings computed from block limits, not measured throughput. Every
validator stores every byte, so multiply by n for total disk.

Architectures compared:
- **A:** every reading is a transaction.
- **B:** raw readings off-chain, one commitment transaction (Merkle root) per gateway per block; 10 gateways assumed.
- **C:** events only. Its cost is the event rate × 8 KB, typically orders of magnitude below A.

| Fleet and rate | Readings/s | Per block | A hybrid GB/day | A hybrid fits? | A ECDSA GB/day | A ECDSA fits? | B raw off-chain GB/day | B on-chain MB/day |
|---|---|---|---|---|---|---|---|---|
| 100 devices @ 1/min | 1.67 | 100 | 1.17 | yes | 0.16 | yes | 0.06 | 117 |
| 1,000 @ 1/min | 16.7 | 1,000 | 11.7 | **no (×4)** | 1.57 | yes | 0.57 | 117 |
| 10,000 @ 1/min | 167 | 10,000 | 117 | **no (×39)** | 15.7 | **no (×5)** | 5.7 | 117 |
| 10,000 @ 1/h | 2.78 | 167 | 1.95 | yes | 0.26 | yes | 0.10 | 117 |
| 1,000 @ 1/10 s | 100 | 6,000 | 70 | **no (×23)** | 9.4 | **no (×3)** | 3.4 | 117 |

One more data point: 100 devices at one reading a minute, all on-chain and hybrid-signed, is
0.43 TB per year per validator.

| | A: every reading | B: off-chain + periodic Merkle root | C: events only |
|---|---|---|---|
| Integrity | per reading, on-chain | per reading, through a Merkle proof against an on-chain root | per event; raw data unprotected unless also committed |
| Storage growth | linear in readings × 8 KB × n validators | constant per gateway on-chain; raw data on the gateway or in object storage | very low |
| Latency to finality | one block (≈60 s) per reading | one block per batch | one block per event |
| Validator load | maximal | minimal | minimal |
| Privacy | every reading is public to every node (HC-117) | raw data stays with its owner; only roots are shared | good |
| Offline devices | bounded by the ±10 min window | gateway buffers and commits later | same as B |
| Disputes | strong | strong, if the raw data is retained and the proof served | weak for anything not recorded |
| Cost | highest | low | lowest |
| Fits HybridChain today | no beyond ≈250 readings per minute network-wide, and 1 per gateway per minute (HC-110) | not implemented | only via single TELEMETRY transactions |

**Recommendation:** B for raw telemetry, plus C for threshold violations, custody changes and
alerts. The commitment needs a device-signed leaf format (the existing `DeviceReading`), a
gateway-signed root transaction, and a proof-serving API. A is defensible only for small fleets
or low rates.

**When a blockchain is warranted at all:**
- A single organisation that trusts its own database gets the same integrity from a signed append-only log or a transparency log (Trillian or Certificate-Transparency style), at a fraction of the cost.
- The ledger earns its place only when several organisations that do not trust each other must agree on one record, and no single party may be able to rewrite it. That is model D, which is the least verified here.

## 1.5 Consensus assumptions (from `PBFTConsensus`, level 4 for the tested faults)

| Property | Value |
|---|---|
| Failure model | Byzantine, f = ⌊(n−1)/3⌋; partial synchrony (view-change timer with back-off) |
| Quorum | q = ⌈(n+f+1)/2⌉: n=4 → f=1, q=3; n=7 → f=2, q=5. Correct for n ≠ 3f+1 as well (HC-002) |
| Membership | **static**, from `VALIDATOR_PUBKEYS` at start-up; no reconfiguration protocol (C-14) |
| Leader | round-robin over the sorted, non-jailed validators (HC-082) |
| Conflicting votes | refused locally (HC-087); a signed double vote is on-chain evidence and leads to a jail (O-5, live-tested) |
| Votes across restarts | durable signing record, fsynced before signing (HC-095) |
| Partitions | catch-up by sync (HC-096/106); view catch-up from commit certificates (HC-105) |
| Finality | deterministic, by commit certificate (q COMMIT signatures, single view) |
| Determinism | WASM floating point banned; state root v2 canonical; AI outside the state transition |
| Not covered | proposer equivocation evidence (C-4), unjail, reconfiguration, a formal model of view change |

**Docker is not independence.** The live runs show the protocol tolerates crash, partition,
delay, loss, restart, double voting and clock skew between containers. They do not show
independent administration: every container ran from one key directory, one `NETWORK_CA_SEED` and
one host. A 4-container network controlled by one person is a fault-tolerance test, not a BFT
deployment.

## 1.6 Verdict

| Model | Verdict | Supporting evidence | Blocking issues | Experiment that settles it |
|---|---|---|---|---|
| A | **Unsuitable** | transaction size and crypto requirements | — | none needed |
| B | **Appropriate with changes** | end-to-end device signature validated by every node (level 2) | HC-107, 108, 109, 111, 112, 117; counter | lab test L-1…L-8 passing in Docker |
| C | **Appropriate with changes** | same | as B, plus HC-110 / batching | lab throughput test at 100 and 1,000 devices |
| D | **Not yet determined** | — | C-12, C-14, C-16 | two machines, separate key custody, separate CA material |
| E | **Appropriate in theory, not implemented** | capacity table above | no commitment transaction or proof API | design and test of the Merkle commitment |

The implementation does **not** today prove that HybridChain's IoT path works. It proves that the
validation rule for device-signed readings is correct in isolation (level 2), and that the
consensus layer survives the tested faults (level 4). Between those two lies an ingress path that
fails under production settings.
