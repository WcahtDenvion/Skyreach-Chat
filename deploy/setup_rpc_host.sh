#!/usr/bin/env bash
# Skyreach Chat services on an RPC server (moved off the validators N5/N6/N7, owner 2026-12-02).
#
# Usage (as ubuntu, sudo -n available):  setup_host.sh <self_ip> <peer_ip> "<gateway ports>" <stats 0|1>
#   RPC1: setup_host.sh 139.99.144.207 51.89.43.171 "9201 9202" 1
#   RPC2: setup_host.sh 51.89.43.171 139.99.144.207 "9201" 0
#
# Expects, staged by the caller: ~/skyreach/bin/{wcaht-seal-gateway,wcaht-seal-batcher,wcaht-seal-relay,
# wcaht-seal-directory,wcaht-seal-stats} and ~/skyreach/batcher.env.new (copied from N6, mode 600,
# holds the batcher seed: never printed here).
#
# Everything runs in skyreach.slice, capped (memory 3 GB, 2 of 8 cores, low CPU/IO weight, nice 10)
# so chat traffic can never starve the WCAHT RPC node or the website on the same machine.
# Starts nothing that was not asked for; prints SETUP_OK at the end.
set -euo pipefail

SELF=${1:?self ip}; PEER=${2:?peer ip}; GW_PORTS=${3:?gateway ports}; STATS=${4:?stats 0|1}
RPC1=139.99.144.207
RPC2=51.89.43.171
VALIDATORS=http://51.79.176.134:8901,http://139.99.150.23:8901,http://51.79.162.80:8901
R=/home/ubuntu/skyreach
U=/etc/systemd/system

for b in wcaht-seal-gateway wcaht-seal-batcher wcaht-seal-relay wcaht-seal-directory wcaht-seal-stats; do
  test -x "$R/bin/$b" || { echo "SETUP_STOP: missing $R/bin/$b"; exit 1; }
done
mkdir -p "$R/logs" "$R/data/relay" "$R/data/directory" "$R/data/batcher"
for p in $GW_PORTS; do mkdir -p "$R/data/gateway-$p"; done
chmod 700 "$R/data"

# --- batcher.env: the copied file, pointed at the validators and given a data dir ------------------
if [ -f "$R/batcher.env.new" ]; then
  grep -q '^WCAHT_BATCHER_SEED=[0-9a-fA-F]\{64\}$' "$R/batcher.env.new" || { echo "SETUP_STOP: batcher.env.new has no 32-byte seed"; exit 1; }
  sed -i -e '/^WCAHT_RPC=/d' -e '/^WCAHT_RPC_URLS=/d' -e '/^WCAHT_BATCHER_DATA=/d' -e '/^WCAHT_BATCH_INTERVAL_MS=/d' "$R/batcher.env.new"
  # 250 ms between batch flushes (was 1000): a quiet shard anchors a message ~0.4 s sooner on
  # average; under load a flush lasts until its anchor is final, so batches still fill up.
  printf 'WCAHT_RPC_URLS=%s\nWCAHT_BATCHER_DATA=%s/data/batcher\nWCAHT_BATCH_INTERVAL_MS=250\n' "$VALIDATORS" "$R" >> "$R/batcher.env.new"
  chmod 600 "$R/batcher.env.new"
  mv "$R/batcher.env.new" "$R/batcher.env"
fi
test -f "$R/batcher.env" && [ "$(stat -c %a "$R/batcher.env")" = 600 ] || { echo "SETUP_STOP: batcher.env missing or not 600"; exit 1; }

# --- gateway.env: strict chain gate, proofs from the batchers on both RPC servers ------------------
umask 077
cat > "$R/gateway.env" <<EOF
WCAHT_RPC_URLS=$VALIDATORS
WCAHT_ANCHOR_ADDRESS=Dtx4Ea5tjYNMXBMeRKk9E6SM1vhwmtwdgtKuJm513rHJ
WCAHT_STRICT_CHAIN_GATE=1
WCAHT_REQUIRE_SIGNED_LEAF=1
WCAHT_BATCHER_URLS=http://$RPC1:9300,http://$RPC2:9300
WCAHT_BATCHER_SHARD_HOSTS=http://$RPC1,http://$RPC2
WCAHT_BATCHER_SHARD_BASE_PORT=9400
EOF
umask 022

cat > "$R/bin/run-batcher-shard" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
shard="${1:-}"
if [[ ! "${shard}" =~ ^([0-9]|1[0-5])$ ]]; then
  echo "batch shard must be an integer from 0 through 15" >&2
  exit 2
fi
export WCAHT_BATCH_SHARD="${shard}"
exec /home/ubuntu/skyreach/bin/wcaht-seal-batcher "0.0.0.0:$((9400 + shard))"
EOF
chmod 755 "$R/bin/run-batcher-shard"

# --- systemd units ---------------------------------------------------------------------------------
TMP=$(mktemp -d)
cat > "$TMP/skyreach.slice" <<'EOF'
[Unit]
Description=Skyreach Chat services (capped: never starve the WCAHT node or the website)

[Slice]
MemoryMax=3G
CPUQuota=200%
CPUWeight=20
IOWeight=20
EOF

common() { # $1 = description
  cat <<EOF
[Unit]
Description=$1
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=ubuntu
WorkingDirectory=$R
Slice=skyreach.slice
Nice=10
Restart=always
RestartSec=2
LimitNOFILE=65536
EOF
}

{ common "Skyreach relay (ciphertext mailbox)"
  cat <<EOF
Environment="WCAHT_RELAY_PEERS=http://$PEER:9200"
Environment="WCAHT_RELAY_DATA=$R/data/relay"
ExecStart=$R/bin/wcaht-seal-relay 0.0.0.0:9200
StandardOutput=append:$R/logs/relay.log
StandardError=append:$R/logs/relay.log

[Install]
WantedBy=multi-user.target
EOF
} > "$TMP/skyreach-relay.service"

{ common "Skyreach directory (hash of phone -> contact card)"
  cat <<EOF
Environment="WCAHT_DIRECTORY_PEERS=http://$PEER:9988"
Environment="WCAHT_DIRECTORY_DATA=$R/data/directory"
ExecStart=$R/bin/wcaht-seal-directory 0.0.0.0:9988
StandardOutput=append:$R/logs/directory.log
StandardError=append:$R/logs/directory.log

[Install]
WantedBy=multi-user.target
EOF
} > "$TMP/skyreach-directory.service"

{ common "Skyreach gateway on port %i (holds key shares, saved under data/gateway-%i)"
  cat <<EOF
EnvironmentFile=$R/gateway.env
Environment="WCAHT_GATEWAY_DATA=$R/data/gateway-%i"
ExecStart=$R/bin/wcaht-seal-gateway 0.0.0.0:%i
StandardOutput=append:$R/logs/gw-%i.log
StandardError=append:$R/logs/gw-%i.log

[Install]
WantedBy=multi-user.target
EOF
} > "$TMP/skyreach-gw@.service"

{ common "Skyreach batcher (legacy :9300)"
  cat <<EOF
EnvironmentFile=$R/batcher.env
ExecStart=$R/bin/wcaht-seal-batcher 0.0.0.0:9300
StandardOutput=append:$R/logs/batcher.log
StandardError=append:$R/logs/batcher.log

[Install]
WantedBy=multi-user.target
EOF
} > "$TMP/skyreach-batcher.service"

{ common "Skyreach batcher shard %i of 16"
  cat <<EOF
EnvironmentFile=$R/batcher.env
Environment=WCAHT_BATCH_SHARD=%i
ExecStart=$R/bin/run-batcher-shard %i
StandardOutput=append:$R/logs/batcher-shard-%i.log
StandardError=append:$R/logs/batcher-shard-%i.log

[Install]
WantedBy=multi-user.target
EOF
} > "$TMP/skyreach-batcher-shard@.service"

if [ "$STATS" = 1 ]; then
  { common "Skyreach live status page"
    cat <<EOF
Environment="WCAHT_STATS_NODES=$RPC1,$RPC2"
Environment="WCAHT_STATS_CHAIN=http://127.0.0.1:8901/health"
ExecStart=$R/bin/wcaht-seal-stats 0.0.0.0:9301
StandardOutput=append:$R/logs/stats.log
StandardError=append:$R/logs/stats.log

[Install]
WantedBy=multi-user.target
EOF
  } > "$TMP/skyreach-stats.service"
fi

for f in "$TMP"/*; do
  n=$(basename "$f")
  if [ -e "$U/$n" ]; then echo "SETUP_STOP: $U/$n already exists (not overwriting)"; exit 1; fi
done
sudo -n install -m 644 "$TMP"/* "$U"/
rm -rf "$TMP"
sudo -n systemctl daemon-reload

# --- firewall: phones reach these ports directly -----------------------------------------------------
sudo -n ufw allow 9200/tcp comment 'skyreach relay' >/dev/null
for p in $GW_PORTS; do sudo -n ufw allow "$p/tcp" comment 'skyreach gateway' >/dev/null; done
sudo -n ufw allow 9300/tcp comment 'skyreach batcher' >/dev/null
sudo -n ufw allow 9400:9415/tcp comment 'skyreach batcher shards' >/dev/null
sudo -n ufw allow 9988/tcp comment 'skyreach directory' >/dev/null
[ "$STATS" = 1 ] && sudo -n ufw allow 9301/tcp comment 'skyreach status page' >/dev/null

# --- start ------------------------------------------------------------------------------------------
UNITS="skyreach-relay skyreach-directory skyreach-batcher"
for s in $(seq 0 15); do UNITS="$UNITS skyreach-batcher-shard@$s"; done
for p in $GW_PORTS; do UNITS="$UNITS skyreach-gw@$p"; done
[ "$STATS" = 1 ] && UNITS="$UNITS skyreach-stats"
sudo -n systemctl enable --now $UNITS >/dev/null 2>&1
sleep 4
bad=0
for u in $UNITS; do
  if ! systemctl is-active --quiet "$u"; then echo "NOT ACTIVE: $u"; bad=1; fi
done
[ $bad = 0 ] || { echo "SETUP_STOP: some units are not active"; exit 1; }
echo "units active: $(echo $UNITS | wc -w)"
echo SETUP_OK
