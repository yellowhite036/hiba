#!/usr/bin/env bash
# 復原金鑰（離線管理員私鑰）的最後手段：對治理合約提出「復原提案」，或執行到期的復原提案。
#
# 復原提案不需要 Validator 贊成，但要等復原延遲（預設 7 天）後才能執行；
# 期間 Validator 過半數反對（gov <節點> reject <編號>）就作廢。
# 用在 Validator 過半數長期離線、一般提案無法通過的時候。
#
# 用法（在 Pi 上，要用 sudo 才讀得到私鑰）：
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash recovery_propose.sh propose <目標合約> <0x呼叫資料> "<說明>"
#   sudo env "PATH=$HOME/.foundry/bin:$PATH" bash recovery_propose.sh execute <編號>
# 選項（放在最前面）：
#   --gov <治理合約>         預設 0x9488A2aBe556C4cE76A210A61594DD7867c493B8
#   --rpc <URL>              預設 http://127.0.0.1:8545
#   --key <私鑰檔>           預設 /home/user/.hiba_admin.key
# 呼叫資料可以用 cast calldata 產生，例如：
#   cast calldata "resume(string)" <EK>
set -uo pipefail

GOV="0x9488A2aBe556C4cE76A210A61594DD7867c493B8"
RPC="http://127.0.0.1:8545"
KEY_FILE="/home/user/.hiba_admin.key"

fail() { echo "✘ $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --gov) GOV="$2"; shift 2 ;;
        --rpc) RPC="$2"; shift 2 ;;
        --key) KEY_FILE="$2"; shift 2 ;;
        -h|--help) sed -n '2,16p' "$0"; exit 0 ;;
        *) break ;;
    esac
done

command -v cast >/dev/null || fail "找不到 cast（用 sudo env \"PATH=\$HOME/.foundry/bin:\$PATH\" 執行）"
[ -r "$KEY_FILE" ] || fail "讀不到私鑰檔 $KEY_FILE（要用 sudo）"
KEY="$(tr -d ' \r\n' < "$KEY_FILE")"
ADDR="$(cast wallet address --private-key "$KEY" 2>/dev/null)" || fail "私鑰格式不對"
RK="$(cast call "$GOV" "recoveryKey()(address)" --rpc-url "$RPC")" || fail "讀不到治理合約 $GOV"
[ "$(echo "$RK" | tr A-F a-f)" = "$(echo "$ADDR" | tr A-F a-f)" ] \
    || fail "這把私鑰（$ADDR）不是治理合約的復原金鑰（$RK）"
TX=(--rpc-url "$RPC" --private-key "$KEY" --legacy --gas-price 0)

show() {
    local id="$1"
    local s
    mapfile -t s < <(cast call "$GOV" "getProposalState(uint256)(uint8,uint256,uint256,uint256,uint256,uint256,uint256,uint256)" \
        "$id" --rpc-url "$RPC" | awk '{print $1}')
    local names=(pending executed rejected expired stale)
    echo "  #$id ${names[${s[0]}]:-?}：反對 ${s[4]}（${s[2]} 票反對就作廢，共 ${s[1]} 位 Validator）"
    echo "  可執行時間 $(date -d "@${s[7]}" '+%m-%d %H:%M')，到期 $(date -d "@${s[6]}" '+%m-%d %H:%M')"
}

case "${1:-}" in
    propose)
        [ $# -eq 4 ] || fail "用法：propose <目標合約> <0x呼叫資料> \"<說明>\""
        target="$2"; data="$3"; desc="$4"
        [[ "$target" =~ ^0x[0-9a-fA-F]{40}$ ]] || fail "目標合約位址不對：$target"
        [[ "$data" =~ ^0x([0-9a-fA-F]{2})+$ ]] || fail "呼叫資料不對：$data"
        # 先模擬：以治理合約身分呼叫目標，執行時會失敗的就不送
        cast call "$target" "$data" --from "$GOV" --rpc-url "$RPC" >/dev/null 2>&1 \
            || echo "⚠ 以現在的鏈上狀態模擬，這個呼叫執行時會失敗（7 天後狀態可能不同，仍然送出）"
        cast send "$GOV" "proposeRecovery(address,bytes,string)" "$target" "$data" "$desc" "${TX[@]}" >/dev/null \
            || fail "送出失敗"
        id=$(( $(cast call "$GOV" "proposalCount()(uint256)" --rpc-url "$RPC") - 1 ))
        echo "✔ 復原提案 #$id 已送出（$desc）"
        show "$id"
        echo "  Validator 可以否決：bash deploy/hiba_ctl.sh gov <節點> reject $id"
        echo "  延遲過後執行：sudo env \"PATH=\$HOME/.foundry/bin:\$PATH\" bash $0 execute $id"
        ;;
    execute)
        [ $# -eq 2 ] || fail "用法：execute <編號>"
        cast send "$GOV" "execute(uint256)" "$2" "${TX[@]}" >/dev/null || fail "執行失敗（延遲還沒到、已被否決，或目標呼叫失敗）"
        echo "✔ 復原提案 #$2 已執行"
        show "$2"
        ;;
    *) sed -n '2,16p' "$0"; exit 1 ;;
esac
