# HybridChain IoT validation: stage 1 (audit only)

**Date:** 2026-10-25 · **Commit audited:** `05a4ecb` on `main` (clean tree, identical to `origin/main`)

This directory answers the "IoT validation, extreme testing and research-driven expansion"
programme. It does not modify or replace earlier reports (`../independent-2026-10-24/`, `../HYBRIDCHAIN_AUDIT.md`).

This stage covers the programme's Phase 0 (baseline) and Phase 1 (IoT theory).

- **Production source:** not modified. The new findings are recorded, not fixed.
- **Probe tests:** three temporary probes were run against the real code, then deleted. Their output is quoted where it is used.

| File | Content |
|---|---|
| [01_BASELINE.md](01_BASELINE.md) | Repository state, environment, build and test results, coverage, feature inventory, configuration defaults, re-verification of every earlier finding |
| [02_IOT_THEORY.md](02_IOT_THEORY.md) | Deployment models A–E, the telemetry data flow step by step, MQTT/CoAP audit, freshness, storage and capacity calculations, consensus assumptions, verdict per model |
| [03_FINDINGS.md](03_FINDINGS.md) | New findings HC-107 … HC-117, with evidence level and reproduction |
| [04_TEST_PLAN.md](04_TEST_PLAN.md) | Proposed plan for the Docker IoT laboratory, extreme testing and performance work, in reviewable stages |
| [05_STAGE2_PROGRESS.md](05_STAGE2_PROGRESS.md) | Stage 2 status: lab built, HC-107 … HC-114 and the new HC-118 fixed (level 2), lab run blocked by the host |

## Headline

The IoT path does not work end to end under the production configuration. Six independent
defects stand in the way:

| Finding | Defect |
|---|---|
| HC-107 | No device can be registered on a live network: no code path ever trusts a manufacturer. |
| HC-108 | Every MQTT/CoAP telemetry transaction is built with fee 0, which is rejected from block 1. |
| HC-109 | Every MQTT/CoAP telemetry transaction is ECDSA-only, which is rejected under the default `REQUIRE_QUANTUM_SIG=true`. |
| HC-110 | A gateway can get only one reading per block (60 s) included. |
| HC-111 | A default (PUF-enabled) device cannot use the relayed-reading format at all. |
| HC-112 | CoAP's `/telemetry` endpoint cannot accept a valid reading. |

The unit suite did not catch any of this, for three reasons:
- the tests run with `REQUIRE_QUANTUM_SIG=false`;
- the tests register devices by writing to state directly;
- the adapter tests assert only that nothing throws, or that a response code is not `5.01` (HC-113).

The validation rule for device-signed readings is sound and tested (evidence level 2). That rule
is the strongest part of the IoT design: the device signs end to end, and the gateway only relays.
The consensus layer has the strongest evidence in the project: level 4, from the live
fault-injection runs of 2026-10-24 at 4 and 7 validators.

## Evidence levels used

| Level | Meaning |
|---|---|
| 1 | Static inspection only. |
| 2 | Unit or property test, or a probe run against the real classes. |
| 3 | Integration test in a reproducible environment. |
| 4 | Adversarial or fault testing (live harness). |
| 5 | Independent or formal verification (scope stated). |
| 6 | Representative deployment (real hardware, real operators). |

Nothing in this project is at level 5 or 6.

## What this stage did not do

These parts of the programme are planned in [04_TEST_PLAN.md](04_TEST_PLAN.md), and need your go-ahead stage by stage:
- Phase 2: the Docker IoT laboratory;
- Phases 3–4: extreme, soak and performance testing;
- Phases 5–8: the cryptocurrency, AI, finance and competitor research dossiers;
- Phase 9: the roadmap.

The research dossiers are deliberately ordered after the IoT path works, because their
recommendations depend on what the tests show.
