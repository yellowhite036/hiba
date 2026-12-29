#!/bin/bash
# 部署「問 AI」的鏈上紀錄合約 AskLog。
#
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash deploy_ask_log.sh --rpc http://127.0.0.1:8545 \
#       --wallets <DeviceWallets> --admin-key /home/user/.hiba_admin.key
#
# - 部署者沒有任何權限；寫入的人必須是已綁定錢包、仍有效的設備。
# - 部署完把位址填進 hiba-core/src/main/java/org/gslab/asklog/AskLog.java 的 DEFAULT_CONTRACT，再部署新版 jar。
# 選項：--contracts <目錄>、--test-only（只編譯與測試合約，不連鏈、不用私鑰）
set -uo pipefail
RPC=""; WALLETS=""; ADMIN_KEY_FILE=""; TEST_ONLY=0
CONTRACTS="$(cd "$(dirname "$0")" && pwd)/../../hiba-core/contract"
ok()   { echo "  ✔ $*"; }
fail() { echo "  ✘ $*"; exit 1; }
while [ $# -gt 0 ]; do
    case "$1" in
        --rpc) RPC="$2"; shift 2 ;;
        --wallets) WALLETS="$2"; shift 2 ;;
        --admin-key) ADMIN_KEY_FILE="$2"; shift 2 ;;
        --contracts) CONTRACTS="$2"; shift 2 ;;
        --test-only) TEST_ONLY=1; shift ;;
        -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
        *) fail "不認得的選項: $1" ;;
    esac
done
command -v forge >/dev/null && command -v cast >/dev/null || fail "沒有 forge / cast（PATH 要包含 ~/.foundry/bin）"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src/test"
cp "$CONTRACTS/AskLog.sol" "$WORK/src/" && cp "$CONTRACTS/test/AskLog.t.sol" "$WORK/src/test/" || fail "找不到合約"
cat > "$WORK/foundry.toml" <<'EOF'
[profile.default]
src = "src"
test = "src/test"
out = "out"
optimizer = true
optimizer_runs = 200
evm_version = "paris"
EOF
(cd "$WORK" && forge test 2>&1) > "$WORK/log" || { tail -30 "$WORK/log"; fail "合約測試沒有通過"; }
grep -E "^\[|Suite result|passed" "$WORK/log" | sed 's/^/    /'
ok "合約測試通過"
[ "$TEST_ONLY" = 0 ] || exit 0

ADDR_RE='^0x[0-9a-fA-F]{40}$'
[ -n "$RPC" ] || fail "需要 --rpc"
[[ "$WALLETS" =~ $ADDR_RE ]] || fail "需要 --wallets <DeviceWallets 位址>"
[ -r "$ADMIN_KEY_FILE" ] || fail "讀不到私鑰檔 $ADMIN_KEY_FILE（在 Pi 上要用 sudo）"
CHAIN_ID="$(cast chain-id --rpc-url "$RPC" 2>/dev/null)" || fail "連不到 $RPC"
[ "$CHAIN_ID" = 31337 ] && fail "Chain ID 是 31337（Anvil 測試鏈），不是 Besu"
ok "Chain ID $CHAIN_ID"
REG="$(cast call "$WALLETS" "deviceRegistry()(address)" --rpc-url "$RPC" 2>/dev/null)" || fail "$WALLETS 不像 DeviceWallets"
ok "DeviceWallets ${WALLETS}，設備登記合約 $REG"
KEY="$(tr -d ' \r\n' < "$ADMIN_KEY_FILE")"; [[ "$KEY" == 0x* ]] || KEY="0x$KEY"
BROADCAST=""; forge create --help 2>/dev/null | grep -q -- "--broadcast" && BROADCAST="--broadcast"
LOG="$(cd "$WORK" && forge create src/AskLog.sol:AskLog --rpc-url "$RPC" --private-key "$KEY" \
    --legacy --gas-price 0 $BROADCAST --constructor-args "$WALLETS" 2>&1)"
ADDR="$(echo "$LOG" | awk '/Deployed to:/ {print $NF}')"
[ -n "$ADDR" ] || { echo "$LOG" | tail -n 20 | sed 's/^/    /'; fail "部署失敗（訊息如上）"; }
[ "$(cast call "$ADDR" "devices()(address)" --rpc-url "$RPC" | tr A-F a-f)" = "$(echo "$REG" | tr A-F a-f)" ] || fail "讀回來的設備登記合約不對"
ok "AskLog $ADDR"
