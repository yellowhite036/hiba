#!/bin/bash
# 一次更改所有節點的 AI 模型和 API key。輸入一次，加密後由節點互相傳送，離線的節點上線後會自己補拿。
#
#   bash ~/hiba_dist/ai_key.sh           輸入網址、API key、模型，發布給所有裝了 AI 的節點
#   bash ~/hiba_dist/ai_key.sh status    看每台目前用的是哪一份（不會顯示金鑰）
#   bash ~/hiba_dist/ai_key.sh undo      取消最新的一份，節點換回之前的設定
#
# 其他選項：--only 名稱,名稱（只給這幾台）、--group 名稱（預設 default）
# 要有管理員私鑰（預設 /home/user/.hiba_admin.key，用 sudo 讀；放在 USB 時用 ADMIN_KEY_FILE=路徑 指定）。
# 可以在任何一台執行中的 HiBA 節點上執行。
set -uo pipefail
HIBA="${HIBA:-$HOME/HiBA}"
JAR="$HIBA/hiba-core-0.0.1.jar"
KEY="${ADMIN_KEY_FILE:-/home/user/.hiba_admin.key}"
case "${1:-publish}" in
    -h|--help) sed -n '2,11p' "$0"; exit 0 ;;
    status|publish|undo) ACT="${1:-publish}"; [ $# -gt 0 ] && shift ;;
    --*) ACT=publish ;;
    *) echo "不認得的動作：$1（用 --help 看說明）"; exit 1 ;;
esac
[ -f "$JAR" ] || { echo "  ✘ 找不到 $JAR"; exit 1; }
JAVA="$(command -v java || ls /usr/jvm/*/bin/java 2>/dev/null | head -1)"
[ -x "$JAVA" ] || { echo "  ✘ 找不到 java"; exit 1; }
# 在暫存資料夾執行，log 不會寫進 HiBA 目錄
TMP="$(mktemp -d)"
RUN=("$JAVA" -DLOG_LEVEL=OFF -DTPM_LOG_LEVEL=OFF -cp "$JAR" org.gslab.security.SettingTool "$ACT" --env "$HIBA/env.json")
if [ "$ACT" = status ]; then
    (cd "$TMP" && "${RUN[@]}" "$@"); RC=$?
    rm -rf "$TMP"
else
    [ -r "$KEY" ] && SUDO="" || SUDO=sudo
    (cd "$TMP" && $SUDO "${RUN[@]}" --key "$KEY" "$@"); RC=$?
    $SUDO rm -rf "$TMP"
fi
exit "$RC"
