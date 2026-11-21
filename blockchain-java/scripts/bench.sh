#!/usr/bin/env bash
# Re-runnable node benchmark: crypto primitives + the single-node block pipeline.
#   scripts/bench.sh                 5 rounds, 100 senders x 10 transfers per block
#   ROUNDS=10 SENDERS=200 scripts/bench.sh
#   MVN_FLAGS=-o scripts/bench.sh   (offline, if the dependencies are already in ~/.m2)
# Writes docs/benchmarks/results/<UTC date>-<cpu tag>.md with the hardware, the commit and the
# results. Needs Java 17 and Maven; works on Linux, macOS and Git Bash on Windows.
# It measures ONE node in one JVM: no network, no gossip, no PBFT message rounds.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

ROUNDS="${ROUNDS:-5}"; SENDERS="${SENDERS:-100}"; TX_PER_SENDER="${TX_PER_SENDER:-10}"

cpu="unknown"; ram_gb="unknown"; os="$(uname -s) $(uname -r)"
case "$(uname -s)" in
  Linux)
    cpu="$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2- | sed 's/^ *//')"
    ram_gb="$(awk '/MemTotal/ {printf "%.1f", $2/1048576}' /proc/meminfo)" ;;
  Darwin)
    cpu="$(sysctl -n machdep.cpu.brand_string)"
    ram_gb="$(sysctl -n hw.memsize | awk '{printf "%.1f", $1/1073741824}')" ;;
  MINGW*|MSYS*|CYGWIN*)
    cpu="$(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_Processor | Select-Object -First 1).Name' | tr -d '\r')"
    ram_gb="$(powershell.exe -NoProfile -Command '[math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory/1GB,1)' | tr -d '\r')"
    os="$(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_OperatingSystem).Caption + " " + (Get-CimInstance Win32_OperatingSystem).Version' | tr -d '\r')" ;;
esac
cpu="$(echo "$cpu" | sed 's/  */ /g; s/^ //; s/ $//')"
tag="$(echo "$cpu" | tr -cs 'A-Za-z0-9' '-' | sed 's/^-//; s/-$//' | cut -c1-40)"
commit="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)$(git diff --quiet 2>/dev/null || echo '-dirty')"

mkdir -p docs/benchmarks/results
OUT="docs/benchmarks/results/$(date -u +%Y-%m-%d)-${tag:-unknown}.md"
{
  echo "# Node benchmark, $(date -u +%Y-%m-%dT%H:%MZ)"
  echo
  echo "- CPU: $cpu"
  echo "- RAM: $ram_gb GB"
  echo "- OS: $os"
  echo "- Commit: $commit"
  echo "- Command: \`ROUNDS=$ROUNDS SENDERS=$SENDERS TX_PER_SENDER=$TX_PER_SENDER scripts/bench.sh\`"
  echo
  echo '```'
} > "$OUT"

# -Djacoco.skip: no coverage agent in the measured JVM. The surefire argLine of pom.xml applies
# (-Xmx2g, DEBUG=true, REQUIRE_QUANTUM_SIG=false: transfers carry an ECDSA signature only).
mvn ${MVN_FLAGS:-} -q test -Dtest=NodeBenchmark -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false \
    -Dbench.rounds="$ROUNDS" -Dbench.senders="$SENDERS" -Dbench.txPerSender="$TX_PER_SENDER" \
    -Dbench.out="$PWD/$OUT"
echo '```' >> "$OUT"
echo "results: $OUT"
