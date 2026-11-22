# Security policy

HybridChain is a single-developer research prototype. Do not run it where a security failure
could cost money or safety; see the Status section of the [README](README.md).

## Supported versions

There are no releases. Security fixes go to the `main` branch only (the project version is
`1.0-SNAPSHOT`). Consensus-rule fixes usually take effect from genesis, so a network running an
older commit must restart from fresh storage to pick them up.

## Reporting a vulnerability

Please report privately, not in a public issue:

1. Open the repository on GitHub, go to **Security → Report a vulnerability**, and describe the
   problem (GitHub private vulnerability reporting).
2. Include the commit you tested, the steps or a proof-of-concept test, and what an attacker gains.

The maintainer aims to acknowledge a report within 7 days and to agree on a disclosure date with
you before any public write-up. Fixed findings are recorded in [`blockchain-java/docs/audit/`](blockchain-java/docs/audit/)
with a regression test, and credited if you wish.

## Scope

In scope: the Java node (`blockchain-java/`), its consensus, ledger, VM, P2P and REST code, the
Docker images and the scripts that generate keys. Out of scope: the root-level Node.js prototype
(`*.js`, kept for history and not maintained).
