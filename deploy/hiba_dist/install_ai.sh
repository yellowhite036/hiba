#!/bin/bash
# 安裝 AI 問答（讀這台的文件和資料庫，經 HiBA 讓其他節點提問）。install_node.sh 會自動呼叫；
# 已經裝好 HiBA 的節點也可以單獨執行：bash ~/hiba_dist/install_ai.sh
# 重跑是安全的。AI 和 HiBA 主程式分開執行，這裡失敗不影響 HiBA。
#
# 選項：
#   --ask-only        只裝提問網頁，不裝 AI
#   --opencode PATH   OpenCode 執行檔（預設依序找：本機已安裝、hiba_dist/ai/、Pi 的 ~/hiba_ai/）
#   --acct IP         accounting server IP（預設 192.168.1.62）
#   --pi-user USER    ssh 到 Pi 的帳號（預設 user）
#   --before-hiba     HiBA 還沒啟動（install_node.sh 用），不提示重啟
set -uo pipefail
ACCT="192.168.1.62"; PI_USER="user"; ASK_ONLY=0; OC_SRC=""; export AI_BEFORE_HIBA=0
while [ $# -gt 0 ]; do
    case "$1" in
        --ask-only) ASK_ONLY=1; shift ;;
        --opencode) OC_SRC="$2"; shift 2 ;;
        --acct) ACCT="$2"; shift 2 ;;
        --pi-user) PI_USER="$2"; shift 2 ;;
        --before-hiba) AI_BEFORE_HIBA=1; shift ;;
        -h|--help) sed -n '2,/^set /{/^set /!p}' "$0"; exit 0 ;;
        *) echo "不認得的選項: $1（用 --help 看說明）"; exit 1 ;;
    esac
done
AI="$(cd "$(dirname "$0")" && pwd)/ai"
OC_NAME="opencode-linux-x86_64"
CONF="$HOME/.config/opencode/opencode.json"
export PATH="$PATH:$HOME/.local/bin:/usr/local/bin"
ok()   { echo "  ✔ $*"; }
warn() { echo "  ⚠ $*"; }
fail() { echo "  ✘ $*"; exit 1; }

[ "$(id -u)" != 0 ] || fail "請用一般使用者執行，不要用 sudo"
[ -f "$AI/install.sh" ] || fail "找不到 $AI/install.sh，請重新抓整個 hiba_dist"
[ -f "$HOME/HiBA/env.json" ] || fail "找不到 ~/HiBA/env.json，請先裝 HiBA（AI 只支援預設目錄 ~/HiBA）"

NEED=""
command -v pdftotext >/dev/null || NEED="$NEED poppler-utils"
command -v crontab >/dev/null || NEED="$NEED cron"
if [ -n "$NEED" ]; then
    echo "  安裝:$NEED"
    sudo apt-get -o DPkg::Lock::Timeout=900 update -qq >/dev/null 2>&1
    # shellcheck disable=SC2086
    sudo DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=900 install -y -qq $NEED >/dev/null || warn "套件安裝失敗:$NEED（沒有 poppler-utils 就不能讀 PDF）"
fi

only() {  # 裝成只能提問；已經有完整版就保留
    if [ -d "$HOME/.local/lib/ai_erp/agent" ]; then warn "$1；保留現有的 AI"; exit 0; fi
    [ -z "$1" ] || warn "$1，先裝成「只能提問」"
    bash "$AI/install.sh" --ask-only | sed 's/^/  /' || fail "提問網頁安裝失敗"
    [ -z "$1" ] || echo "  補好之後再執行：bash $(dirname "$AI")/install_ai.sh"
    exit 0
}
[ "$ASK_ONLY" = 0 ] || only ""

if command -v opencode >/dev/null; then
    ok "OpenCode 已安裝（$(command -v opencode)）"
else
    [ "$(uname -m)" = x86_64 ] || only "目前沒有 $(uname -m) 用的 OpenCode"
    [ "$(df --output=avail -m "$HOME" | tail -1)" -ge 700 ] || only "磁碟空間不到 700 MB"
    mkdir -p "$HOME/.local/bin"
    TMP="$HOME/.local/bin/.opencode.new"
    trap 'rm -f "$TMP"' EXIT
    [ -n "$OC_SRC" ] || { [ -f "$AI/$OC_NAME" ] && OC_SRC="$AI/$OC_NAME"; }
    if [ -n "$OC_SRC" ]; then
        cp "$OC_SRC" "$TMP" || only "讀不到 $OC_SRC"
    else
        echo "  從 $ACCT 下載 OpenCode（約 260 MB，可能會問 $PI_USER 的登入密碼）"
        mkdir -p "$HOME/.ssh" && chmod 700 "$HOME/.ssh"
        scp -o ConnectTimeout=5 -o ControlMaster=auto -o "ControlPath=$HOME/.ssh/hiba-cm-%r@%h:%p" -o ControlPersist=20m \
            "$PI_USER@$ACCT:hiba_ai/$OC_NAME" "$TMP" || only "下載 OpenCode 失敗"
    fi
    WANT="$(cut -d' ' -f1 "$AI/opencode.sha256")"
    [ "$(sha256sum "$TMP" | cut -d' ' -f1)" = "$WANT" ] || { rm -f "$TMP"; only "OpenCode 的檢查碼不符，沒有安裝"; }
    chmod 755 "$TMP" && mv -f "$TMP" "$HOME/.local/bin/opencode"
    "$HOME/.local/bin/opencode" --version >/dev/null 2>&1 || { rm -f "$HOME/.local/bin/opencode"; only "OpenCode 在這台不能執行"; }
    ok "已安裝 OpenCode"
fi

if [ -f "$CONF" ]; then
    chmod 600 "$CONF" # 裡面有金鑰
    ok "模型已設定，沿用（要改：ai-erp model）"
elif [ -t 0 ]; then
    python3 "$AI/set_model.py" || only "還沒設定模型"
else
    only "還沒設定模型"
fi
python3 "$AI/set_model.py" --check | sed 's/^/  模型：/'

echo
bash "$AI/install.sh" | sed 's/^/  /' || fail "AI 安裝失敗"
