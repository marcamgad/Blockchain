# IoT laboratory (stage 2a)

```bash
harness/iot-lab/lab.sh 4 10        # 4 validators, 10 synthetic devices
```

## What runs

| Component | Detail |
|---|---|
| Validators | the fault-injection network from `../fault-injection/gen.sh` (4 or 7), unchanged except `ALLOW_OBSERVER_PEERS=true` (so a gateway may join) and `TRUSTED_MANUFACTURERS` (the genesis manufacturer trust list) |
| Gateway | `hc-gw`: a node with `NODE_ROLE=GATEWAY` (CoAP and MQTT ingress), not a validator. REST on `localhost:18090`, CoAP on `localhost:15690/udp` |
| Broker | `hc-mqtt`: `eclipse-mosquitto:2`, anonymous, on the lab network only (`localhost:18830`). Broker authentication is finding HC-114, not a lab default |
| Device fleet | `IoTLabTool` (test classes, run from a snapshot in `.labcp/`): one owner organisation; N devices with their own keys derived from a lab seed. Readings go half over MQTT, half over CoAP, plus adversarial readings |
| Verifier | `LabVerifier`: re-verifies every reading found in blocks against the device keys the lab generated. It is written from the wire spec and uses none of the production crypto classes |

## Results

Results go to `results/<UTC>-N<n>-D<devices>.jsonl`, one line per check, plus the last log lines
of the gateway and of v1. Each line has `check`, `verdict` (`PASS`, `FAIL`, `BLOCKED` or
`INFO`), `expected`, `actual` and `detail`.
- The first line records the commit, including `-dirty` for an uncommitted tree.
- Negative checks are `BLOCKED` while the positive control (L-1) fails. They are never reported as passing on a path that accepts nothing.

## Limits

- Single host, simulated network.
- Synthetic telemetry (`"synthetic":true` in every payload).
- The virtual devices share one MQTT connection and one CoAP client. They exercise the protocol path, not one network stack per device.

## Stop

`lab.sh` prints the `docker compose ... down -v` command at the end.
