#!/usr/bin/env bash
# Manage the local ZooKeeper ensemble (without systemd).
# Usage: ./scripts/cluster.sh start-all | stop-all | status | leader
#        ./scripts/cluster.sh start <i> | stop <i> | crash <i>
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ZKS="$ROOT/zookeeper/bin/zkServer.sh"
N="$(cat "$ROOT/conf/nodes.count" 2>/dev/null || true)"
[ -x "$ZKS" ] && [ -n "$N" ] || { echo "Run ./setup/install.sh first"; exit 1; }

zk() {  # zk <node> <zkServer.sh command>
  ZOOCFGDIR="$ROOT/conf/node$1" ZOO_LOG_DIR="$ROOT/logs/node$1" JVMFLAGS="-Xmx256m" "$ZKS" "$2"
}
mode_of() {
  zk "$1" status 2>&1 | grep -E "Mode:|Error contacting" | head -1
}
status_all() {
  for i in $(seq 1 "$N"); do
    out="$(mode_of "$i")"
    case "$out" in
      *Mode:*) echo "node$i (port $((2180 + i))): ${out#*Mode: }";;
      *)       echo "node$i (port $((2180 + i))): DOWN";;
    esac
  done
}

case "${1:-}" in
  start-all) for i in $(seq 1 "$N"); do zk "$i" start; done
             echo "Waiting for quorum..."; sleep 8; status_all;;
  stop-all)  for i in $(seq 1 "$N"); do zk "$i" stop; done;;
  status)    status_all;;
  leader)    for i in $(seq 1 "$N"); do
               case "$(mode_of "$i")" in *leader*) echo "Leader = node$i (port $((2180 + i)))";; esac
             done;;
  start)     zk "${2:?node number}" start;;
  stop)      zk "${2:?node number}" stop;;
  crash)     PIDF="$ROOT/data/node${2:?node number}/zookeeper_server.pid"
             [ -f "$PIDF" ] && kill -9 "$(cat "$PIDF")" && echo "node$2 killed (kill -9)" \
               || echo "node$2 pid file not found (is it running?)";;
  *)         sed -n '2,5p' "$0"; exit 1;;
esac
