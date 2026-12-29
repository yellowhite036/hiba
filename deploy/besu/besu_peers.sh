#!/bin/bash
# 讓這台的 Besu 由 HiBA 管理 peer（與網路架構無關，見 hiba-core BesuPeers）：
#   - static-nodes.json 掛進容器（--static-nodes-file）：Besu 重開時照 HiBA 寫好的名單連線，不用等 HiBA
#   - 本機 WebSocket 開 ADMIN（只在 127.0.0.1:8546）：HiBA 用 admin_addPeer 即時補連線，不用重開 Besu
#
#   bash besu_peers.sh apply [--seed enode,enode,...] [--no-restart] [--dry-run]
#        改現有的 ~/besu/docker-compose.yml（先備份成 docker-compose.yml.before-peers），重建容器，等它連上 peer、追上高度。
#        static-nodes.json 不存在時先建立：--seed 給的 enode，沒給就用 compose 裡的 bootnodes。
#        已經改過就不會再改（可以重複執行）；一次只對一台執行，等它追上再做下一台（Validator 不能同時停兩台以上）。
#   bash besu_peers.sh init --p2p-host <這台的 IP> --bootnodes <enode,...> [--image hyperledger/besu:26.11.0]
#        新節點：依 docker-compose.node.yml 產生 ~/besu/docker-compose.yml（~/besu/genesis.json 要先放好，不會啟動），
#        並裝好「鏈停住時自動恢復」（besu_watchdog.py）
#   bash besu_peers.sh watchdog
#        只安裝或更新「鏈停住時自動恢復」（現有的節點用）
#   bash besu_peers.sh status
#        目前的 peers（admin_peers）、static-nodes.json 與 compose 設定
set -uo pipefail

DIR="${BESU_DIR:-$HOME/besu}"
COMPOSE="$DIR/docker-compose.yml"
STATIC="$DIR/static-nodes.json"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"

ok()   { echo "  ✔ $*"; }
warn() { echo "  ⚠ $*"; }
fail() { echo "  ✘ $*"; exit 1; }

rpc() { # rpc <method> [params]：本機 8545
    curl -s -m4 -X POST -H 'Content-Type: application/json' http://127.0.0.1:8545 \
        -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":${2:-[]}}" 2>/dev/null
}
hexval() { sed -n 's/.*"result":"0x\([0-9a-fA-F]*\)".*/\1/p' | head -1; }
height() { local h; h="$(rpc eth_blockNumber | hexval)"; [ -n "$h" ] && echo $((16#$h)); }
peers()  { local h; h="$(rpc net_peerCount | hexval)"; [ -n "$h" ] && echo $((16#$h)); }

seed_file() { # seed_file <enode,enode,...>：寫成 JSON 陣列（排除自己）
    local self list
    self="$(rpc net_enode | sed -n 's/.*"result":"enode:\/\/\([0-9a-f]*\)@.*/\1/p')"
    list="$(echo "$1" | tr ',' '\n' | sed 's/?.*//' | grep -E '^enode://[0-9a-f]{128}@' | grep -v "enode://${self:-none}@" | sort -u)"
    {
        echo "["
        echo "$list" | awk 'NF { if (n++) printf ",\n"; printf "  \"%s\"", $0 } END { if (n) printf "\n" }'
        echo "]"
    } > "$STATIC"
    ok "$STATIC：$(grep -c enode:// "$STATIC") 個 enode"
}

cmd_status() {
    echo "== compose（$COMPOSE）"
    grep -E 'rpc-ws-api|static-nodes|p2p-host|image:|network_mode' "$COMPOSE" | sed 's/^ */  /'
    echo "== static-nodes.json"
    if [ -f "$STATIC" ]; then sed 's/^/  /' "$STATIC"; else echo "  （沒有）"; fi
    echo "== 高度 $(height)、peers $(peers)"
    if [ -f "$DIR/qbft_rpc.py" ]; then
        python3 "$DIR/qbft_rpc.py" admin_peers '[]' 2>&1 | python3 -c '
import json, sys
try:
    r = json.load(sys.stdin)
except Exception as e:
    print("  admin_peers 讀不到：", e); sys.exit()
if "error" in r:
    print("  admin_peers：", r["error"].get("message")); sys.exit()
for p in r.get("result", []):
    n = p.get("network", {})
    print("  %-22s %s  %s" % (n.get("remoteAddress", "?"), "連進來" if n.get("inbound") else "連出去", p.get("enode", "")[:30] + "…"))
'
    fi
}

install_watchdog() { # install_watchdog [--no-check]：複製到 ~/besu 並加進 crontab；只同步的節點裝了也不會重啟
    local f
    for f in besu_watchdog.py qbft_rpc.py; do
        [ -f "$SCRIPT_DIR/$f" ] || { warn "缺少 $SCRIPT_DIR/$f，沒有安裝自動恢復"; return 1; }
        [ "$SCRIPT_DIR" -ef "$DIR" ] || install -m 755 "$SCRIPT_DIR/$f" "$DIR/$f" || { warn "寫不進 $DIR/$f"; return 1; }
    done
    command -v crontab >/dev/null || { warn "沒有 crontab（sudo apt install cron），裝好後執行：bash $0 watchdog"; return 1; }
    docker ps >/dev/null 2>&1 || warn "這個帳號不能用 docker，自動恢復不會有作用：sudo usermod -aG docker $USER，再重新登入"
    if python3 "$DIR/besu_watchdog.py" install "$@" >/dev/null; then ok "鏈停住時會自動恢復（紀錄：$DIR/watchdog.log）"
    else warn "自動恢復沒有裝好，修正後執行：bash $0 watchdog"; return 1; fi
}

cmd_init() {
    local host="" boot="" image="hyperledger/besu:26.11.0"
    while [ $# -gt 0 ]; do
        case "$1" in
            --p2p-host) host="$2"; shift 2 ;;
            --bootnodes) boot="$2"; shift 2 ;;
            --image) image="$2"; shift 2 ;;
            *) fail "不認得的選項：$1" ;;
        esac
    done
    [ -n "$host" ] && [ -n "$boot" ] || fail "要給 --p2p-host 與 --bootnodes"
    [ -f "$DIR/genesis.json" ] || fail "$DIR/genesis.json 不存在（從任何一台複製，必須完全相同）"
    [ -f "$COMPOSE" ] && { { [ -f "$COMPOSE.before-peers" ] || cp "$COMPOSE" "$COMPOSE.before-peers"; }; warn "已有 $COMPOSE，備份成 .before-peers 後覆蓋"; }
    mkdir -p "$DIR/data"
    sed -e "s|@P2P_HOST@|$host|" -e "s|@BOOTNODES@|$boot|" -e "s|@IMAGE@|$image|" \
        "$SCRIPT_DIR/docker-compose.node.yml" > "$COMPOSE" || fail "寫不進 $COMPOSE"
    ok "$COMPOSE（p2p-host $host、$image）"
    [ -f "$STATIC" ] || { echo "[" > "$STATIC"; echo "]" >> "$STATIC"; }
    # 先放 bootnodes；HiBA 換新版後會改寫成完整名單
    grep -q enode:// "$STATIC" || seed_file "$boot"
    install_watchdog --no-check || true   # 失敗不影響 Besu
    echo "  啟動：cd $DIR && docker compose up -d"
}

cmd_apply() {
    local seed="" restart=1 dry=0
    while [ $# -gt 0 ]; do
        case "$1" in
            --seed) seed="$2"; shift 2 ;;
            --no-restart) restart=0; shift ;;
            --dry-run) dry=1; shift ;;
            *) fail "不認得的選項：$1" ;;
        esac
    done
    [ -f "$COMPOSE" ] || fail "沒有 $COMPOSE"
    grep -q 'network_mode: host' "$COMPOSE" \
        || warn "容器不是 host 網路：127.0.0.1:8546 在容器裡，主機連不到；要另外把 8546 對應到主機的 127.0.0.1（ports: \"127.0.0.1:8546:8546\"，容器內 --rpc-ws-host=0.0.0.0）"
    local tmp changed=0
    tmp="$(mktemp)"
    cp "$COMPOSE" "$tmp"
    # 1. WebSocket 加 ADMIN
    if grep -q -- '--rpc-ws-api=' "$tmp" && ! grep -- '--rpc-ws-api=' "$tmp" | grep -q ADMIN; then
        sed -i 's/\(--rpc-ws-api=[A-Z0-9,]*\)/\1,ADMIN/' "$tmp"; changed=1
    elif ! grep -q -- '--rpc-ws-api=' "$tmp"; then
        fail "compose 沒有 --rpc-ws-api（沒開 WebSocket）：請照 docker-compose.node.yml 加上 --rpc-ws-enabled、--rpc-ws-host=127.0.0.1、--rpc-ws-port=8546、--rpc-ws-api=QBFT,ADMIN,ETH,NET"
    fi
    # 2. static-nodes.json 掛進容器
    if ! grep -q '/config/static-nodes.json:' "$tmp"; then
        sed -i 's|^\( *\)- \./data:/data$|&\n\1- ./static-nodes.json:/config/static-nodes.json:ro|' "$tmp"; changed=1
        grep -q '/config/static-nodes.json:' "$tmp" || fail "找不到 volumes 的 ./data:/data，請手動加上 ./static-nodes.json:/config/static-nodes.json:ro"
    fi
    if ! grep -q -- '--static-nodes-file=' "$tmp"; then
        sed -i 's|^\( *\)- --p2p-port=\([0-9]*\)$|&\n\1- --static-nodes-file=/config/static-nodes.json|' "$tmp"; changed=1
        grep -q -- '--static-nodes-file=' "$tmp" || fail "找不到 --p2p-port，請手動加上 --static-nodes-file=/config/static-nodes.json"
    fi
    # 3. static-nodes.json（Besu 指定了這個檔就必須存在）
    if [ "$dry" = 0 ] && { [ ! -f "$STATIC" ] || ! grep -q enode:// "$STATIC" || [ -n "$seed" ]; }; then
        if [ -z "$seed" ]; then
            seed="$(sed -n 's/.*--bootnodes=\(.*\)$/\1/p' "$tmp" | head -1)"
        fi
        [ -f "$STATIC" ] && { [ -f "$STATIC.before-peers" ] || cp "$STATIC" "$STATIC.before-peers"; }
        seed_file "$seed"
    fi
    if [ "$changed" = 0 ]; then
        rm -f "$tmp"
        ok "compose 已經是新設定，不用重建容器（HiBA 經 ADMIN 即時補連線）"
        return 0
    fi
    if [ "$dry" = 1 ]; then
        echo "  （--dry-run）會改成："
        diff "$COMPOSE" "$tmp" | sed 's/^/    /'
        rm -f "$tmp"
        return 0
    fi
    { [ -f "$COMPOSE.before-peers" ] || cp "$COMPOSE" "$COMPOSE.before-peers"; }
    cp "$tmp" "$COMPOSE"
    rm -f "$tmp"
    ok "$COMPOSE 已更新（備份 $COMPOSE.before-peers）"
    [ "$restart" = 1 ] || { echo "  沒有重建容器（--no-restart）：cd $DIR && docker compose up -d"; return 0; }

    local before after p syncing
    before="$(height)"
    echo "  重建容器（目前高度 ${before:-?}）…"
    (cd "$DIR" && docker compose up -d 2>&1 | sed 's/^/    /') || fail "docker compose up 失敗"
    for i in $(seq 90); do
        sleep 2
        after="$(height)"; p="$(peers)"
        syncing="$(rpc eth_syncing | grep -c '"result":false')"
        if [ -n "$after" ] && [ "${p:-0}" -ge 1 ] && [ "$syncing" = 1 ] && [ "$after" -ge "${before:-0}" ]; then
            ok "Besu 回來了：高度 $after、peers $p（$((i * 2)) 秒）"
            python3 "$DIR/qbft_rpc.py" admin_peers '[]' 2>/dev/null | grep -q '"result"' \
                && ok "ADMIN（127.0.0.1:8546）可以用" || warn "admin_peers 呼叫失敗"
            return 0
        fi
    done
    fail "180 秒內沒有追上（高度 ${after:-?}、peers ${p:-?}）：docker logs --tail 40 \$(docker ps -qf name=besu)；還原：cp $COMPOSE.before-peers $COMPOSE && docker compose up -d"
}

case "${1:-}" in
    apply) shift; cmd_apply "$@" ;;
    init) shift; cmd_init "$@" ;;
    status) cmd_status ;;
    watchdog) install_watchdog ;;
    *) sed -n '2,16p' "$0" ;;
esac
