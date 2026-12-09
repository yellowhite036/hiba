#!/bin/bash
# 部署治理合約 HiBAGovernance 與發起者角色合約 InitiatorRegistry（第一階段：舊的三個合約不轉移）。
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash deploy_governance.sh --rpc http://127.0.0.1:8545 \
#       --validators <ValidatorRegistry 位址> --wallets <FileMetadata 位址> --admin-key /home/user/.hiba_admin.key
# 投票者＝ValidatorRegistry 的有效 Validator，用 FileMetadata 綁定到 EK 的設備錢包投票，過半數通過。
# 部署者（--admin-key）成為復原金鑰：只能提「復原提案」，--recovery-days 天後才能執行，期間 Validator 過半數可否決。
# 選項：--lifetime-days N（提案期限，預設 7）、--recovery-days N（復原延遲，預設 7）、--contracts <目錄>
set -uo pipefail

RPC=""
VALIDATORS=""
WALLETS=""
LIFETIME_DAYS=7
RECOVERY_DAYS=7
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CONTRACTS="$SCRIPT_DIR/../../hiba-core/contract"
ADMIN_KEY_FILE=""

ok()   { echo "  ✔ $*"; }
fail() { echo "  ✘ $*"; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --rpc) RPC="$2"; shift 2 ;;
        --validators) VALIDATORS="$2"; shift 2 ;;
        --wallets) WALLETS="$2"; shift 2 ;;
        --admin-key) ADMIN_KEY_FILE="$2"; shift 2 ;;
        --lifetime-days) LIFETIME_DAYS="$2"; shift 2 ;;
        --recovery-days) RECOVERY_DAYS="$2"; shift 2 ;;
        --contracts) CONTRACTS="$2"; shift 2 ;;
        -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
        *) fail "不認得的選項: $1" ;;
    esac
done

[ -n "$RPC" ] || fail "需要 --rpc"
[[ "$VALIDATORS" =~ ^0x[0-9a-fA-F]{40}$ ]] || fail "需要 --validators <ValidatorRegistry 位址>"
[[ "$WALLETS" =~ ^0x[0-9a-fA-F]{40}$ ]] || fail "需要 --wallets <FileMetadata 位址>"
[[ "$LIFETIME_DAYS" =~ ^[0-9]+$ && "$LIFETIME_DAYS" -ge 1 ]] || fail "--lifetime-days 至少 1"
[[ "$RECOVERY_DAYS" =~ ^[0-9]+$ ]] || fail "--recovery-days 要是整數"
[ -r "$ADMIN_KEY_FILE" ] || fail "讀不到私鑰檔 $ADMIN_KEY_FILE（用 --admin-key 指定；在 Pi 上要用 sudo）"
command -v forge >/dev/null || fail "沒有 forge"
command -v cast >/dev/null || fail "沒有 cast"
for f in HiBAGovernance.sol InitiatorRegistry.sol; do
    [ -f "$CONTRACTS/$f" ] || fail "找不到 $CONTRACTS/$f"
done

CHAIN_ID="$(cast chain-id --rpc-url "$RPC" 2>/dev/null)" || fail "連不到 $RPC"
[ "$CHAIN_ID" = 31337 ] && fail "Chain ID 是 31337（Anvil 測試鏈），不是 Besu"
ok "Chain ID $CHAIN_ID"

SET="$(cast call "$VALIDATORS" "getValidatorSet()(uint256,uint256,string[],string[],string[])" --rpc-url "$RPC" 2>/dev/null)" \
    || fail "$VALIDATORS 不像 ValidatorRegistry（getValidatorSet 失敗）"
ok "ValidatorRegistry $VALIDATORS：$(echo "$SET" | sed -n 3p | tr -cd ',' | wc -c | awk '{print $1+1}') 位有效 Validator"
cast call "$WALLETS" "getWalletOfDevice(string)(address)" "x" --rpc-url "$RPC" >/dev/null 2>&1 \
    || fail "$WALLETS 不像 FileMetadata（getWalletOfDevice 失敗）"
ok "FileMetadata $WALLETS"

KEY="$(tr -d ' \r\n' < "$ADMIN_KEY_FILE")"
[[ "$KEY" == 0x* ]] || KEY="0x$KEY"
ADDR="$(cast wallet address --private-key "$KEY" 2>/dev/null)" || fail "私鑰格式不對"
ok "部署者＝復原金鑰 $ADDR"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src"
cp "$CONTRACTS/HiBAGovernance.sol" "$CONTRACTS/InitiatorRegistry.sol" "$WORK/src/"
cat > "$WORK/foundry.toml" <<'EOF'
[profile.default]
src = "src"
out = "out"
optimizer = true
optimizer_runs = 200
evm_version = "paris"
EOF
BROADCAST=""
forge create --help 2>/dev/null | grep -q -- "--broadcast" && BROADCAST="--broadcast"

create() {  # create <合約> <constructor 參數...> → 印出位址
    local name="$1"; shift
    local log
    log="$(cd "$WORK" && forge create "src/$name.sol:$name" --rpc-url "$RPC" --private-key "$KEY" \
        --legacy --gas-price 0 $BROADCAST --constructor-args "$@" 2>&1)"
    local addr; addr="$(echo "$log" | awk '/Deployed to:/ {print $NF}')"
    [ -n "$addr" ] || { echo "$log" | tail -n 20 | sed 's/^/    /' >&2; return 1; }
    echo "$addr"
}

GOV="$(create HiBAGovernance "$VALIDATORS" "$WALLETS" "$ADDR" $((LIFETIME_DAYS * 86400)) $((RECOVERY_DAYS * 86400)))" \
    || fail "HiBAGovernance 部署失敗（訊息如上）"
ok "HiBAGovernance $GOV"
REG="$(create InitiatorRegistry "$GOV")" || fail "InitiatorRegistry 部署失敗（訊息如上）；HiBAGovernance 已部署在 $GOV"
ok "InitiatorRegistry $REG"

# 確認
[ "$(cast call "$REG" "governance()(address)" --rpc-url "$RPC" | tr 'A-F' 'a-f')" = "$(echo "$GOV" | tr 'A-F' 'a-f')" ] \
    || fail "InitiatorRegistry.governance() 不是 $GOV"
ok "InitiatorRegistry 只能由治理合約修改"
ok "提案期限 $(( $(cast call "$GOV" "proposalLifetime()(uint256)" --rpc-url "$RPC" | awk '{print $1}') / 86400 )) 天，復原延遲 $(( $(cast call "$GOV" "recoveryDelay()(uint256)" --rpc-url "$RPC" | awk '{print $1}') / 86400 )) 天"

if [ -f "$PWD/besu-deploy/deploy.json" ]; then
    python3 - "$PWD/besu-deploy/deploy.json" "$GOV" "$REG" <<'EOF' && ok "已寫入 besu-deploy/deploy.json"
import json, sys
p, gov, reg = sys.argv[1:4]
d = json.load(open(p))
d["HiBAGovernance"] = gov
d["InitiatorRegistry"] = reg
json.dump(d, open(p, "w"), indent=2)
EOF
fi

cat <<EOF

接下來：把這兩個位址填進 hiba-core/src/main/java/org/gslab/governance/GovernanceConfig.java 的
DEFAULT_GOVERNANCE、DEFAULT_INITIATOR_REGISTRY，再部署新版 jar（節點自動更新後就能投票）：
  HiBAGovernance    $GOV
  InitiatorRegistry $REG
EOF
