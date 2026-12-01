#!/usr/bin/env bash
# Installs JDK/Maven, downloads Apache ZooKeeper, and generates an N-node ensemble
# (N odd, >= 3) on this machine. Usage: ./setup/install.sh [N]   (default N=3)
set -euo pipefail

N="${1:-3}"
ZK_VERSION="${ZK_VERSION:-3.9.3}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

if (( N < 3 || N % 2 == 0 )); then
  echo "ERROR: N must be an odd number >= 3 (got $N)"; exit 1
fi

echo "[1/5] Installing JDK 17, Maven, curl (needs sudo)..."
sudo apt-get update -y
sudo apt-get install -y openjdk-17-jdk-headless maven curl tar

echo "[2/5] Downloading Apache ZooKeeper ${ZK_VERSION}..."
TARBALL="apache-zookeeper-${ZK_VERSION}-bin.tar.gz"
URL="https://archive.apache.org/dist/zookeeper/zookeeper-${ZK_VERSION}/${TARBALL}"
if [ ! -x "$ROOT/zookeeper/bin/zkServer.sh" ]; then
  curl -fSL -o "/tmp/${TARBALL}" "$URL"
  if (cd /tmp && curl -fsSL -O "${URL}.sha512" && sha512sum -c "${TARBALL}.sha512"); then
    echo "Checksum OK"
  else
    echo "WARNING: checksum verification failed or could not be performed."
    echo "         Verify /tmp/${TARBALL} manually before continuing."
  fi
  tar -xzf "/tmp/${TARBALL}" -C "$ROOT"
  rm -rf "$ROOT/zookeeper"
  mv "$ROOT/apache-zookeeper-${ZK_VERSION}-bin" "$ROOT/zookeeper"
else
  echo "zookeeper/ already present, skipping download"
fi

echo "[3/5] Generating configuration for ${N} nodes..."
rm -rf "$ROOT/conf" "$ROOT/data" "$ROOT/logs"
mkdir -p "$ROOT/conf" "$ROOT/data" "$ROOT/logs"
CONNECT=""
for i in $(seq 1 "$N"); do
  CONF="$ROOT/conf/node$i"; DATA="$ROOT/data/node$i"
  mkdir -p "$CONF" "$DATA" "$ROOT/logs/node$i"
  echo "$i" > "$DATA/myid"
  {
    echo "tickTime=2000"
    echo "initLimit=10"
    echo "syncLimit=5"
    echo "dataDir=$DATA"
    echo "clientPort=$((2180 + i))"
    echo "admin.enableServer=false"
    echo "4lw.commands.whitelist=srvr,stat,ruok,mntr,conf"
    for j in $(seq 1 "$N"); do
      echo "server.$j=localhost:$((2887 + j)):$((3887 + j))"
    done
  } > "$CONF/zoo.cfg"
  cp "$ROOT/zookeeper/conf/logback.xml" "$CONF/logback.xml"
  CONNECT="${CONNECT}${CONNECT:+,}localhost:$((2180 + i))"
done
echo "$N" > "$ROOT/conf/nodes.count"
echo "$CONNECT" > "$ROOT/conf/connect.txt"

echo "[4/5] Pre-downloading client dependencies with Maven..."
(cd "$ROOT/client" && mvn -q -B compile)

echo "[5/5] Done."
echo "Nodes: $N | client ports: $CONNECT"
java -version 2>&1 | head -1
