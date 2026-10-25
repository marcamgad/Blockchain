# 05 — Stage 2 progress (2026-10-25)

## Done

| Commit | What | Evidence |
|---|---|---|
| `4d79d34`, `e1d8119` | Stage 2a lab: `harness/iot-lab/` (gateway node, `eclipse-mosquitto:2`, device fleet `IoTLabTool`, independent `LabVerifier`) | `LabVerifierTest`: the spec-written verifier agrees with production on valid and invalid readings. The lab itself is **not run yet** (see the blocker below) |
| `35a6bb1` | **HC-118 (new, P0 liveness)**: a failing transaction can no longer stop block production | `FailedCandidateTest`, reproduced on the previous commit |
| `7ab4fdd` | HC-107: genesis manufacturer trust list | `IoTIngressPathTest` |
| `11202c8` | HC-108, HC-109: gateway fee and hybrid signature | `IoTIngressPathTest` |
| `1ab5471` | HC-111: PUF devices can relay (activation constant) | `IoTIngressPathTest` |
| `bad53f6` | HC-112: CoAP accepts signed readings | `IoTIngressPathTest`, against a live CoAP server |
| `b42668f` | HC-110: pending-aware nonces for every type | `IoTIngressPathTest` |
| `b10bd58` | HC-113, HC-114: MQTT hardening and asserting tests; audit PoC suite back to 30/30 | `IoTIngressPathTest`, `CoAPMQTTIntegrationTest`, `HybridChainAuditPoCTest` |
| `504d95d` | CI runs the audit PoC suite on every push | — |

The full suite passes, 757/757 (it was 746 at the stage 1 baseline). The audit PoC suite passes 30/30.

**What `IoTIngressPathTest` proves at level 2.** On one node, through the mempool and the
production block builder, with no state written by hand:

> genesis-trusted manufacturer → PROVISION → ACTIVATE → reading signed by the device → gateway
> (MQTT handler, or a real CoAP server) → admitted, hybrid-signed, base fee paid → included →
> contract-visible value in milli-units

It also proves that:
- forged readings are refused at the gateway and by validators;
- two readings, or two management actions, of one sender fit in one block;
- redelivered and retained MQTT messages are not relayed twice.

## Not done, and why

| Item | Status |
|---|---|
| Lab run (level 3: L-0 … L-15 across 4 validators, gateway, broker) | **Blocked by the host.** See below. The lab commit predates every fix, so running `4d79d34` records the "before" and running HEAD records the "after" |
| HC-117 tenant isolation | Open by decision. Needs off-chain raw data (stage 2c) |
| Device sequence counter (`HC-IOT-READING-v2`) | Deferred to the stage 2c design: the counter and the batch commitment share the leaf format |
| HC-115, HC-116 | Open, P3 |
| Stage 3–4 tooling (jqwik, Jazzer, PIT, OSV) | Approved; downloaded when those stages start |

## Host blocker (Docker Desktop, 2026-10-25)

The Windows build changed overnight (26200 → 26300). Since then, two separate problems stop the lab.

**1. Docker Desktop's backend crashes at start.** The crash message is "initializing Secrets
Engine: … `%LOCALAPPDATA%\docker-secrets-engine\engine.sock`: The file cannot be accessed by the
system".
- The leftover Unix-socket file from the previous session cannot be deleted or renamed by user-level tools (error 1920).
- The stale `%LOCALAPPDATA%\Docker\run` sockets were moved aside as `run.stale-*`, which got past the first crash.

**2. WSL itself is broken.** `wsl -d Ubuntu` fails: "Failed to attach disk
`D:\WSL\Ubuntu\ext4.vhdx` … Access is denied". The Ubuntu disk has no entry for the virtual-machine
group. The Docker disks on D: do have one, so this is a separate problem.

**What to try, in order:**
1. Reboot Windows. This releases the socket file's handle.
2. Before starting Docker Desktop, delete `%LOCALAPPDATA%\docker-secrets-engine\engine.sock`. Use an administrator PowerShell if needed:
   `Remove-Item "$env:LOCALAPPDATA\docker-secrets-engine\engine.sock" -Force`
3. Start Docker Desktop. If it still crashes, update Docker Desktop from 4.67 (Settings → Software updates).
4. Ubuntu is not needed for Docker. If you want it back, grant the virtual-machine group access to `D:\WSL\Ubuntu` (administrator), or move the distribution back to C:.

**Then run the lab** (Git Bash, from `blockchain-java/`):

```bash
git checkout 4d79d34 && harness/iot-lab/lab.sh 4 10     # before: L-0 / L-1 expected FAIL
git checkout main    && harness/iot-lab/lab.sh 4 10     # after
```

## Lab results (2026-10-25, level 3–4)

All runs used the same setup:
- one laptop running Docker;
- 4 validators, 1 gateway (`NODE_ROLE=GATEWAY`), an `eclipse-mosquitto:2` broker;
- 10 synthetic devices: 5 send over MQTT, 5 over CoAP;
- every reading re-verified on every validator by the spec-written `LabVerifier`, against the device keys the lab generated.

The raw results are in `harness/iot-lab/results/` (not tracked).

| Check | Before: node `4d79d34` (`20261025T105639Z`) | After: `main` (`20261025T120444Z`) |
|---|---|---|
| L-fund (gateway and owner funded) | PASS | PASS |
| L-0 registration (PROVISION + ACTIVATE through blocks) | **FAIL: 0/10.** 9 of 10 PROVISIONs refused "Invalid nonce: expected 1 got 2" (HC-110); the one admitted failed (HC-107) | PASS: 10/10 ACTIVE on every validator, in 2 blocks |
| Chain liveness after registration | **Halted at height 12.** Block 13 "Invalid state root", then only view changes (HC-118) | blocks every 60 s |
| L-0 gateway sees the registration | — | PASS (waited 30 s: HC-122 window) |
| L-1 valid readings, MQTT / CoAP | not reached | PASS 5/5 / 5/5, verified on all 4 validators |
| L-2 forged signature, L-3 modified payload, L-12 impersonation | not reached | PASS (not included) |
| L-5 an older reading does not overwrite the newer one | not reached | PASS: every validator reports the first reading (`/devices/{id}/reading`) |
| L-15 convergence (validators + gateway) | PASS (blocks 0–3) | PASS (blocks 0–10) |

**Defects found in between (all recorded in 03_FINDINGS):**

| Run on `main` | Result | Cause |
|---|---|---|
| `111327Z` | L-1 8/10 | HC-120 nonce race between MQTT and CoAP. Fixed `9077f1c` |
| `113323Z` | L-5 failed | The check tested inclusion instead of the value. Fixed in the lab (`34f54bc`) after adding `GET /devices/{id}/reading` (`de188ec`) |
| `115154Z` | L-1 0/10 | HC-122: a lagging gateway refuses readings of just-activated devices. Open; the lab now waits for the gateway (`610419c`) |

The logs also showed HC-119 (the gateway runs the view-change timer) and HC-121 (out-of-order
gossip dropped). Both are open.

**Lab-tool defects (not node behaviour), fixed along the way:**
- the tool JVM's AF_UNIX selector on this Windows build (`be87a04`);
- funding amounts larger than v1's balance (`be87a04`);
- Californium's configuration not registered (`d17b66f`).

**Not yet covered by the lab:**
- L-4 exact duplicate (covered at level 2 by the MQTT dedup test);
- L-6 out-of-order policy (needs the sequence-counter design);
- L-7 revocation, L-8 re-provisioning;
- L-9 / L-10 / L-11 restarts of the gateway, broker and validator;
- L-13 tenants (HC-117);
- L-14 contract action.

These are next.

## Later on 2026-10-25

**Confirmations and fixes:**
- **Second independent all-green run** on `main` (`20261025T130102Z-N4-D10`, run by hand). The gateway needed 25 s to see the activations. The late reading was stored as history and did not become the value.
- **HC-122 fixed** (`194e4f2`): the gateway holds readings of devices it does not know yet.
- **HC-121 fixed** (`caffa1f`): out-of-order admission within `MAX_NONCE_GAP`.
- The full suite passes 762/762; the audit PoC suite passes 30/30.

**Build speed:**
- `.dockerignore` (`ed3d706`): the build context is the node jar only (about 50 MB), not the whole 244 MB directory.
- A Dockerfile reorder, so a new jar reuses the cached apt layer, is written but **not committed**: no build has completed with it yet.

**Not run:**
- The live HC-122 check, `LAB_SEND_EARLY=1 harness/iot-lab/lab.sh 4 10`.
- The Dockerfile verification.

The host currently gets TLS handshake timeouts from Docker Hub, so builds hang while resolving the base image `eclipse-temurin:17-jre-jammy`.
