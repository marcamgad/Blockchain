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
