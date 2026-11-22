#!/usr/bin/env bash
# One command to build, start, test, and report.

set -euo pipefail

# [HC-186] Legacy root tooling: it targets the old 20-node layout (API port 8000, healthchecks that
# no longer exist) and endpoints that were removed or now need a signature (/account/create,
# unsigned /transactions/submit, address-only /auth/token). It cannot pass against current code.
# Use the maintained Docker harness instead: blockchain-java/harness/fault-injection/run.sh 4
if [ "${LEGACY_TOOLING:-0}" != "1" ]; then
    echo "This legacy script no longer works against the current node (audit HC-186)." >&2
    echo "Use: blockchain-java/harness/fault-injection/run.sh 4   (or set LEGACY_TOOLING=1 to run it anyway)" >&2
    exit 2
fi

echo "Step 1/5 — Building JAR..."
cd blockchain-java && mvn package -DskipTests -q && cd ..

echo "Step 2/5 — Generating cryptographic keys..."
bash scripts/generate-keys.sh

echo "Step 3/5 — Generating per-node env files..."
bash scripts/generate-env-files.sh

echo "Step 4/5 — Building Docker image..."
docker build -t hybridchain:latest blockchain-java/

echo "Step 5/5 — Starting cluster and running tests..."
bash scripts/start-cluster.sh
bash scripts/run-tests.sh
TEST_EXIT=$?

if [ "$TEST_EXIT" -ne 0 ]; then
  echo ""
  echo "Tests failed. Collecting logs from all nodes..."
  mkdir -p test-logs
  for i in $(seq 1 20); do
    docker logs hybridchain-node${i} > "test-logs/node${i}.log" 2>&1 || true
  done
  echo "Logs saved to test-logs/"
fi

exit $TEST_EXIT
