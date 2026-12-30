#!/bin/bash
# 安裝「AI 自動找系統」。用法：bash install.sh   可以重複執行；不需要 sudo。
# 只要提問、不裝 AI 的裝置：bash install.sh --ask-only
set -euo pipefail
cd "$(dirname "$0")"
LIB=~/.local/lib/ai_erp AI=~/ai_erp BIN=~/.local/bin CONF=~/.config/opencode/opencode.json STATE=~/.local/state
say() { echo "  $*"; }
if [ "${1:-}" = --ask-only ]; then
    [ ! -d "$LIB/agent" ] || { echo "這台已經裝了完整版 AI，請用 bash install.sh"; exit 1; }
    umask 077; mkdir -p "$LIB" "$BIN" "$STATE"
    install -m 700 ai_ask.py hiba_link.py "$LIB/"; install -m 600 ai_ask_page.html "$LIB/"; install -m 700 hiba-ask "$BIN/"
    { crontab -l 2>/dev/null | grep -v '# ai_erp$' || true; echo "* * * * * flock -n $STATE/ai_ask.lock python3 $LIB/ai_ask.py >> $STATE/ai_ask.log 2>&1 # ai_erp"; } | crontab -
    pkill -u "$USER" -f "^python3 $LIB/ai_ask.py$" || true; sleep 0.5
    setsid nohup flock -n "$STATE/ai_ask.lock" python3 "$LIB/ai_ask.py" >> "$STATE/ai_ask.log" 2>&1 < /dev/null &
    sleep 1.5
    [ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:8312/)" = 200 ] || { echo "沒有啟動，看 $STATE/ai_ask.log"; exit 1; }
    echo "完成（只能提問）。網頁：http://127.0.0.1:8312"; exit 0
fi

for f in local_catalog.py hiba_mcp.py register.py AGENTS.md ai-erp ai_ask.py files_mcp.py doc_text.py find_files.py db_access.py lite_db.py data_mcp.py system_mcp.py data_hints.json set_model.py hiba_link.py ai_ask_page.html AGENTS_files.md AGENTS_local.md hiba-ask; do [ -f "$f" ] || { echo "缺少檔案 $f"; exit 1; }; done
command -v pdftotext >/dev/null || echo "注意：這台沒有 pdftotext，讀不了 PDF（sudo apt install poppler-utils）"
for c in python3 crontab flock curl; do command -v $c >/dev/null || { echo "缺少 $c"; exit 1; }; done
[ -f ~/HiBA/env.json ] || { echo "這台沒有 HiBA（找不到 ~/HiBA/env.json）"; exit 1; }

echo "1. 放好程式"
umask 077
mkdir -p "$LIB/agent" "$LIB/agent_local" "$AI" "$BIN" "$STATE" ~/.config/local_catalog ~/ai_files
install -m 700 local_catalog.py hiba_mcp.py register.py ai_ask.py files_mcp.py doc_text.py find_files.py db_access.py lite_db.py data_mcp.py system_mcp.py set_model.py hiba_link.py "$LIB/"
install -m 600 ai_ask_page.html data_hints.json "$LIB/"
install -m 700 ai-erp hiba-ask "$BIN/"
install -m 600 AGENTS_files.md "$LIB/agent/AGENTS.md"
cat AGENTS_files.md AGENTS_local.md > "$LIB/agent_local/AGENTS.md"
install -m 600 AGENTS.md "$AI/AGENTS.md"
python3 - "$AI/opencode.json" "$LIB/agent/opencode.json" "$LIB/agent_local/opencode.json" "$LIB" <<'P'
import json, sys
for path, use in ((sys.argv[1], {"hiba": []}), (sys.argv[2], {"files": [], "system": []}), (sys.argv[3], {"files": ["--auto"], "data": [], "system": []})):
    rules = [{"action": a, "resource": "*", "effect": e} for a, e in (("*", "deny"), *((n + "_*", "allow") for n in use))]
    json.dump({"$schema": "https://opencode.ai/config.json", "automations": False,
               "mcp": {"servers": {n: {"type": "local", "codemode": False, "command": ["python3", f"{sys.argv[4]}/{n}_mcp.py", *x]} for n, x in use.items()}}, "permissions": rules},
              open(path, "w"), ensure_ascii=False, indent=2)
P
say "完成"

echo "2. 自動啟動（每分鐘檢查一次，沒在跑就啟動；重開機後也會）"
line() { echo "* * * * * flock -n $STATE/$1.lock python3 $LIB/$1.py >> $STATE/$1.log 2>&1 # ai_erp"; }
{ crontab -l 2>/dev/null | grep -v '# ai_erp$' || true; line local_catalog; line ai_ask; } | crontab -
for p in local_catalog ai_ask hiba_mcp files_mcp data_mcp system_mcp; do pkill -u "$USER" -f "^python3 $LIB/$p.py( --auto)?$" || true; done   # 讓新版接手
sleep 0.5
for p in local_catalog ai_ask; do
    setsid nohup flock -n "$STATE/$p.lock" python3 "$LIB/$p.py" >> "$STATE/$p.log" 2>&1 < /dev/null &
done
for _ in $(seq 20); do curl -sf -m 10 -o /dev/null http://127.0.0.1:8311/catalog && break; sleep 0.5; done
curl -sf -m 10 -o /dev/null http://127.0.0.1:8311/catalog || { echo "盤點程式沒有啟動，看 $STATE/local_catalog.log"; exit 1; }
say "盤點程式執行中"
[ "$(curl -s -m 5 -o /dev/null -w '%{http_code}' http://127.0.0.1:8312/)" = 200 ] || { echo "AI 問答服務沒有啟動，看 $STATE/ai_ask.log"; exit 1; }
say "AI 問答服務執行中；網頁：http://127.0.0.1:8312 或執行 ai-erp web"

echo "3. 登記到 HiBA"
OUT=$(python3 "$LIB/register.py"); say "$OUT"
case "$OUT" in "已登記 "*) NEED=1 ;; *) NEED=0 ;; esac

echo "4. 檢查 AI"
if [ ! -x "$BIN/opencode" ] && ! command -v opencode >/dev/null; then say "✘ 還沒安裝 OpenCode"
elif [ ! -f "$CONF" ]; then say "✘ 還沒設定模型位址和金鑰（$CONF）"
else say "✔ OpenCode 和模型設定都在"; fi

echo; "$BIN/ai-erp" status
echo; echo "自動找到的檔案位置："; python3 "$LIB/find_files.py" | grep -v "^ " | sed "s/^/  /" || true
echo; echo "資料庫（AI 可以查的即時資料；授權用 ai-erp db grant 系統名稱）："; python3 "$LIB/db_access.py" list | sed "s/^/  /" || true
[ $NEED = 0 ] || [ "${AI_BEFORE_HIBA:-0}" = 1 ] || printf '\n還差一步：HiBA 要重啟才會讀到新登記，請執行\n  sudo systemctl restart hiba\n'
