# Node benchmark, 2026-11-20T21:16Z

- CPU: Intel(R) Core(TM) i7-8565U CPU @ 1.80GHz
- RAM: 15.9 GB
- OS: Microsoft Windows 11 Home 10.0.26300
- Commit: c3c3ea0-dirty
- Command: `ROUNDS=5 SENDERS=100 TX_PER_SENDER=10 scripts/bench.sh`

```
HybridChain node benchmark
java=Eclipse Adoptium 17.0.18, os=Windows 11 amd64, cores=8, maxHeapMB=2048
config: DEBUG=true REQUIRE_QUANTUM_SIG=false rounds=5 senders=100 txPerSender=10

## Primitives (one thread)
| operation                              |  us/op med |      ops/s |       us/op min-max |
|----------------------------------------|------------|------------|---------------------|
| SHA-256, 1 KiB                         |        4.3 |     234043 |       4.0-4.6       |
| ECDSA secp256k1 sign                   |      224.0 |       4463 |     178.2-330.6     |
| ECDSA secp256k1 verify                 |      351.0 |       2849 |     265.9-432.5     |
| ML-DSA (Dilithium2) sign               |     1199.7 |        834 |    1017.1-1357.3    |
| ML-DSA (Dilithium2) verify             |      226.9 |       4407 |     225.6-311.8     |
| signed transfer: Transaction.verify    |      233.3 |       4287 |     226.2-436.9     |
| signed transfer: canonical encode      |        1.2 |     853373 |       1.1-1.3       |
| ZK ownership proof verify (Schnorr)    |    32030.6 |         31 |   26115.6-34256.7   |

## Single-node block pipeline (1000 signed transfers per block, 100 senders)
Stages are timed separately; 'end to end' = admission + createBlock + validateBlock + apply.
| stage                                  |  tx/s median |          tx/s min-max |
|----------------------------------------|--------------|-----------------------|
| admission (addTransaction)             |         2134 |       1463-2477       |
| createBlock (select + simulate)        |         2374 |       1792-3082       |
| validateBlock (pre-vote check)         |        88332 |      77815-141173     |
| applyBlock (execute + commit)          |         1659 |       1447-2308       |
| end to end, one node                   |          628 |        569-856        |
final height 653
```
