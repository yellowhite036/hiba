#!/bin/bash
# 部署任務安全閘門的鏈上政策 ServicePolicy（docs/VALIDATOR_DESIGN.md 第 2b 階段）。
#
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash deploy_policy.sh --rpc http://127.0.0.1:8545 \
#       --governance <HiBAGovernance> --admin-key /home/user/.hiba_admin.key
#
# - 建構時登記第一批服務的等級（--services，預設是下面 DEFAULT_SERVICES）；之後只能由治理合約投票修改。
# - 等級規則用合約的預設值：L0、L1 過半數；L2 2/3（5 台要 4 台）；L3 2/3 且 1 人核准；核准最多等 10 分鐘。
# - 部署完把位址填進 hiba-core/src/main/java/org/gslab/governance/GovernanceConfig.java 的 DEFAULT_SERVICE_POLICY，
#   再部署新版 jar。
# 選項：--services "名稱=等級,名稱=等級,…"、--contracts <目錄>
set -uo pipefail

DEFAULT_SERVICES="BlockchainFileIntegrity=0,getFile=1,getModel=1,trainDeepModel=2,BlockchainFileProtect=2,NTP=3,InitializeDevice=3"

RPC=""
GOV=""
SERVICES="$DEFAULT_SERVICES"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CONTRACTS="$SCRIPT_DIR/../../hiba-core/contract"
ADMIN_KEY_FILE=""

ok()   { echo "  ✔ $*"; }
fail() { echo "  ✘ $*"; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --rpc) RPC="$2"; shift 2 ;;
        --governance) GOV="$2"; shift 2 ;;
        --services) SERVICES="$2"; shift 2 ;;
        --admin-key) ADMIN_KEY_FILE="$2"; shift 2 ;;
        --contracts) CONTRACTS="$2"; shift 2 ;;
        -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
        *) fail "不認得的選項: $1" ;;
    esac
done

ADDR_RE='^0x[0-9a-fA-F]{40}$'
[ -n "$RPC" ] || fail "需要 --rpc"
[[ "$GOV" =~ $ADDR_RE ]] || fail "需要 --governance <HiBAGovernance 位址>"
[ -r "$ADMIN_KEY_FILE" ] || fail "讀不到私鑰檔 $ADMIN_KEY_FILE（用 --admin-key 指定；在 Pi 上要用 sudo）"
command -v forge >/dev/null || fail "沒有 forge"
command -v cast >/dev/null || fail "沒有 cast"
[ -f "$CONTRACTS/ServicePolicy.sol" ] || fail "找不到 $CONTRACTS/ServicePolicy.sol"

# 服務清單 → 兩個陣列參數 [a,b,…] [1,2,…]
NAMES=""
LEVELS=""
IFS=',' read -ra PAIRS <<< "$SERVICES"
for pair in "${PAIRS[@]}"; do
    name="${pair%=*}"
    level="${pair##*=}"
    [[ "$name" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || fail "服務名稱不對：「$name」"
    [[ "$level" =~ ^[0-3]$ ]] || fail "$name 的等級要是 0～3：「$level」"
    NAMES="${NAMES:+$NAMES,}$name"
    LEVELS="${LEVELS:+$LEVELS,}$level"
done
[ -n "$NAMES" ] || fail "--services 是空的"

CHAIN_ID="$(cast chain-id --rpc-url "$RPC" 2>/dev/null)" || fail "連不到 $RPC"
[ "$CHAIN_ID" = 31337 ] && fail "Chain ID 是 31337（Anvil 測試鏈），不是 Besu"
ok "Chain ID $CHAIN_ID"
cast call "$GOV" "proposalCount()(uint256)" --rpc-url "$RPC" >/dev/null 2>&1 \
    || fail "$GOV 不像 HiBAGovernance（proposalCount 失敗）"
ok "HiBAGovernance $GOV"

KEY="$(tr -d ' \r\n' < "$ADMIN_KEY_FILE")"
[[ "$KEY" == 0x* ]] || KEY="0x$KEY"
ADDR="$(cast wallet address --private-key "$KEY" 2>/dev/null)" || fail "私鑰格式不對"
ok "部署者 $ADDR（部署後沒有任何權限，只有治理合約能修改）"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src"
cp "$CONTRACTS/ServicePolicy.sol" "$WORK/src/"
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

LOG="$(cd "$WORK" && forge create src/ServicePolicy.sol:ServicePolicy --rpc-url "$RPC" --private-key "$KEY" \
    --legacy --gas-price 0 $BROADCAST --constructor-args "$GOV" "[$NAMES]" "[$LEVELS]" 2>&1)"
POLICY="$(echo "$LOG" | awk '/Deployed to:/ {print $NF}')"
[ -n "$POLICY" ] || { echo "$LOG" | tail -n 20 | sed 's/^/    /'; fail "ServicePolicy 部署失敗（訊息如上）"; }
ok "ServicePolicy $POLICY"

# 確認
lower() { tr 'A-F' 'a-f'; }
[ "$(cast call "$POLICY" "governance()(address)" --rpc-url "$RPC" | lower)" = "$(echo "$GOV" | lower)" ] \
    || fail "ServicePolicy.governance() 不是 $GOV"
ok "只能由治理合約修改"
for pair in "${PAIRS[@]}"; do
    name="${pair%=*}"
    level="${pair##*=}"
    got="$(cast call "$POLICY" "levelOf(string)(uint8,bool)" "$name" --rpc-url "$RPC" | tr '\n' ' ')"
    [ "$got" = "$level true " ] || fail "$name 讀回來是「$got」，應該是 L$level"
    ok "$name → L$level"
done
got="$(cast call "$POLICY" "levelOf(string)(uint8,bool)" "notListed" --rpc-url "$RPC" | tr '\n' ' ')"
[ "$got" = "3 false " ] || fail "沒有登記的服務應該是 L3，讀回來是「$got」"
ok "沒有登記的服務 → L3"
ok "5 台時需要的簽章：L0 $(cast call "$POLICY" "requiredSignatures(uint8,uint256)(uint256)" 0 5 --rpc-url "$RPC")、L1 $(cast call "$POLICY" "requiredSignatures(uint8,uint256)(uint256)" 1 5 --rpc-url "$RPC")、L2 $(cast call "$POLICY" "requiredSignatures(uint8,uint256)(uint256)" 2 5 --rpc-url "$RPC")、L3 $(cast call "$POLICY" "requiredSignatures(uint8,uint256)(uint256)" 3 5 --rpc-url "$RPC")；人工核准期限 $(cast call "$POLICY" "reviewTimeout()(uint256)" --rpc-url "$RPC") 秒"

if [ -f "$PWD/besu-deploy/deploy.json" ]; then
    python3 - "$PWD/besu-deploy/deploy.json" "$POLICY" <<'EOF' && ok "已寫入 besu-deploy/deploy.json"
import json, sys
p, policy = sys.argv[1:3]
d = json.load(open(p))
d["ServicePolicy"] = policy
json.dump(d, open(p, "w"), indent=2)
EOF
fi

cat <<EOF

  ServicePolicy $POLICY

把位址填進 hiba-core/src/main/java/org/gslab/governance/GovernanceConfig.java 的 DEFAULT_SERVICE_POLICY，
然後部署新版 jar。
EOF
