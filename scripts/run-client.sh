#!/usr/bin/env bash
# Runs the failover client. Optional argument: connect string (default: conf/connect.txt)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONNECT="${1:-$(cat "$ROOT/conf/connect.txt")}"
cd "$ROOT/client"
mvn -q -B compile exec:java -Dexec.mainClass=hiast.zk.ZkFailoverClient \
    -Dexec.cleanupDaemonThreads=false -Dexec.args="$CONNECT"
