#!/usr/bin/env bash
# Registers every node as a systemd service: zookeeper@1, zookeeper@2, ...
# Requires systemd enabled in WSL (see README, step 1.2).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
N="$(cat "$ROOT/conf/nodes.count")"
if [ "$(ps -p 1 -o comm= | tr -d ' ')" != "systemd" ]; then
  echo "systemd is not PID 1. Enable it in /etc/wsl.conf then run 'wsl --shutdown' from Windows."; exit 1
fi
USER_NAME="$(id -un)"

sudo tee /etc/systemd/system/zookeeper@.service >/dev/null <<UNIT
[Unit]
Description=Apache ZooKeeper node %i
After=network.target

[Service]
Type=simple
User=${USER_NAME}
Environment=ZOOCFGDIR=${ROOT}/conf/node%i
Environment=ZOO_LOG_DIR=${ROOT}/logs/node%i
Environment=JVMFLAGS=-Xmx256m
ExecStart=${ROOT}/zookeeper/bin/zkServer.sh start-foreground
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
UNIT

sudo systemctl daemon-reload
for i in $(seq 1 "$N"); do sudo systemctl enable --now "zookeeper@$i"; done
sleep 8
for i in $(seq 1 "$N"); do systemctl is-active "zookeeper@$i" | sed "s/^/zookeeper@$i: /"; done
