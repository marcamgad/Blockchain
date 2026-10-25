# 03 — New findings (stage 1)

## How these were checked

- **Severity:** P0 critical correctness/security blocker · P1 required for a pilot · P2 valuable · P3 minor.
- **Status:** all findings below are *open*. Nothing has been fixed in this stage.

**Probes.** Three temporary JUnit probes ran against the production classes on 2026-10-25, offline
and with the normal surefire settings, then were deleted (not committed).
- `ProbeIoTIngressTest`: P1–P6.
- `ProbeBatchReplayTest`: B1–B3.
- `ProbeTxSizeTest`: S1–S4.

Exact probe output:

```
P4 provision without registered manufacturer => REJECTED Manufacturer not trusted: acme
P1a baseFee => 0
P1a reading #1 (baseFee as is) => ACCEPTED txid=503eab14…
P5 adapter tx fee => 0
P5 adapter tx has ML-DSA signature => false
P2 reading #2 same block window => ACCEPTED txid=da725a09…
P2 mempool size after 2 submissions => 2
P1b baseFee after first block (floor) => 1
P1b reading with baseFee=1 => REJECTED Exception: Fee 0 below baseFee 1
P6 PUF device, gateway-relayed DeviceReading => REJECTED Exception: TELEMETRY rejected: Unrecognized field "deviceId" (class …ZKProofSystem$OwnershipProof) …
P3 envelope parses => true
P3 envelope + value parses => false
B1 first inclusion => committed, height 3
B2 identical batch again => REJECTED Invalid nonce for hbf55f…: expected 2 got 1
B3 fee 0, stale nonce => REJECTED Fee 0 below baseFee 1
S1 DeviceReading envelope bytes => 396
S2 TELEMETRY tx ECDSA-only serialized bytes => 1092
S3 TELEMETRY tx hybrid ML-DSA-65 serialized bytes => 8132
S4 MAX_BLOCK_SIZE => 2097152 MAX_TRANSACTIONS_PER_BLOCK => 2000 TARGET_BLOCK_TIME_MS => 60000
```

---

## HC-107 · P0 for any IoT claim · No device can be registered on a live network

> **Status 2026-10-25: Fixed** (`7ab4fdd`): genesis trust list `TRUSTED_MANUFACTURERS`, part of the genesis state. Regression: `IoTIngressPathTest` (registration through real blocks). Evidence level 2.

**Confidence:** Confirmed. **Evidence level:** 2 (probe P4) and 1 (no caller).

**Evidence:**
- `DeviceLifecycleManager.provisionDevice` (`:310`) rejects an untrusted manufacturer.
- `registerManufacturer` (`:297`) has **no caller in `src/main`**, and no transaction type or REST endpoint adds one.
- On a live node `trustedManufacturers` is always empty, so every `IOT_MANAGEMENT PROVISION` fails. ACTIVATE requires PROVISIONING, so no device can ever become ACTIVE.
- Tests avoid this by calling `registerDevice(...)` (test-only, no attestation) or `registerManufacturer` directly.

**Impact:** no device-authenticated telemetry can exist on a real network. The lifecycle
features (suspend, revoke, firmware) are unreachable.

**Remediation:** a consensus-ordered way to manage the manufacturer trust list, recorded in state:
- genesis allocation in `VALIDATOR_PUBKEYS`-style configuration, or
- a governance-approved `IOT_MANAGEMENT REGISTER_MANUFACTURER` with q validator approvals.

**Regression test:** register a manufacturer through the chosen path in a live block, then run
PROVISION → ACTIVATE → TELEMETRY through blocks, never touching state directly.

## HC-108 · P1 · Gateway telemetry is built with fee 0 and rejected from block 1

> **Status 2026-10-25: Fixed** (`11202c8`, with HC-109): fee = max(1, base fee). Regression: `IoTIngressPathTest.gatewayReadingIsIncluded` (failed before with "Fee 0 below baseFee 1").

**Confidence:** Confirmed. **Evidence level:** 2 (P1a, P1b, P5).

**Evidence:**
- `AbstractIoTMessageAdapter.submitDeviceTx` (`:78`) never calls `.fee()`.
- `FeeMarket.calculateNextBaseFee` floors the base fee at 1 after the first block (`Math.max(1L, nextFee)`).

**Impact:** all MQTT and CoAP telemetry is rejected from height 1 on.

**Remediation:** use `max(1, currentBaseFee)` (or a configured tip), and check the gateway balance
before accepting the reading.

## HC-109 · P1 · Gateway telemetry is ECDSA-only, so production nodes reject it

> **Status 2026-10-25: Fixed** (`11202c8`): hybrid signature with the node ML-DSA key (`security/NodeQuantumKey`). The test asserts `verifyQuantumSignature()` because the suite itself runs with the flag off.

**Confidence:** Confirmed. **Evidence level:** 2 (P5: `verifyQuantumSignature() == false`) and 1.

**Evidence:**
- `Transaction.verify` (`:337`) requires the ML-DSA signature when `REQUIRE_QUANTUM_SIG` is set, which is the production default (`Config:42`).
- The adapter calls `.sign(privKey, pubKey)` (ECDSA only). It is the same defect HC-088 fixed for evidence transactions.
- The unit suite runs with `-DREQUIRE_QUANTUM_SIG=false` (`pom.xml:328`), so no test sees it.

**Remediation:**
- The gateway signs hybrid, as `EvidenceTransactions` does, with an ML-DSA key held by the gateway.
- Add a test profile, or a dedicated test class in a forked JVM, that runs the ingress path with `REQUIRE_QUANTUM_SIG=true`.

## HC-110 · P1 · One telemetry transaction per gateway per block; extra readings are silently lost

> **Status 2026-10-25: Fixed** (`b42668f`): one pending-aware admission rule for every type; the gateway allocates past its pending readings. Regression: `IoTIngressPathTest.severalPendingTransactionsPerSender`. Block validity unchanged.

**Confidence:** Confirmed. **Evidence level:** 2 (P2) and 1.

**Evidence:**
- The `TELEMETRY` validation branch requires `nonce == committed nonce + 1` (`Blockchain:657`) and ignores the mempool. The `ACCOUNT` branch (`:374`) counts pending transactions.
- The adapter uses `getNonce() + 1`. Two readings in one block window both get nonce *k* and both enter the mempool (P2: size 2).
- `createBlock` includes the first and skips the second (`:1336`). The skipped transaction stays in the mempool, now permanently invalid, until evicted at 1,000 entries.
- CoAP has already answered `2.01 CREATED` with its txid.

**Impact:**
- Ceiling: 1 reading per gateway per 60 s (1,440 per day).
- Silent data loss above that.
- Clients are told their reading was accepted.
- The mempool fills with dead transactions.

**Remediation:**
- Pending-aware nonces for TELEMETRY (as for ACCOUNT), plus a nonce allocator in the gateway.
- Better: batch device-signed readings into one transaction per block (see 02, §1.4).
- In both cases, remove or replace transactions the block builder finds permanently invalid.

## HC-111 · P1 · Default (PUF-enabled) devices cannot use gateway-relayed readings

> **Status 2026-10-25: Fixed** (`1ab5471`, behind `PUF_RELAY_ACTIVATION_HEIGHT = 0`): a `DeviceReading` envelope goes to the relay rule for PUF devices too; forged readings still refused (tested).

**Confidence:** Confirmed. **Evidence level:** 2 (P6).

**Evidence:** PROVISION defaults to `pufEnabled = true` (`Blockchain` `handleIoTAction`,
`PROVISION`). The authorization branch for PUF devices parses the transaction data as a
`ZKProofSystem.OwnershipProof` and rethrows on failure, so a `DeviceReading` envelope is rejected
before the relayed-reading check is reached.

**Remediation:**
- Try the `DeviceReading` path for every device.
- Treat the PUF proof as an alternative authenticator, not a gate.
- Decide whether PUF should default to on at all, given C-18 (unaudited proof).

## HC-112 · P2 · CoAP `/telemetry` cannot accept a valid reading

> **Status 2026-10-25: Fixed** (`bad53f6`): `/telemetry` requires only `deviceId`. Regression against a live CoAP server in `IoTIngressPathTest`.

**Confidence:** Confirmed. **Evidence level:** 2 (P3) and 1.

**Evidence:** `CoAPAdapter.TelemetryResource` returns 4.00 unless the body has both `deviceId` and
`value`. It then passes the same body to `DeviceReading.parse`. That parser's default
`ObjectMapper` fails on the unknown `value` field, so verification fails.

**Remediation:** accept the `DeviceReading` envelope as the body, and drop the `value`
requirement. Optionally accept a CBOR envelope for constrained devices.

## HC-113 · P2 · Adapter tests assert nothing about success

> **Status 2026-10-25: Fixed** (`b10bd58`): `handleMessage` returns an outcome the tests assert; C1.6 asserts refusal of unsigned readings. Also found: the weekly-only audit PoC suite had been 29/30 since HC-104; fixed, and CI now runs it on every push (`504d95d`).

**Confidence:** Confirmed. **Evidence level:** 1 (test source).

**Evidence:**
- `CoAPMQTTIntegrationTest` C1.6 is titled "returns 2.01 CREATED" but asserts only `!= NOT_IMPLEMENTED`, and its comment allows 5.00.
- M1.1–M1.3 assert only that `handleMessage` does not throw, and `handleMessage` catches every exception.
- No test asserts that a reading sent through any adapter is ever included in a block.

**Impact:** about 70–88 % line coverage of the adapters, while none of HC-108 … HC-112 was caught.

**Remediation:** replace these tests with assertions on included transactions and stored readings,
using the production signature setting.

## HC-114 · P2 · MQTT ingress: no broker auth/TLS, lost messages, every node subscribes

> **Status 2026-10-25: Fixed** (`b10bd58`): GATEWAY only, persistent session (file persistence, QoS 1, stable client id), retained and redelivered messages dropped, optional credentials, TLS via `ssl://`. Not yet exercised against a live broker (lab run pending).

**Confidence:** Confirmed by code inspection. **Evidence level:** 1.

**Evidence (`MQTTAdapter`, `IoTRestAPI:89`):**
- no username/password or TLS options;
- `cleanSession(true)` with `MemoryPersistence`, so messages published during a disconnect are lost;
- retained messages are re-processed on reconnect;
- redelivered duplicates are not suppressed;
- the adapter starts on every node role, validators included;
- `synchronized` submission runs on the Paho callback thread.

**Remediation:**
- run MQTT only on `GATEWAY`;
- broker credentials and TLS (or mTLS);
- persistent session with file persistence and QoS 1;
- drop retained messages;
- deduplicate by the hash of the device signature;
- a bounded work queue between the callback and submission.

## HC-115 · P3 · Manufacturer attestation message is ambiguous

> **Status 2026-10-25: Open** (P3).

**Confidence:** Confirmed. **Evidence level:** 1.

`verifyManufacturerAttestation` (`DeviceLifecycleManager:608`) signs
`hash(deviceId ‖ manufacturer ‖ model ‖ devicePublicKey)` as raw concatenation, with no lengths
and no domain tag. For example, `("ab","c")` and `("a","bc")` produce the same bytes. A
manufacturer's signature for one (id, model) split can be reused for another.

**Remediation:** `hashWithDomain("HC-DEVICE-ATTEST-v1", deviceId, manufacturer, model, key)`
behind an activation height.

## HC-116 · P3 · `TELEMETRY_BATCH` carries unauthenticated readings

> **Status 2026-10-25: Open** (P3); to be redefined by the stage-2c commitment design.

**Confidence:** Confirmed. **Evidence level:** 2 (B1–B3).

The batch has no device signatures, and its readings are only logged, not used in state. The
`TELEMETRY_BATCH` validation branch has no nonce or base-fee check of its own. **Replay was tested
and is not possible:** the block-level nonce check (`Blockchain:924`) rejected the identical batch
in the next block (B2), and the fee floor rejected fee 0 (B3).

**Remediation:** either remove the type, or redefine it as the Merkle commitment of device-signed
readings (02, §1.4).

## HC-117 · P2 · No tenant isolation: every device's telemetry is public

> **Status 2026-10-25: Open, by decision.** Authenticating only the telemetry endpoint would be cosmetic: every reading is also in every block, and blocks are public by design. Real confidentiality needs raw readings off-chain with commitments on-chain (stage 2c).

**Confidence:** Confirmed by code inspection. **Evidence level:** 1.

`SecurityConfig:67` permits every `GET /api/**` without authentication, including
`/devices/{id}/telemetry`, `/blocks/**` and `/transactions/{id}`. Telemetry is stored encrypted
at rest (`Storage.saveTelemetry`), but every block carries the plaintext envelope, and the API
serves both decrypted. One operator's, or one tenant's, readings are visible to anyone who can
reach any node.

**Remediation:**
- authenticate reads;
- scope device data to the owner and authorized parties;
- for multi-tenant deployments, keep raw readings off-chain (02, §1.4, B) and put only commitments on-chain.

## HC-118 · P0 (liveness) · A transaction that fails in execution stopped block production

> **Status 2026-10-25: Fixed** (`35a6bb1`). Regression: `FailedCandidateTest`. Found in stage 2b,
> while writing the end-to-end tests.

**Confidence:** Confirmed. **Evidence level:** 2. Reproduced on commit `e1d8119` through the
production proposer path: both cases failed with "Invalid state root".

**Evidence:**
- `createBlock` dropped a candidate whose execution threw *after* it had changed the simulation, but kept those changes. Two examples:
  - IOT_MANAGEMENT debits the fee and nonce, then the action throws;
  - a contract call charges its fee, then runs out of gas (`ChargedFailureException`).
- The block committed to a state root no validator could reproduce.
- The transaction stayed in the mempool, so every following leader built the same invalid block.

**Impact:**
- One failing PROVISION stopped the chain. Before HC-107, that was every PROVISION.
- One out-of-gas contract call did the same.
- Any funded account could trigger it.
- The live harness never sent such a transaction, so it never showed up there. The planned lab would have.

**Fix:**
- A charged failure is included with a FAILED receipt, as `applyBlockInternal` executes it.
- Any other execution failure rebuilds the simulation from the included transactions, and removes the transaction from the proposer's mempool.
- Validation failures, such as a future nonce, stay pending.
- The block validity rule is unchanged.

## HC-119 · P3 · A non-validator node runs the view-change timer and broadcasts VIEW_CHANGE

> **Status 2026-10-25: Open.** Found by the IoT lab run (gateway `hc-gw`).

**Confidence:** Confirmed (live logs). **Evidence level:** 4.

The gateway (`NODE_ROLE=GATEWAY`, not in `VALIDATOR_PUBKEYS`) triggers view changes on its own timer
and broadcasts signed VIEW_CHANGE messages. Every validator rejects them, with the misleading error
"Invalid VIEW_CHANGE signature from hb68b701…"; the real reason is that the sender is not a
validator.

**Impact:** log noise, plus a little wasted verification work per message. No safety impact,
because validators refuse non-validator votes.

**Remediation:**
- consensus timers run only on validators;
- non-validator votes are refused with an explicit reason, before signature verification.

## HC-120 · P1 · MQTT and CoAP of one gateway raced for the same nonce

> **Status 2026-10-25: Fixed** (`9077f1c`). Found by the first lab run on `main` (`20261025T111327Z-N4-D10`, L-1 8/10).

**Confidence:** Confirmed (live, then reproduced 3/3 in `IoTIngressPathTest.concurrentAdaptersShareOneNonceSequence`). **Evidence level:** 4.

**Cause:** each ingress adapter serialized only its own submissions. A CoAP request and an MQTT
message arriving at the same moment took the same nonce.

**Impact:**
- The CoAP device got "4.00 Invalid nonce: expected 4 got 3".
- The MQTT reading was lost silently, after the broker had already been acknowledged.

**Fix:** `Blockchain.submitOwnTransaction` allocates the nonce, builds and submits under one
node-level lock. The adapters and the evidence listener use it.

## HC-121 · P2 · Out-of-order gossip of one sender's transactions is dropped

> **Status 2026-10-25: Fixed** (`caffa1f`): in-gap nonces wait in the mempool; a used nonce, a taken nonce or one beyond `MAX_NONCE_GAP` is refused. Regression: `OutOfOrderAdmissionTest`; three older tests now assert both limits of the rule. Not yet re-checked live.

**Confidence:** Confirmed (live logs). **Evidence level:** 4.

**What happens:** mempool admission requires `nonce == next`. The owner's PROVISION transactions,
submitted in order to v1, reached the gateway in a different order. The gateway refused them with
"Invalid nonce: expected 1 got 3 … 10" and never relayed them.

**Impact:**
- A sender's chain of transactions is complete only on the node it was submitted to.
- If another validator leads, those transactions wait until that node leads; they are not lost.
- HC-104's propagation is therefore incomplete for chained transactions.

**Remediation:** admit future nonces up to `MAX_NONCE_GAP`. The mempool already bounds that gap
(`Mempool:311`). Then let block building take only the ready prefix.

## HC-122 · P2 · A gateway that lags behind refuses readings of just-activated devices

> **Status 2026-10-25: Fixed** (`194e4f2`): readings of devices unknown to the gateway are held (at most 1000, for two block times) and relayed once the device is known. Regression: `IoTIngressPathTest.readingOfNotYetActiveDeviceIsHeld`. Live check: `LAB_SEND_EARLY=1 lab.sh 4 10`, **not yet run** (Docker Hub timeouts on the host). Found by the third lab run on `main` (`20261025T115154Z-N4-D10`, L-1 0/10).

**Confidence:** Confirmed (live). **Evidence level:** 4.

**What happens:** the gateway checks every reading against its own state before relaying it. That
state is often a block behind the validators.
- In the run, the readings were sent one second after the validators reported all devices ACTIVE.
- The gateway (height 9 against 10) had not applied the ACTIVATE block yet, so it refused all ten: "not a valid device-signed reading".

**Impact:**
- Readings of a device activated in the last block are refused.
- On MQTT they are lost after the broker was acknowledged: the device has no reason to resend.
- In production this window is about one block (60 s) after each activation, or longer while the gateway is behind.

**Remediation:** when the device is unknown or not yet active in the gateway's state, keep the
reading for a bounded window and retry. Example bounds: 2 blocks, at most N readings. Refuse only
readings that are invalid regardless of state (signature, freshness). The lab now waits for the
gateway before devices send (`610419c`), which is the realistic order but does not remove the window.

---

## Refuted in this stage

| Suspicion | Result |
|---|---|
| One signed `TELEMETRY_BATCH` can be committed twice | **Not reproducible** (B2): the block-level nonce check covers all types |
| A revoked DID can still authenticate readings | **No.** `SSIManager.resolveDID` throws for revoked DIDs, so `DeviceReading.registeredKey` returns null (static, level 1; a lab test will confirm) |
