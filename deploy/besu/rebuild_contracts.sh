#!/bin/bash
# 鏈重建後，在新鏈上把 HiBA 的 3 份合約部署回「原本的位址」，並依匯出檔重新登記設備。
# 合約位址只由部署者與 nonce 決定：照舊鏈的 nonce 部署（中間用 0 元自轉帳補號），節點的 env.json 都不用改。
#
#   sudo env "PATH=/home/user/.foundry/bin:$PATH" bash rebuild_contracts.sh --export ~/chain-export-20261203.json \
#        --contracts ~/rebuild/contract [--rpc http://localhost:8545] [--admin-key /home/user/.hiba_admin.key]
#
# 匯出檔（舊鏈還在時產生）：devices[]（ek、publicKey、active、wallet）、validatorRegistry.validators[]（ek、domain、status）、
# 以及 TPMDeviceRegistry / FileProtectionContract / ValidatorRegistry 的舊位址。
# 舊鏈：TPMDeviceRegistry 在管理員 nonce 0、FileProtectionContract 在 nonce 8、ValidatorRegistry 在 nonce 26（2026-12-03）。
set -uo pipefail

RPC="http://localhost:8545"
ADMIN_KEY_FILE="/home/user/.hiba_admin.key"
EXPORT=""
CONTRACTS=""
NONCE_REGISTRY=0
NONCE_FILE=8
NONCE_VALIDATOR=26

ok()   { echo "  ✔ $*"; }
fail() { echo "  ✘ $*"; exit 1; }
step() { echo; echo "== $* =="; }

while [ $# -gt 0 ]; do
    case "$1" in
        --rpc) RPC="$2"; shift 2 ;;
        --admin-key) ADMIN_KEY_FILE="$2"; shift 2 ;;
        --export) EXPORT="$2"; shift 2 ;;
        --contracts) CONTRACTS="$2"; shift 2 ;;
        -h|--help) sed -n '2,11p' "$0"; exit 0 ;;
        *) fail "不認得的選項: $1" ;;
    esac
done
[ -f "$EXPORT" ] || fail "需要 --export <匯出檔>"
[ -f "$CONTRACTS/TPMDeviceRegistry.sol" ] || fail "需要 --contracts <合約原始碼目錄>"
command -v forge >/dev/null && command -v cast >/dev/null || fail "沒有 forge / cast（PATH 要包含 ~/.foundry/bin）"
[ -r "$ADMIN_KEY_FILE" ] || fail "讀不到 $ADMIN_KEY_FILE（請用 sudo 執行）"
KEY="$(tr -d ' \n\r' < "$ADMIN_KEY_FILE")"
[[ "$KEY" == 0x* ]] || KEY="0x$KEY"
ADMIN="$(cast wallet address "$KEY")" || fail "管理員私鑰格式不對"
TX=(--rpc-url "$RPC" --private-key "$KEY" --legacy --gas-price 0)

jq_() { python3 -c "import json,sys; d=json.load(open(sys.argv[1])); print($1)" "$EXPORT"; }
OLD_REG="$(jq_ 'd["TPMDeviceRegistry"]')"
OLD_FILE="$(jq_ 'd["FileProtectionContract"]')"
OLD_VR="$(jq_ 'd["ValidatorRegistry"]')"

step "1. 確認鏈與管理員"
ok "Chain ID $(cast chain-id --rpc-url "$RPC")，區塊 $(cast block-number --rpc-url "$RPC")，管理員 $ADMIN"
nonce() { cast nonce "$ADMIN" --rpc-url "$RPC"; }
[ "$(nonce)" = "$NONCE_REGISTRY" ] || fail "管理員 nonce 是 $(nonce)，不是 $NONCE_REGISTRY（新鏈上已經用過這把金鑰？）"
[ "$(cast code "$OLD_REG" --rpc-url "$RPC")" = 0x ] || fail "$OLD_REG 已經有合約"
[ "$(cast compute-address "$ADMIN" --nonce $NONCE_REGISTRY | grep -o '0x[0-9a-fA-F]*' | tr A-F a-f)" = "${OLD_REG,,}" ] || fail "nonce $NONCE_REGISTRY 算出的位址不是 $OLD_REG"
[ "$(cast compute-address "$ADMIN" --nonce $NONCE_FILE | grep -o '0x[0-9a-fA-F]*' | tr A-F a-f)" = "${OLD_FILE,,}" ] || fail "nonce $NONCE_FILE 算出的位址不是 $OLD_FILE"
[ "$(cast compute-address "$ADMIN" --nonce $NONCE_VALIDATOR | grep -o '0x[0-9a-fA-F]*' | tr A-F a-f)" = "${OLD_VR,,}" ] || fail "nonce $NONCE_VALIDATOR 算出的位址不是 $OLD_VR"
ok "3 個 nonce 都對應到原本的位址"

step "2. 編譯"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src"
cp "$CONTRACTS/TPMDeviceRegistry.sol" "$CONTRACTS/FileMetadataContract.sol" "$CONTRACTS/ValidatorRegistry.sol" "$WORK/src/"
cat > "$WORK/foundry.toml" <<'EOF'
[profile.default]
src = "src"
out = "out"
optimizer = true
optimizer_runs = 200
evm_version = "paris"
EOF
(cd "$WORK" && forge build >/dev/null 2>&1) || { (cd "$WORK" && forge build 2>&1 | tail -20); fail "編譯失敗"; }
ok "編譯完成"
BROADCAST=""
forge create --help 2>/dev/null | grep -q -- "--broadcast" && BROADCAST="--broadcast"

deploy() { # $1 = 檔名:合約名，$2 = 預期位址，其餘 = constructor 參數
    local c=$1 want=$2 log addr; shift 2
    local args=(); [ $# -gt 0 ] && args=(--constructor-args "$@")
    log="$(cd "$WORK" && forge create "src/$c" "${TX[@]}" $BROADCAST "${args[@]}" 2>&1)"
    addr="$(echo "$log" | awk '/Deployed to:/ {print $NF}')"
    [ -n "$addr" ] || { echo "$log" | tail -n 15 | sed 's/^/    /'; fail "部署 $c 失敗"; }
    [ "${addr,,}" = "${want,,}" ] || fail "$c 部署到 $addr，不是 $want"
    ok "$c  $addr"
}
bump_to() { # 用 0 元自轉帳把 nonce 補到 $1
    local n
    n=$(nonce)
    [ "$n" -le "$1" ] || fail "nonce 已經是 $n，超過 $1"
    while [ "$n" -lt "$1" ]; do
        cast send "$ADMIN" --value 0 "${TX[@]}" >/dev/null || fail "補 nonce 的交易失敗（nonce $n）"
        n=$(nonce)
    done
    ok "nonce 補到 $n"
}

step "3. 部署到原本的位址"
deploy TPMDeviceRegistry.sol:TPMDeviceRegistry "$OLD_REG"
bump_to $NONCE_FILE
deploy FileMetadataContract.sol:FileProtectionContract "$OLD_FILE"
cast send "$OLD_FILE" "setDeviceRegistry(address)" "$OLD_REG" "${TX[@]}" >/dev/null || fail "setDeviceRegistry 失敗"
ok "檔案合約只接受已綁定到設備 EK 的錢包"
bump_to $NONCE_VALIDATOR
deploy ValidatorRegistry.sol:ValidatorRegistry "$OLD_VR" "$OLD_REG"

step "4. 重新登記設備"
python3 -c 'import json,sys
for d in json.load(open(sys.argv[1]))["devices"]:
    print(d["ek"], d["publicKey"], "1" if d["active"] else "0", d["wallet"])' "$EXPORT" |
while read -r EK PUB ACTIVE WALLET; do
    cast send "$OLD_REG" "registerDevice(string,string)" "$EK" "$PUB" "${TX[@]}" >/dev/null || fail "registerDevice ${EK:0:16}… 失敗"
    msg="登記"
    if [ "$ACTIVE" = 0 ]; then
        cast send "$OLD_REG" "revokeDevice(string)" "$EK" "${TX[@]}" >/dev/null || fail "revokeDevice ${EK:0:16}… 失敗"
        msg="$msg、撤銷"
    elif [ "${WALLET,,}" != 0x0000000000000000000000000000000000000000 ]; then
        cast send "$OLD_FILE" "bindDeviceWallet(string,address)" "$EK" "$WALLET" "${TX[@]}" >/dev/null || fail "bindDeviceWallet ${EK:0:16}… 失敗"
        msg="$msg、綁定錢包 $WALLET"
    fi
    ok "${EK:0:16}…  $msg"
done || exit 1

step "5. Validator 名單的例外設定"
DEF="$(jq_ 'd["validatorRegistry"]["defaultDomain"]')"
[ "$DEF" = default ] || { cast send "$OLD_VR" "setDefaultDomain(string)" "$DEF" "${TX[@]}" >/dev/null || fail "setDefaultDomain 失敗"; ok "預設網域 $DEF"; }
python3 -c 'import json,sys
for v in json.load(open(sys.argv[1]))["validatorRegistry"]["validators"]:
    print(v["ek"], v["status"], v["domain"] or "-")' "$EXPORT" |
while read -r EK ST DOM; do
    if [ "$DOM" != - ] && [ "$DOM" != "$DEF" ]; then
        cast send "$OLD_VR" "setDomain(string,string)" "$EK" "$DOM" "${TX[@]}" >/dev/null || fail "setDomain ${EK:0:16}… 失敗"
        ok "${EK:0:16}…  網域 $DOM"
    fi
    case "$ST" in
        2) cast send "$OLD_VR" "suspendValidator(string)" "$EK" "${TX[@]}" >/dev/null || fail "suspendValidator 失敗"; ok "${EK:0:16}…  暫停" ;;
        3) cast send "$OLD_VR" "revokeValidator(string)" "$EK" "${TX[@]}" >/dev/null || fail "revokeValidator 失敗"; ok "${EK:0:16}…  撤銷" ;;
    esac
done || exit 1

step "6. 檢查"
ok "設備 $(cast call "$OLD_REG" "getDeviceCount()(uint256)" --rpc-url "$RPC") 台（active $(cast call "$OLD_REG" "getActiveDeviceCount()(uint256)" --rpc-url "$RPC")）"
ok "Validator 門檻 $(cast call "$OLD_VR" "requiredThreshold()(uint256)" --rpc-url "$RPC")，active $(cast call "$OLD_VR" "activeCount()(uint256)" --rpc-url "$RPC")"
ok "完成。節點的 env.json 不用改；HiBA 不必重啟，若有節點連不回來再重啟。"
