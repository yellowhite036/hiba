#!/bin/bash
# 在有 ERP 的節點安裝腳本執行服務。用法：bash install.sh   可以重複執行，不需要 sudo。
#   --files-only   只放程式，不登記到 HiBA、不自動啟動
# 需要先把 Playwright 放在 ~/erp_script/pkg、瀏覽器放在 ~/erp_script/browsers。
set -euo pipefail
cd "$(dirname "$0")"
D=~/erp_script STATE=~/.local/state
umask 077; mkdir -p "$D/systems" "$D/scripts" ~/.local/bin "$STATE"
install -m 600 replay.py script_run.py register.py "$D/"; install -m 600 scripts/*.json "$D/scripts/"; install -m 700 hiba-script ~/.local/bin/
for f in systems/*.json; do [ -e "$D/$f" ] || install -m 600 "$f" "$D/$f"; done   # 這台改過的設定不蓋掉
[ -d "$D/pkg/playwright" ] && [ -d "$D/browsers" ] || { echo "缺少 Playwright（$D/pkg、$D/browsers）"; exit 1; }
printf '#!/bin/bash\nPYTHONPATH="$HOME/erp_script/pkg" exec python3 "$HOME/erp_script/script_run.py" "$@"\n' > "$D/script_run"; chmod 700 "$D/script_run"
echo "程式在 $D"; [ "${1:-}" = --files-only ] && exit 0
{ crontab -l 2>/dev/null | grep -v '# erp_script$' || true; echo "* * * * * flock -n $STATE/script_run.lock $D/script_run >> $STATE/script_run.err 2>&1 # erp_script"; } | crontab -
pkill -u "$USER" -f "^python3 $D/script_run.py$" || true; sleep 0.5
setsid nohup flock -n "$STATE/script_run.lock" "$D/script_run" >> "$STATE/script_run.err" 2>&1 < /dev/null &
for _ in $(seq 20); do [ "$(curl -s -m 2 -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:8313/)" = 404 ] && break; sleep 0.5; done
[ "$(curl -s -m 2 -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:8313/)" = 404 ] || { echo "服務沒有啟動，看 $STATE/script_run.err"; exit 1; }
echo "服務執行中（127.0.0.1:8313）"; python3 "$D/register.py"
