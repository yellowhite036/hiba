#!/bin/bash
# 部署治理合約 HiBAGovernance（以及投票錢包合約 DeviceWallets、發起者角色合約 InitiatorRegistry）。
#
# 第二版（投票錢包改由 DeviceWallets 管理：第一次綁定由管理員、改綁要投票）：
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash deploy_governance.sh --rpc http://127.0.0.1:8545 \
#       --validators <ValidatorRegistry> --device-registry <TPMDeviceRegistry> --copy-wallets-from <FileMetadata> \
#       --initiator-registry <現有的 InitiatorRegistry> --admin-key /home/user/.hiba_admin.key
#   - 部署 DeviceWallets，把 FileMetadata 裡有效設備的錢包綁定照抄過去（管理員的「第一次綁定」）
#   - 部署 HiBAGovernance（投票者用 DeviceWallets 認錢包），設定 DeviceWallets.governance
#   - --initiator-registry：沿用現有的角色名單，不重新部署；要由「舊」治理合約投票把它移過來（腳本最後印出做法）
# 第一版（投票錢包直接讀 FileMetadata）：用 --wallets <FileMetadata> 取代 --device-registry。
#
# 投票者＝ValidatorRegistry 的有效 Validator，每台一票，過半數通過。
# 部署者（--admin-key）成為復原金鑰：只能提「復原提案」，--recovery-days 天後才能執行，期間 Validator 過半數可否決。
# 選項：--lifetime-days N（提案期限，預設 7）、--recovery-days N（復原延遲，預設 7）、--contracts <目錄>
set -uo pipefail

RPC=""
VALIDATORS=""
WALLETS=""
DEVICE_REGISTRY=""
COPY_FROM=""
INITIATOR_REGISTRY=""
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
        --device-registry) DEVICE_REGISTRY="$2"; shift 2 ;;
        --copy-wallets-from) COPY_FROM="$2"; shift 2 ;;
        --initiator-registry) INITIATOR_REGISTRY="$2"; shift 2 ;;
        --admin-key) ADMIN_KEY_FILE="$2"; shift 2 ;;
        --lifetime-days) LIFETIME_DAYS="$2"; shift 2 ;;
        --recovery-days) RECOVERY_DAYS="$2"; shift 2 ;;
        --contracts) CONTRACTS="$2"; shift 2 ;;
        -h|--help) sed -n '2,18p' "$0"; exit 0 ;;
        *) fail "不認得的選項: $1" ;;
    esac
done

[ -n "$RPC" ] || fail "需要 --rpc"
[[ "$VALIDATORS" =~ ^0x[0-9a-fA-F]{40}$ ]] || fail "需要 --validators <ValidatorRegistry 位址>"
ADDR_RE='^0x[0-9a-fA-F]{40}$'
if [ -n "$DEVICE_REGISTRY" ]; then
    [ -z "$WALLETS" ] || fail "--wallets 和 --device-registry 只能選一個"
    [[ "$DEVICE_REGISTRY" =~ $ADDR_RE ]] || fail "--device-registry 要是 TPMDeviceRegistry 位址"
    [ -z "$COPY_FROM" ] || [[ "$COPY_FROM" =~ $ADDR_RE ]] || fail "--copy-wallets-from 要是 FileMetadata 位址"
else
    [[ "$WALLETS" =~ $ADDR_RE ]] || fail "需要 --device-registry <TPMDeviceRegistry>（或第一版的 --wallets <FileMetadata>）"
    [ -z "$COPY_FROM" ] || fail "--copy-wallets-from 只能和 --device-registry 一起用"
fi
[ -z "$INITIATOR_REGISTRY" ] || [[ "$INITIATOR_REGISTRY" =~ $ADDR_RE ]] || fail "--initiator-registry 要是位址"
[[ "$LIFETIME_DAYS" =~ ^[0-9]+$ && "$LIFETIME_DAYS" -ge 1 ]] || fail "--lifetime-days 至少 1"
[[ "$RECOVERY_DAYS" =~ ^[0-9]+$ ]] || fail "--recovery-days 要是整數"
[ -r "$ADMIN_KEY_FILE" ] || fail "讀不到私鑰檔 $ADMIN_KEY_FILE（用 --admin-key 指定；在 Pi 上要用 sudo）"
command -v forge >/dev/null || fail "沒有 forge"
command -v cast >/dev/null || fail "沒有 cast"
for f in HiBAGovernance.sol InitiatorRegistry.sol DeviceWallets.sol; do
    [ -f "$CONTRACTS/$f" ] || fail "找不到 $CONTRACTS/$f"
done

CHAIN_ID="$(cast chain-id --rpc-url "$RPC" 2>/dev/null)" || fail "連不到 $RPC"
[ "$CHAIN_ID" = 31337 ] && fail "Chain ID 是 31337（Anvil 測試鏈），不是 Besu"
ok "Chain ID $CHAIN_ID"

SET="$(cast call "$VALIDATORS" "getValidatorSet()(uint256,uint256,string[],string[],string[])" --rpc-url "$RPC" 2>/dev/null)" \
    || fail "$VALIDATORS 不像 ValidatorRegistry（getValidatorSet 失敗）"
ok "ValidatorRegistry $VALIDATORS：$(echo "$SET" | sed -n 3p | tr -cd ',' | wc -c | awk '{print $1+1}') 位有效 Validator"
if [ -n "$WALLETS" ]; then
    cast call "$WALLETS" "getWalletOfDevice(string)(address)" "x" --rpc-url "$RPC" >/dev/null 2>&1 \
        || fail "$WALLETS 不像 FileMetadata（getWalletOfDevice 失敗）"
    ok "投票錢包讀 FileMetadata $WALLETS（第一版）"
else
    cast call "$DEVICE_REGISTRY" "isDeviceActive(string)(bool)" "x" --rpc-url "$RPC" >/dev/null 2>&1 \
        || fail "$DEVICE_REGISTRY 不像 TPMDeviceRegistry（isDeviceActive 失敗）"
    ok "TPMDeviceRegistry $DEVICE_REGISTRY"
    if [ -n "$COPY_FROM" ]; then
        cast call "$COPY_FROM" "getWalletOfDevice(string)(address)" "x" --rpc-url "$RPC" >/dev/null 2>&1 \
            || fail "$COPY_FROM 不像 FileMetadata（getWalletOfDevice 失敗）"
        ok "錢包綁定從 FileMetadata $COPY_FROM 照抄"
    fi
fi
if [ -n "$INITIATOR_REGISTRY" ]; then
    OLD_GOV="$(cast call "$INITIATOR_REGISTRY" "governance()(address)" --rpc-url "$RPC" 2>/dev/null)" \
        || fail "$INITIATOR_REGISTRY 不像 InitiatorRegistry（governance() 失敗）"
    ok "沿用 InitiatorRegistry $INITIATOR_REGISTRY（目前由 $OLD_GOV 管理）"
fi

KEY="$(tr -d ' \r\n' < "$ADMIN_KEY_FILE")"
[[ "$KEY" == 0x* ]] || KEY="0x$KEY"
ADDR="$(cast wallet address --private-key "$KEY" 2>/dev/null)" || fail "私鑰格式不對"
ok "部署者＝復原金鑰 $ADDR"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src"
cp "$CONTRACTS/HiBAGovernance.sol" "$CONTRACTS/InitiatorRegistry.sol" "$CONTRACTS/DeviceWallets.sol" "$WORK/src/"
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

TX=(--rpc-url "$RPC" --private-key "$KEY" --legacy --gas-price 0)
lower() { tr 'A-F' 'a-f'; }
ZERO=0x0000000000000000000000000000000000000000

DW=""
if [ -n "$DEVICE_REGISTRY" ]; then
    DW="$(create DeviceWallets "$DEVICE_REGISTRY")" || fail "DeviceWallets 部署失敗（訊息如上）"
    ok "DeviceWallets $DW"
    if [ -n "$COPY_FROM" ]; then
        TOTAL="$(cast call "$DEVICE_REGISTRY" "getRegisteredDevices(uint256,uint256)(string[],uint256)" 0 0 --rpc-url "$RPC" | sed -n 2p | awk '{print $1}')"
        [[ "$TOTAL" =~ ^[0-9]+$ ]] || fail "讀不到 TPMDeviceRegistry 的設備數"
        cast call "$DEVICE_REGISTRY" "getRegisteredDevices(uint256,uint256)(string[],uint256)" 0 "$TOTAL" --rpc-url "$RPC" | sed -n 1p \
            | python3 -c 'import json,sys; [print(e) for e in json.loads(sys.stdin.read())]' > "$WORK/eks" \
            || fail "無法解析設備清單"
        COPIED=0
        while read -r EK; do
            [ -n "$EK" ] || continue
            [ "$(cast call "$DEVICE_REGISTRY" "isDeviceActive(string)(bool)" "$EK" --rpc-url "$RPC")" = true ] \
                || { echo "  – ${EK:0:16}… 已撤銷，不照抄"; continue; }
            W="$(cast call "$COPY_FROM" "getWalletOfDevice(string)(address)" "$EK" --rpc-url "$RPC" | lower)"
            [ "$W" != "$ZERO" ] || { echo "  – ${EK:0:16}… 沒有錢包"; continue; }
            cast send "$DW" "bind(string,address)" "$EK" "$W" "${TX[@]}" >/dev/null \
                || fail "綁定 ${EK:0:16}… → $W 失敗（DeviceWallets 已部署在 $DW）"
            [ "$(cast call "$DW" "getWalletOfDevice(string)(address)" "$EK" --rpc-url "$RPC" | lower)" = "$W" ] \
                || fail "綁定 ${EK:0:16}… 後讀回來不對"
            ok "${EK:0:16}… → $W"
            COPIED=$((COPIED + 1))
        done < "$WORK/eks"
        ok "照抄 $COPIED 個錢包綁定"
    fi
    WALLETS="$DW"
fi

GOV="$(create HiBAGovernance "$VALIDATORS" "$WALLETS" "$ADDR" $((LIFETIME_DAYS * 86400)) $((RECOVERY_DAYS * 86400)))" \
    || fail "HiBAGovernance 部署失敗（訊息如上）"
ok "HiBAGovernance $GOV"
if [ -n "$DW" ]; then
    cast send "$DW" "setGovernance(address)" "$GOV" "${TX[@]}" >/dev/null || fail "DeviceWallets.setGovernance 失敗"
    [ "$(cast call "$DW" "governance()(address)" --rpc-url "$RPC" | lower)" = "$(echo "$GOV" | lower)" ] \
        || fail "DeviceWallets.governance() 不是 $GOV"
    ok "DeviceWallets 的改綁、解除只能由治理合約執行"
fi
if [ -n "$INITIATOR_REGISTRY" ]; then
    REG="$INITIATOR_REGISTRY"
else
    REG="$(create InitiatorRegistry "$GOV")" || fail "InitiatorRegistry 部署失敗（訊息如上）；HiBAGovernance 已部署在 $GOV"
    ok "InitiatorRegistry $REG"
fi

# 確認
if [ -z "$INITIATOR_REGISTRY" ]; then
    [ "$(cast call "$REG" "governance()(address)" --rpc-url "$RPC" | lower)" = "$(echo "$GOV" | lower)" ] \
        || fail "InitiatorRegistry.governance() 不是 $GOV"
    ok "InitiatorRegistry 只能由治理合約修改"
fi
ok "提案期限 $(( $(cast call "$GOV" "proposalLifetime()(uint256)" --rpc-url "$RPC" | awk '{print $1}') / 86400 )) 天，復原延遲 $(( $(cast call "$GOV" "recoveryDelay()(uint256)" --rpc-url "$RPC" | awk '{print $1}') / 86400 )) 天"

if [ -f "$PWD/besu-deploy/deploy.json" ]; then
    python3 - "$PWD/besu-deploy/deploy.json" "$GOV" "$REG" "$DW" <<'EOF' && ok "已寫入 besu-deploy/deploy.json"
import json, sys
p, gov, reg, dw = sys.argv[1:5]
d = json.load(open(p))
d["HiBAGovernance"] = gov
d["InitiatorRegistry"] = reg
if dw:
    d["DeviceWallets"] = dw
json.dump(d, open(p, "w"), indent=2)
EOF
fi

echo
echo "  HiBAGovernance    $GOV"
[ -n "$DW" ] && echo "  DeviceWallets     $DW"
echo "  InitiatorRegistry $REG"
if [ -n "$INITIATOR_REGISTRY" ]; then
    cat <<EOF

接下來（在新版 jar 之前）：由「舊」治理合約 $OLD_GOV 投票，把 InitiatorRegistry 交給新的治理合約：
  bash deploy/hiba_ctl.sh gov 173 raw $REG $(cast calldata "setGovernance(address)" "$GOV") "InitiatorRegistry 改由新治理合約管理"
  其他兩台 approve、任一台 execute；之後 cast call $REG "governance()(address)" 應為 $GOV
EOF
fi
cat <<EOF

再把位址填進 hiba-core/src/main/java/org/gslab/governance/GovernanceConfig.java
（DEFAULT_GOVERNANCE、DEFAULT_INITIATOR_REGISTRY），DeviceWallets 填進 deploy/hiba_dist/bind_wallets.sh 的 DEVICE_WALLETS，
然後部署新版 jar（節點自動更新後就用新的治理合約投票）。
EOF
