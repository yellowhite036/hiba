#!/bin/bash
# HiBA 單機操作：在一台電腦（Windows 的 Git Bash、或 Pi）對所有節點下指令、部署、測試。
# 全部走 SSH，不經過 HiBA 本身：HiBA 裡不提供「在別台執行指令」的服務（見 docs/TARGET_ARCHITECTURE.md）。
#
# 第一次使用：
#   1. 改 deploy/hiba_nodes.conf（每台的帳號、位址）
#   2. bash deploy/hiba_ctl.sh keys     把這台電腦的 SSH 公鑰裝到每台（每台輸入一次登入密碼）
#   3. bash deploy/hiba_ctl.sh check    確認每台都能不用密碼登入
#
# 指令（<節點> 可以是名稱、用逗號分隔的多台，或 all＝除了 pi 以外的所有節點）：
#   check                         每台能不能不用密碼登入、HiBA 是否在執行、jar 版本
#   keys                          把本機公鑰（沒有就產生）裝到每台的 ~/.ssh/authorized_keys
#   status                        節點狀態頁摘要（在線、角色、上層、版本），在 pi 上查
#   run  <節點> '<指令>'           在節點上執行
#   sudo <節點> '<指令>'           用 sudo 執行（會在終端機要求輸入該台的 sudo 密碼）
#   restart <節點>                 重啟 hiba.service
#   log  <節點> '<grep 字串>' [行數]  看 hiba.log 符合的訊息（附台灣時間），預設 10 行
#   task <節點> getFile <檔名>     在該節點本機送任務（8092 只接受本機）
#   task <節點> '<JSON>'           送任意任務
#   deploy [--tests 類別,類別] [--check 字串]... [--test-only]
#                                 打包本機原始碼 → 傳到 pi → 編譯與單元測試 → deploy_acct.sh → 等所有節點換版
#                                 --test-only：只做到編譯與單元測試（不用 sudo、不換版）
#   ai-key [status|undo] [選項]   一次更改所有節點的 AI 模型和 API key（在 pi 執行 hiba_dist/ai_key.sh，金鑰在終端機輸入）
#   wait [秒數]                    等所有在線節點換成 pi 上的新版（預設最多 600 秒）
#   admin <節點|EK|all> <操作> [key=value...]
#                                 透過 HiBA 管理服務下指令（不用 SSH，NAT 後面的節點也送得到）。
#                                 在操作者節點（預設 173，環境變數 HIBA_ADMIN_NODE）本機呼叫 /admin，由它的 TPM 簽章。
#                                 操作：status、log grep=<正規表示式> [lines=20]、getfile fileName=<檔名>、restart
#                                 （all 只能用 status、log）；wait=<秒> 改等待時間
#   gov <節點|all> [list]          治理合約：提案、投票狀況、這台能不能投票、目前的發起者角色
#   gov <節點|all> approve|reject|execute <編號>
#                                 用該節點自己的設備錢包投票（每台一票；all＝每台各投一次）
#   gov <節點> grant|revoke <EK|節點|all> <服務|*> [說明]
#                                 提案：讓某台設備可以（不再可以）發起某個服務；提案者自動算一票贊成。
#                                 all＝所有鏈上登記、未撤銷的 TPM 設備（之後註冊的新設備也自動適用）
#   gov <節點> suspend|resume <EK|節點> [說明]        提案暫停／恢復某台的 Validator 資格
#   gov <節點> domain <EK|節點> <網域> [說明]          提案把某台 Validator 移到另一個網域
#   gov <節點> default-domain <網域> [說明]            提案改預設網域
#   gov <節點> rep <EK|節點> on|off [說明]             提案標記／取消代表
#   gov <節點> rep-above <N> [說明]                    提案設定代表制門檻（0＝永遠平等制）
#   gov <節點> rebind <EK|節點> <新錢包> [說明]        提案改綁某台的投票錢包（DeviceWallets）
#   gov <節點> unbind <EK|節點> [說明]                 提案解除某台的投票錢包
#   gov <節點> raw <合約位址> <0x呼叫資料> [說明]       任意呼叫（例如把 InitiatorRegistry 交給新治理合約）
#   gov <節點> level <服務>=<等級>[,<服務>=<等級>…] [說明]   提案改服務的風險等級（ServicePolicy，等級 0～3）
#   gov <節點> unlist <服務> [說明]                    提案移除服務登記（之後當作 L3）
#   gov <節點> rule <等級> <分子>/<分母> <核准人數> [說明]   提案改等級門檻：需要 floor(n×分子/分母)+1 個簽章
#   gov <節點> review-timeout <秒> [說明]              提案改人工核准期限
#                                 Validator 名單的提案要等 ValidatorRegistry 交給治理合約之後才能執行；
#                                 提案前節點會先模擬，執行時會失敗的提案直接回報原因、不送出
#   gov-ui <節點> [本機埠]          用網頁提案、投票：開一條 SSH 通道到該節點的 8092（預設本機埠 18092），
#                                 瀏覽器開 http://localhost:<埠>/gov；按 Ctrl+C 關閉通道。
#                                 不經通道直接開 http://<節點IP>:8092/gov 只能看、不能投票
#   files-ui <節點> [本機埠]        用網頁讀檔：開一條 SSH 通道到該節點的 8092（預設本機埠 18094），
#                                 瀏覽器開 http://localhost:<埠>/files，由該節點發起 getFile、看驗證結果和讀檔紀錄；
#                                 按 Ctrl+C 關閉通道。直接開 http://<節點IP>:8092/files 只能看紀錄、不能讀檔
#   erp-ui [節點] [本機埠]          模擬 ERP 網頁（預設 205、本機埠 18190）：把 deploy/erp_sim 的程式送到該節點
#                                 ~/erp_sim、在那裡啟動網頁服務（只聽 127.0.0.1:8190），開 SSH 通道，
#                                 瀏覽器開 http://localhost:<埠>/；按 Ctrl+C 關閉通道並停止服務
#   erp-lan [節點] [start|stop|status]  模擬 ERP 網頁改成區網直接開（預設 205、start）：在背景執行、聽所有網卡的 8190，
#                                 瀏覽器開 http://<節點IP>:8190/；關掉視窗也繼續跑，erp-lan <節點> stop 才停（節點重開機後要再 start）。
#                                 區網內任何人都能看資料、觸發讀取（以該節點的身分送 getFile）
#   factory [節點|all|a,b] [start|stop|status|reset]   模擬工廠系統（和 HiBA 無關），一台一套、都用 8300 埠：
#                                 141 ERP、205 WMS 倉儲、173 QMS 品質（辦公網路，瀏覽器直接開 http://<IP>:8300/）
#                                 11 MES 製造執行、12 SCADA 機台監控（廠區網路，這台連不到，用 factory ui）
#                                 程式在 deploy/erp_system、deploy/factory，背景執行，資料庫在節點的 ~/erp、~/factory；
#                                 reset＝舊資料庫改名備份後用 seed 重建。節點重開機後要再 start
#   factory ui <節點> [本機埠]       開 SSH 通道看該節點的系統（預設本機埠 18300＋節點號末兩碼，例：11 → 18311）
#   erp [節點] [動作]               同 factory（預設 141 start）
#   overview [節點] [start|stop|status]   工廠資料總覽（預設 205、start）：把 deploy/factory_view 送到 ~/factory_view，
#                                 背景執行、聽 8310；每 60 秒經 HiBA getData 讀五套系統，串起訂單 → 工單 → 檢驗 → 揀貨 → 出貨，
#                                 標出跨系統對不上的地方。瀏覽器開 http://<節點IP>:8310/；讀取紀錄在 ~/factory_view/overview_audit.log
#   datasource [節點|all|a,b] [show|set|remove] [設定目錄]
#                                 getData 的資料來源設定（節點 env.json 的 DataSources，預設 show）。
#                                 set＝把 <設定目錄>/<系統名稱>.json（來源設定：type、url、queries）寫成該台的來源，
#                                 預設目錄 deploy/factory/datasources（模擬工廠的具名查詢）；先備份成 env.json.bak.<時間>。
#                                 HiBA 啟動時才讀，要等下次換版或重啟才生效
#   data <節點> <來源> <查詢> [名稱=值...] [--raw]
#                                 在該節點透過 HiBA 執行某個來源的具名查詢（getData），
#                                 例：data 205 scada machines、data 205 erp order orderId=SO-202612-025；--raw 印出完整 JSON
#
# 例：
#   bash deploy/hiba_ctl.sh run all 'uptime'
#   bash deploy/hiba_ctl.sh log 173 'Rejected task request' 3
#   bash deploy/hiba_ctl.sh task 173 getFile wallet_test.txt
#   bash deploy/hiba_ctl.sh deploy --check 'tasks are accepted from this machine only'
#   bash deploy/hiba_ctl.sh admin all status
#   bash deploy/hiba_ctl.sh admin all log 'grep=Rejected|expected EK' lines=3
#   bash deploy/hiba_ctl.sh admin 12 getfile fileName=wallet_test.txt
#   bash deploy/hiba_ctl.sh admin 205 restart
#   bash deploy/hiba_ctl.sh gov 173 grant 205 getFile
#   bash deploy/hiba_ctl.sh gov 173 grant all getFile
#   bash deploy/hiba_ctl.sh gov 141,11 approve 0
#   bash deploy/hiba_ctl.sh gov 173 suspend 12 "12 硬碟故障，暫停"
#   bash deploy/hiba_ctl.sh gov-ui 141
#   bash deploy/hiba_ctl.sh erp-ui
#   bash deploy/hiba_ctl.sh erp-lan 205 start
#   bash deploy/hiba_ctl.sh factory all start
#   bash deploy/hiba_ctl.sh factory ui 12
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/.." && pwd)"
CONF="${HIBA_NODES:-$SCRIPT_DIR/hiba_nodes.conf}"
DEFAULT_TESTS="HttpTaskSourceTest,AuthorizationServiceTest,CrossSiteTest,FileTransferSecurityTest,ChannelTlsTest,NodeIdentityBindingTest,RequestManagerHeldFinishTest"
SSH_OPTS=(-o ConnectTimeout=8 -o ServerAliveInterval=15 -o StrictHostKeyChecking=accept-new)

die() { echo "✘ $*" >&2; exit 1; }
hdr() { printf '\n\033[1m== %s ==\033[0m\n' "$*"; }

[ -f "$CONF" ] || die "找不到節點清單 $CONF"

# ---------------------------------------------------------------------------
# 節點清單
declare -A N_TARGET N_PORT N_JUMP
ORDER=()
while read -r name target port jump _; do
    [[ -z "${name:-}" || "$name" == \#* ]] && continue
    N_TARGET[$name]="$target"
    N_PORT[$name]="${port:-22}"
    N_JUMP[$name]="${jump:-}"
    ORDER+=("$name")
done < "$CONF"
[ -n "${N_TARGET[pi]:-}" ] || die "$CONF 裡沒有 pi"

resolve() {  # 節點參數 → 名稱清單
    local arg="$1" n out=()
    if [ "$arg" = all ]; then
        for n in "${ORDER[@]}"; do [ "$n" != pi ] && out+=("$n"); done
    else
        IFS=',' read -ra out <<< "$arg"
        for n in "${out[@]}"; do [ -n "${N_TARGET[$n]:-}" ] || die "清單裡沒有節點「$n」（$CONF）"; done
    fi
    printf '%s\n' "${out[@]}"
}

ssh_args() {  # 名稱 → ssh 參數
    local n="$1"
    local a=("${SSH_OPTS[@]}" -p "${N_PORT[$n]}")  # 要分開寫：同一個 local 裡 $n 還沒設定
    [ -n "${N_JUMP[$n]}" ] && a+=(-J "${N_JUMP[$n]}")
    printf '%s\n' "${a[@]}" "${N_TARGET[$n]}"
}

on() {  # on <名稱> [ssh 選項...] -- <遠端指令...>；stdin 照傳
    local n="$1"; shift
    local extra=()
    while [ $# -gt 0 ] && [ "$1" != -- ]; do extra+=("$1"); shift; done
    [ "${1:-}" = -- ] && shift
    local a; mapfile -t a < <(ssh_args "$n")
    ssh "${extra[@]}" "${a[@]}" "$@"
}

for_nodes() {  # for_nodes <節點參數> <函式>：逐台執行，標出台名
    local n rc=0 list
    mapfile -t list < <(resolve "$1") || exit 1
    [ ${#list[@]} -gt 0 ] || exit 1
    for n in "${list[@]}"; do
        hdr "$n (${N_TARGET[$n]})"
        "$2" "$n" || rc=1
    done
    return $rc
}

# ---------------------------------------------------------------------------
cmd_check() {
    local n
    printf '%-6s %-24s %-8s %-9s %s\n' 名稱 位址 登入 HiBA jar
    for n in "${ORDER[@]}"; do
        local out
        out="$(on "$n" -o BatchMode=yes -- \
            'printf "%s %s" "$(systemctl is-active hiba.service 2>/dev/null || echo -)" "$(md5sum ~/HiBA/hiba-core-0.0.1.jar 2>/dev/null | cut -c1-8)"' \
            2>/dev/null)"
        if [ $? -eq 0 ]; then
            read -r state md5 <<< "$out"
            printf '%-6s %-24s %-8s %-9s %s\n' "$n" "${N_TARGET[$n]}" "✔" "${state:--}" "${md5:--}"
        else
            printf '%-6s %-24s %-8s\n' "$n" "${N_TARGET[$n]}" "✘ 連不上或要密碼（先跑 keys）"
        fi
    done
}

cmd_keys() {
    local key="$HOME/.ssh/id_ed25519"
    if [ ! -f "$key.pub" ]; then
        echo "本機還沒有 SSH 金鑰，建立 $key（建議設一個金鑰密碼）"
        mkdir -p "$HOME/.ssh" && ssh-keygen -t ed25519 -f "$key" || die "ssh-keygen 失敗"
    fi
    local pub n
    pub="$(cat "$key.pub")"
    for n in "${ORDER[@]}"; do
        hdr "$n (${N_TARGET[$n]})"
        if on "$n" -o BatchMode=yes -- true </dev/null 2>/dev/null; then
            echo "  ✔ 已經可以不用密碼登入"
            continue
        fi
        echo "  請輸入 ${N_TARGET[$n]} 的登入密碼："
        printf '%s\n' "$pub" | on "$n" -- \
            'umask 077; mkdir -p ~/.ssh && k="$(cat)" && (grep -qxF "$k" ~/.ssh/authorized_keys 2>/dev/null || printf "%s\n" "$k" >> ~/.ssh/authorized_keys) && echo "  ✔ 已安裝公鑰"' \
            || echo "  ✘ 安裝失敗"
    done
    echo; echo "完成後執行：bash $0 check"
}

cmd_status() {
    on pi -- python3 - <<'EOF'
import json, time, urllib.request
def get(p):
    return urllib.request.urlopen("http://localhost:8092" + p, timeout=5).read().decode()
dist = get("/dist/hiba-core-0.0.1.jar.md5").strip()[:8]
d = json.loads(get("/api/nodes"))
now = d.get("generatedAt", time.time() * 1000)
print("pi 提供的 jar：" + dist)
print("%-14s %-17s %-8s %-7s %-14s %-9s %s" % ("名稱", "IP", "狀態", "角色", "上層", "jar", "最後回報"))
for n in d["nodes"]:
    v = (n.get("version") or {}).get("md5", "")[:8]
    mark = "" if not v or v == dist else "  <- 舊版"
    print("%-14s %-17s %-8s %-7s %-14s %-9s %ds 前%s" % (
        n["name"], n["ip"], n["status"], n["role"], n["broker"] or "-", v or "?",
        (now - n["lastSeen"]) / 1000, mark))
EOF
}

cmd_run() {
    [ $# -ge 2 ] || die "用法：run <節點> '<指令>'"
    local cmd="$2"
    _run() { on "$1" -- "$cmd"; }
    for_nodes "$1" _run
}

cmd_sudo() {
    [ $# -ge 2 ] || die "用法：sudo <節點> '<指令>'"
    local cmd="$2"
    _sudo() { on "$1" -t -- "sudo bash -c $(printf %q "$cmd")"; }
    for_nodes "$1" _sudo
}

cmd_restart() {
    [ $# -ge 1 ] || die "用法：restart <節點>"
    _restart() { on "$1" -t -- 'sudo systemctl restart hiba.service && systemctl is-active hiba.service'; }
    for_nodes "$1" _restart
}

cmd_log() {
    [ $# -ge 2 ] || die "用法：log <節點> '<grep 字串>' [行數]"
    local pat="$2" lines="${3:-10}"
    _log() {
        # ssh 把參數接成一行字串交給遠端 shell：有空格的字串要先加引號
        on "$1" -- bash -s -- "$(printf %q "$pat")" "$(printf %q "$lines")" <<'EOF'
grep -a -E -- "$1" ~/HiBA/logs/hiba.log | tail -n "$2" \
  | grep -o '"epochSecond":[0-9]*\|"message":"[^"]*"' | paste - - \
  | while read -r e m; do echo "$(date -d "@${e#*:}" +%m-%d\ %T) $m"; done
EOF
    }
    for_nodes "$1" _log
}

cmd_task() {
    [ $# -ge 2 ] || die "用法：task <節點> getFile <檔名>  或  task <節點> '<JSON>'"
    local json
    if [ "$2" = getFile ]; then
        [ $# -ge 3 ] || die "用法：task <節點> getFile <檔名>"
        json="{\"serviceName\":\"getFile\",\"requestName\":\"getFile\",\"fileName\":\"$3\"}"
    else
        json="$2"
    fi
    _task() {
        printf '%s' "$json" | on "$1" -- \
            'curl -s -m 120 -X POST http://localhost:8092/ -H "Content-Type: application/json" --data-binary @-'
        echo
    }
    for_nodes "$1" _task
}

cmd_wait() {
    local limit="${1:-600}"
    echo "等所有在線節點換成 pi 上的新版（最多 ${limit} 秒）…"
    on pi -- python3 - "$limit" <<'EOF'
import json, sys, time, urllib.request
limit = int(sys.argv[1]); end = time.time() + limit
def get(p):
    return urllib.request.urlopen("http://localhost:8092" + p, timeout=5).read().decode()
last = ""
while True:
    try:
        dist = get("/dist/hiba-core-0.0.1.jar.md5").strip()[:8]
        nodes = json.loads(get("/api/nodes"))["nodes"]
        online = [n for n in nodes if n["status"] == "online"]
        old = [n["name"] for n in online if (n.get("version") or {}).get("md5", "")[:8] != dist]
        line = "新版 %s：在線 %d 台，還沒換的：%s" % (dist, len(online), ", ".join(old) or "無")
        if line != last:
            print(time.strftime("%H:%M:%S"), line, flush=True); last = line
        if online and not old:
            print("✔ 全部換版完成"); sys.exit(0)
    except Exception as e:
        print(time.strftime("%H:%M:%S"), "查詢失敗：", e, flush=True)
    if time.time() > end:
        print("✘ 逾時"); sys.exit(1)
    time.sleep(15)
EOF
}

cmd_deploy() {
    local tests="$DEFAULT_TESTS" checks=() test_only=0
    while [ $# -gt 0 ]; do
        case "$1" in
            --tests) tests="$2"; shift 2 ;;
            --check) checks+=("$2"); shift 2 ;;
            --test-only) test_only=1; shift ;;
            *) die "不認得的選項：$1" ;;
        esac
    done
    local tgz="${TMPDIR:-/tmp}/hiba_dev_src.tar.gz"
    hdr "1. 打包 $REPO"
    tar --exclude=hiba/.git --exclude='hiba/*/target' --exclude=hiba/output \
        -czf "$tgz" -C "$(dirname "$REPO")" "$(basename "$REPO")" || die "打包失敗"
    echo "  $(du -h "$tgz" | cut -f1)，md5 $(md5sum "$tgz" | cut -c1-8)"
    local s
    for s in "${checks[@]}"; do
        # 關掉 pipefail：grep -q 找到就結束，tar 收到 SIGPIPE 會回傳失敗
        (set +o pipefail; tar -xzOf "$tgz" --wildcards '*.java' '*.sh' '*.json' 2>/dev/null | grep -qF -- "$s") \
            || die "壓縮檔裡找不到「$s」（原始碼不是最新的？）"
        echo "  ✔ 有包含「$s」"
    done

    hdr "2. 傳到 pi"
    local a; mapfile -t a < <(ssh_args pi)
    local tgt="${a[-1]}"; unset 'a[-1]'
    scp -P "${N_PORT[pi]}" "${SSH_OPTS[@]}" ${N_JUMP[pi]:+-J "${N_JUMP[pi]}"} "$tgz" "$tgt:~/hiba_dev_src.tar.gz" \
        || die "scp 失敗"

    hdr "3. pi：編譯、單元測試（$tests）"
    on pi -- bash -l -s -- "$tests" <<'EOF' || die "pi 上編譯或單元測試失敗（看上面的輸出）"
set -e
cd ~/build/hiba-dev && rm -rf hiba && tar -xzf ~/hiba_dev_src.tar.gz
cd hiba && mvn -q -pl hiba-core -am test -Dtest="$1" -Dsurefire.failIfNoSpecifiedTests=false
echo "✔ 單元測試通過"
EOF
    if [ "$test_only" = 1 ]; then
        echo "（--test-only：不部署、不換版）"
        return 0
    fi

    # deploy_acct.sh 要 sudo：用 -t 配終端機，才能在這個視窗輸入 pi 的 sudo 密碼
    hdr "4. pi：部署（會要求輸入 pi 的 sudo 密碼）"
    on pi -t -- 'bash -lc "cd ~/build/hiba-dev && bash hiba/deploy/deploy_acct.sh"' || die "pi 上部署失敗（看上面的輸出）"

    hdr "5. 等節點自動更新"
    cmd_wait 600 && return 0
    # 沒換版的常見原因：發版簽章驗證不通過（enforce 會拒絕）、新版啟動失敗被換回舊版
    _autoupdate_tail() { on "$1" -- 'tail -n 3 ~/HiBA/logs/autoupdate.log 2>/dev/null'; }
    hdr "各節點 autoupdate.log 最後 3 行"
    for_nodes all _autoupdate_tail
    return 1
}

cmd_ai_key() {
    local q="" a
    for a in "$@"; do q+=" $(printf %q "$a")"; done
    on pi -t -- "bash -l ~/hiba_dist/ai_key.sh$q"
}

cmd_admin() {
    [ $# -ge 2 ] || die "用法：admin <節點|EK|all> <status|log|getfile|restart> [key=value...]"
    local target="$1" op="$2"; shift 2
    local ek
    if [ "$target" = all ]; then
        ek='*'
    elif [[ "$target" =~ ^[0-9A-Fa-f]{16,}$ ]]; then
        ek="$target"
    else
        # 節點名稱 → EK：查 pi 的狀態頁（只用來找目標；指令本身由操作者簽章、綁定這個 EK）
        ek="$(on pi -- python3 - "$target" <<'EOF'
import json, sys, urllib.request
want = sys.argv[1]
nodes = json.loads(urllib.request.urlopen("http://localhost:8092/api/nodes", timeout=5).read().decode())["nodes"]
for n in nodes:
    if n.get("name") in (want, "NewNode-" + want) and n.get("ek"):
        print(n["ek"]); break
EOF
)"
        [ -n "$ek" ] || die "在 pi 的狀態頁找不到節點「$target」的 EK"
    fi
    local admin="${HIBA_ADMIN_NODE:-173}"
    [ -n "${N_TARGET[$admin]:-}" ] || die "清單裡沒有操作者節點「$admin」"
    hdr "$op → ${target}（經 $admin 的管理服務）"
    local quoted=() a
    for a in "$ek" "$op" "$@"; do quoted+=("$(printf %q "$a")"); done
    on "$admin" -- python3 - "${quoted[@]}" <<'EOF'
import json, sys, urllib.request, urllib.error
target, op, rest = sys.argv[1], sys.argv[2], sys.argv[3:]
args, wait = {}, None
for kv in rest:
    k, _, v = kv.partition("=")
    if k == "wait":
        wait = int(v)
    else:
        args[k] = v
body = {"target": target, "op": op, "args": args}
if wait:
    body["waitSec"] = wait
req = urllib.request.Request("http://localhost:8092/admin", data=json.dumps(body).encode(),
                             headers={"Content-Type": "application/json"})
try:
    res = json.loads(urllib.request.urlopen(req, timeout=(wait or 60) + 30).read().decode())
except urllib.error.HTTPError as e:
    print("✘", e.code, e.read().decode()); sys.exit(1)
if "error" in res:
    print("✘", res["error"]); sys.exit(1)
fail = 0
for r in sorted(res.get("results", []), key=lambda r: r.get("node", "")):
    mark = "✔" if r.get("ok") else "✘"
    fail += 0 if r.get("ok") else 1
    out = (r.get("output") or "").rstrip()
    print("%s %-12s %s" % (mark, r.get("node"), out if "\n" not in out and len(out) < 160 else ""))
    if out and ("\n" in out or len(out) >= 160):
        for line in out.splitlines():
            print("    " + line)
    if r.get("error"):
        print("    error: " + r["error"])
for n in res.get("notes", []):
    print("  ! " + n)
print("（%d 台回覆，%d 台失敗）" % (len(res.get("results", [])), fail))
sys.exit(1 if fail else 0)
EOF
}

# ---------------------------------------------------------------------------
# 治理合約（HiBAGovernance）：提案、投票都用「那台節點自己的設備錢包」，在那台本機呼叫 /api/gov
PYBIN=""
pybin() {
    [ -n "$PYBIN" ] && { echo "$PYBIN"; return; }
    if python3 -c 1 >/dev/null 2>&1; then PYBIN=python3; else PYBIN=python; fi
    echo "$PYBIN"
}

gov_fmt() {  # stdin：/api/gov 的 JSON
    PYTHONIOENCODING=utf-8 "$(pybin)" -c '
import json, sys, time
raw = sys.stdin.read()
try:
    d = json.loads(raw)
except Exception:
    print(raw.strip() or "(沒有回應)"); sys.exit(1)
if "error" in d:
    print("✘", d["error"]); sys.exit(1)
def t(ms): return time.strftime("%m-%d %H:%M", time.localtime(ms / 1000)) if ms else "-"
def prop(p):
    tag = "復原" if p.get("recovery") else "一般"
    mine = {"approve": "我：贊成", "reject": "我：反對", "none": "我：未投"}.get(p.get("myVote"), "")
    print("  #%-3s %-8s %s 贊成 %s/%s 反對 %s（%s 位 Validator）%s %s" % (p["id"], p["status"], tag,
          p["approvals"], p["required"], p["rejections"], p["voters"], mine, "→ 可以執行" if p.get("canExecute") else ""))
    print("       %s" % p["action"])
    if p.get("description") and p["description"] != p["action"]:
        print("       說明：%s" % p["description"])
    extra = "，可執行時間 " + t(p["executableAt"]) if p.get("recovery") else ""
    print("       提案 %s，到期 %s%s，提案者 %s" % (t(p["createdAt"]), t(p["expiresAt"]), extra, (p.get("proposerEk") or "復原金鑰")[:8]))
if "proposals" in d:
    print("錢包 %s，%s" % (d["wallet"], "可以投票（EK " + d["voterEk"][:8] + "…）" if d.get("canVote") else "不能投票（錢包沒綁定，或不是有效的 Validator）"))
    print("提案期限 %d 天，復原延遲 %d 天，提案共 %d 個" % (d["proposalLifetimeSec"] // 86400, d["recoveryDelaySec"] // 86400, d["proposalCount"]))
    if d.get("validatorRegistry") or d.get("deviceWallets"):
        print("治理合約 %s，Validator 名單 %s，投票錢包 %s" % (d["governance"][:10], (d.get("validatorRegistry") or "?")[:10], (d.get("deviceWallets") or "?")[:10]))
    for p in d["proposals"]:
        prop(p)
    if "initiators" in d:
        print("發起者角色：" + ("、".join("%s:%s" % ("所有 TPM 設備" if g["ek"] == "*" else g["ek"][:8] + "…", g["service"]) for g in d["initiators"]) or "（還沒有）"))
elif "proposal" in d:
    print("✔ %s #%s（tx %s）" % (d.get("action", "propose"), d["proposalId"], d["tx"][:12]))
    prop(d["proposal"])
elif "tx" in d:
    print("✔ #%s tx %s" % (d.get("proposalId"), d["tx"]))
else:
    prop(d)
'
}

gov_body() {  # gov_body key value ...（representative 轉成 true/false、n 轉成整數）→ JSON
    "$(pybin)" -c '
import json, sys
a = sys.argv[1:]
d = {}
for k, v in zip(a[0::2], a[1::2]):
    if k == "representative":
        if v not in ("on", "off", "true", "false"):
            sys.exit("rep 要用 on 或 off")
        v = v in ("on", "true")
    elif k in ("n", "level", "num", "den", "reviewers", "seconds"):
        if not v.isdigit():
            sys.exit(f"{k} 要是非負整數：{v}")
        v = int(v)
    elif k == "services":
        out = {}
        for pair in v.split(","):
            name, sep, lv = pair.partition("=")
            if not sep or not name.strip() or not lv.strip().isdigit():
                sys.exit(f"要寫成 服務=等級（例如 getFile=1），不是「{pair}」")
            out[name.strip()] = int(lv)
        v = out
    d[k] = v
print(json.dumps(d))' "$@"
}

gov_ek() {  # EK 或節點名稱（173、NewNode-173）→ EK（從 pi 的 /api/nodes 查）
    local a="$1"
    if [ "$a" = all ] || [ "$a" = '*' ]; then echo '*'; return; fi  # 所有鏈上登記的 TPM 設備
    if [[ "$a" =~ ^[0-9A-Fa-f]{16,}$ ]]; then echo "${a^^}"; return; fi
    on pi -- curl -s -m 10 http://localhost:8092/api/nodes | "$(pybin)" -c '
import json, sys
want = sys.argv[1]
for n in json.load(sys.stdin)["nodes"]:
    if n["name"] == want or n["name"].endswith("-" + want):
        print(n["ek"]); sys.exit(0)
sys.exit(1)' "$a" || die "找不到節點「$a」的 EK（pi 的 /api/nodes）"
}

cmd_gov() {
    [ $# -ge 1 ] || die "用法：gov <節點|all> [list | approve|reject|execute <編號> | grant|revoke|suspend|resume|domain|default-domain|rep|rep-above|rebind|unbind|level|unlist|rule|review-timeout|raw …]（見檔頭說明）"
    local nodes="$1" op="${2:-list}" path method=GET body=""
    case "$op" in
        list) path=/api/gov ;;
        approve|reject|execute)
            [[ "${3:-}" =~ ^[0-9]+$ ]] || die "用法：gov <節點> $op <提案編號>"
            path="/api/gov/$3/$op"; method=POST ;;
        grant|revoke)
            [ $# -ge 4 ] || die "用法：gov <節點> $op <EK|節點|all> <服務|*> [說明]"
            [ "$nodes" != all ] && [[ "$nodes" != *,* ]] || die "提案一次只從一台送出"
            local ek; ek="$(gov_ek "$3")" || exit 1
            local action=grantInitiator; [ "$op" = revoke ] && action=revokeInitiator
            body="$("$(pybin)" -c 'import json,sys; print(json.dumps({"action":sys.argv[1],"ek":sys.argv[2],"service":sys.argv[3],"description":sys.argv[4]}))' \
                "$action" "$ek" "$4" "${5:-}")"
            path=/api/gov/propose; method=POST ;;
        suspend|resume|unbind)
            [ $# -ge 3 ] || die "用法：gov <節點> $op <EK|節點> [說明]"
            local ek; ek="$(gov_ek "$3")" || exit 1
            [ "$ek" != '*' ] || die "$op 要指定一台設備"
            local action
            case "$op" in suspend) action=suspendValidator ;; resume) action=resumeValidator ;; *) action=unbindWallet ;; esac
            body="$(gov_body action "$action" ek "$ek" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        domain|rep|rebind)
            [ $# -ge 4 ] || die "用法：gov <節點> $op <EK|節點> <$( [ "$op" = domain ] && echo 網域 || { [ "$op" = rep ] && echo on/off || echo 新錢包; })> [說明]"
            local ek; ek="$(gov_ek "$3")" || exit 1
            [ "$ek" != '*' ] || die "$op 要指定一台設備"
            case "$op" in
                domain) body="$(gov_body action setValidatorDomain ek "$ek" domain "$4" description "${5:-}")" ;;
                rep) body="$(gov_body action setRepresentative ek "$ek" representative "$4" description "${5:-}")" ;;
                rebind) body="$(gov_body action rebindWallet ek "$ek" wallet "$4" description "${5:-}")" ;;
            esac || exit 1
            path=/api/gov/propose; method=POST ;;
        default-domain)
            [ $# -ge 3 ] || die "用法：gov <節點> default-domain <網域> [說明]"
            body="$(gov_body action setDefaultDomain domain "$3" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        rep-above)
            [ $# -ge 3 ] || die "用法：gov <節點> rep-above <N> [說明]"
            body="$(gov_body action setRepresentativeAbove n "$3" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        level)
            [ $# -ge 3 ] || die "用法：gov <節點> level <服務>=<等級>[,<服務>=<等級>…] [說明]"
            body="$(gov_body action setServiceLevel services "$3" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        unlist)
            [ $# -ge 3 ] || die "用法：gov <節點> unlist <服務> [說明]"
            body="$(gov_body action removeService service "$3" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        rule)
            [ $# -ge 5 ] && [[ "$4" =~ ^[0-9]+/[0-9]+$ ]] || die "用法：gov <節點> rule <等級> <分子>/<分母> <核准人數> [說明]（例如 rule 2 2/3 0）"
            body="$(gov_body action setLevelRule level "$3" num "${4%/*}" den "${4#*/}" reviewers "$5" description "${6:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        review-timeout)
            [ $# -ge 3 ] || die "用法：gov <節點> review-timeout <秒> [說明]"
            body="$(gov_body action setReviewTimeout seconds "$3" description "${4:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        raw)
            [ $# -ge 4 ] || die "用法：gov <節點> raw <合約位址> <0x呼叫資料> [說明]"
            body="$(gov_body target "$3" data "$4" description "${5:-}")" || exit 1
            path=/api/gov/propose; method=POST ;;
        [0-9]*) path="/api/gov/$op" ;;
        *) die "不認得的操作：$op" ;;
    esac
    if [ "$path" = /api/gov/propose ]; then
        [ "$nodes" != all ] && [[ "$nodes" != *,* ]] || die "提案一次只從一台送出"
    fi
    _gov() {
        printf '%s' "$body" | on "$1" -- \
            "curl -s -m 120 -X $method http://localhost:8092$path -H 'Content-Type: application/json' -H 'X-HiBA-Gov: 1' --data-binary @-" | gov_fmt
    }
    for_nodes "$nodes" _gov
}

cmd_files_ui() {  # files-ui <節點> [本機埠]：SSH 通道 → 這台的 /files 網頁可以讀檔（節點只接受本機送的任務）
    [ $# -ge 1 ] || die "用法：files-ui <節點> [本機埠]"
    local n="$1" port="${2:-18094}"
    [ -n "${N_TARGET[$n]:-}" ] && [ "$n" != pi ] || die "清單裡沒有節點「$n」（$CONF）"
    [[ "$port" =~ ^[0-9]+$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ] || die "本機埠要是 1024–65535"
    local url="http://localhost:$port/files"
    echo "開啟 SSH 通道：本機 127.0.0.1:$port → $n 的 localhost:8092"
    echo "瀏覽器開 $url （由 $n 發起讀檔）；按 Ctrl+C 關閉通道"
    if command -v cmd.exe >/dev/null 2>&1; then
        (sleep 3; cmd.exe //c start "" "$url" >/dev/null 2>&1) &
    fi
    trap 'echo; echo "通道已關閉"; exit 0' INT
    on "$n" -N -o ExitOnForwardFailure=yes -L "127.0.0.1:$port:localhost:8092" -- \
        || die "通道開不起來（埠 $port 被占用就換一個：files-ui $n <埠>）"
}

cmd_gov_ui() {  # gov-ui <節點> [本機埠]：SSH 通道 → 這台的 /gov 網頁可以提案、投票（節點只接受本機來的投票）
    [ $# -ge 1 ] || die "用法：gov-ui <節點> [本機埠]"
    local n="$1" port="${2:-18092}"
    [ -n "${N_TARGET[$n]:-}" ] && [ "$n" != pi ] || die "清單裡沒有節點「$n」（$CONF）"
    [[ "$port" =~ ^[0-9]+$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ] || die "本機埠要是 1024–65535"
    local url="http://localhost:$port/gov"
    echo "開啟 SSH 通道：本機 127.0.0.1:$port → $n 的 localhost:8092"
    echo "瀏覽器開 $url （用 $n 的設備錢包投票）；按 Ctrl+C 關閉通道"
    if command -v cmd.exe >/dev/null 2>&1; then
        (sleep 3; cmd.exe //c start "" "$url" >/dev/null 2>&1) &
    fi
    trap 'echo; echo "通道已關閉"; exit 0' INT
    on "$n" -N -o ExitOnForwardFailure=yes -L "127.0.0.1:$port:localhost:8092" -- \
        || die "通道開不起來（埠 $port 被占用就換一個：gov-ui $n <埠>）"
}

cmd_erp_ui() {  # erp-ui [節點] [本機埠]：送 ERP 程式到節點、啟動網頁服務、開通道；Ctrl+C 一起關
    local n="${1:-205}" port="${2:-18190}" rport=8190
    [ -n "${N_TARGET[$n]:-}" ] && [ "$n" != pi ] || die "清單裡沒有節點「$n」（$CONF）"
    [[ "$port" =~ ^[0-9]+$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ] || die "本機埠要是 1024–65535"
    erp_push "$n"
    local url="http://localhost:$port/"
    echo "在 $n 啟動 ERP 網頁服務（127.0.0.1:$rport），開 SSH 通道：本機 127.0.0.1:$port → $n:$rport"
    echo "瀏覽器開 $url ；按 Ctrl+C 關閉通道並停止服務"
    if command -v cmd.exe >/dev/null 2>&1; then
        (sleep 4; cmd.exe //c start "" "$url" >/dev/null 2>&1) &
    fi
    trap 'echo; echo "通道已關閉"; exit 0' INT
    # -tt：遠端有 tty，通道一斷服務就收到 SIGHUP 結束；先停掉上次留下的同一個服務
    # （比對要從 ^python3 開始：這行指令本身的 bash -c 也含有 erp_web.py，不能把自己也停掉）
    on "$n" -tt -o ExitOnForwardFailure=yes -L "127.0.0.1:$port:127.0.0.1:$rport" -- \
        "pkill -u \"\$(id -un)\" -f '^python3 erp_web.py' ; sleep 0.3; cd ~/erp_sim && exec python3 erp_web.py --port $rport" \
        || die "通道開不起來（埠 $port 被占用就換一個：erp-ui $n <埠>）"
}

erp_push() {  # erp_push <節點>：把 deploy/erp_sim 的程式送到節點 ~/erp_sim
    local n="$1" src="$REPO/deploy/erp_sim"
    [ -f "$src/erp_web.py" ] && [ -f "$src/erp_web.html" ] && [ -f "$src/erp_sim.py" ] || die "找不到 $src 的 ERP 程式"
    echo "送 ERP 程式到 $n:~/erp_sim"
    tar -C "$src" -cf - erp_sim.py erp_web.py erp_web.html 2>/dev/null \
        | on "$n" -- 'mkdir -p ~/erp_sim && tar -m -xf - -C ~/erp_sim' || die "送不過去"
}

cmd_erp_lan() {  # erp-lan [節點] [start|stop|status]：ERP 網頁在節點背景執行，區網直接開
    local n="${1:-205}" act="${2:-start}" rport=8190
    [ -n "${N_TARGET[$n]:-}" ] && [ "$n" != pi ] || die "清單裡沒有節點「$n」（$CONF）"
    local host="${N_TARGET[$n]#*@}"
    # 比對要從 ^python3 開始：這行指令本身的 bash -c 也含有 erp_web.py，不能把自己也停掉
    local stop="pkill -u \"\$(id -un)\" -f '^python3 erp_web.py' && echo '已停止 ERP 網頁' || echo 'ERP 網頁本來就沒在跑'"
    case "$act" in
        start)
            erp_push "$n"
            # cd 要單獨一句：「cd … && setsid … &」會把整串放進背景子 shell，它握著 ssh 的輸出，ssh 就不會結束
            on "$n" -- "{ $stop; } >/dev/null; sleep 0.5; cd ~/erp_sim || exit 1; \
                setsid nohup python3 erp_web.py --bind 0.0.0.0 --port $rport >> erp_web.out 2>&1 < /dev/null & sleep 3; pgrep -u \"\$(id -un)\" -f '^python3 erp_web.py' >/dev/null \
                && tail -n 1 ~/erp_sim/erp_web.out || { echo '✘ 沒有啟動起來：'; tail -n 15 ~/erp_sim/erp_web.out; exit 1; }" \
                || die "$n 上的 ERP 網頁沒有啟動"
            local url="http://$host:$rport/"
            if curl -s -m 5 -o /dev/null "$url"; then
                echo "✔ 從這台連得到：$url （關掉這個視窗也會繼續跑；停止：erp-lan $n stop）"
                if command -v cmd.exe >/dev/null 2>&1; then cmd.exe //c start "" "$url" >/dev/null 2>&1; fi
            else
                echo "⚠ 服務在 $n 上跑起來了，但從這台連不到 $url ：$n 有防火牆的話要開 TCP $rport"
                echo "  （這台到不了 $n 的網段時，改用 erp-ui $n 走 SSH 通道）"
            fi
            ;;
        stop) on "$n" -- "$stop" ;;
        status)
            on "$n" -- "pgrep -u \"\$(id -un)\" -af '^python3 erp_web.py' || echo 'ERP 網頁沒在跑'; \
                ss -ltn 2>/dev/null | grep ':$rport ' ; tail -n 3 ~/erp_sim/erp_web.out 2>/dev/null"
            ;;
        *) die "用法：erp-lan [節點] [start|stop|status]" ;;
    esac
}

declare -A FACTORY_SYS=([141]=erp [205]=wms [173]=qms [11]=mes [12]=scada)
FACTORY_ORDER=(141 205 173 11 12)
FACTORY_PORT=8300

cmd_factory() {  # factory [節點|all|a,b] [start|stop|status|reset] ／ factory ui <節點> [本機埠]
    if [ "${1:-}" = ui ]; then shift; factory_ui "$@"; return; fi
    local target="${1:-all}" act="${2:-status}" list n rc=0
    case "$act" in start|stop|status|reset) ;; *) die "用法：factory [節點|all|a,b] [start|stop|status|reset]，或 factory ui <節點>" ;; esac
    if [ "$target" = all ]; then list=("${FACTORY_ORDER[@]}"); else IFS=, read -ra list <<< "$target"; fi
    for n in "${list[@]}"; do
        [ -n "${FACTORY_SYS[$n]:-}" ] || die "節點「$n」沒有分配工廠系統（有：${FACTORY_ORDER[*]}）"
    done
    for n in "${list[@]}"; do
        hdr "$n：${FACTORY_SYS[$n]^^}"
        factory_one "$n" "${FACTORY_SYS[$n]}" "$act" "$([ ${#list[@]} -eq 1 ] && echo open)" || rc=1
    done
    return $rc
}

factory_one() {  # factory_one <節點> <系統> <動作> [open]
    local n="$1" sys="$2" act="$3" open="${4:-}" rport=$FACTORY_PORT src dir files run log
    if [ "$sys" = erp ]; then
        src="$REPO/deploy/erp_system" dir='~/erp' files=(erp_server.py erp.html seed) run="python3 erp_server.py" log=erp_server.out
    else
        src="$REPO/deploy/factory" dir='~/factory' files=(simsys.py app.html "$sys.py" seed) run="python3 simsys.py $sys" log="$sys.out"
    fi
    # 停掉這台上所有模擬系統（一台一套，都用同一個埠）；比對從 ^python3 開始，不會停到這行指令自己的 bash -c
    local pat="'^python3 (erp_server|simsys)\.py'"
    local stop="pkill -u \"\$(id -un)\" -f $pat && echo '已停止' || echo '本來就沒在跑'"
    case "$act" in
        start|reset)
            local f
            for f in "${files[@]}"; do [ -e "$src/$f" ] || die "找不到 $src/$f"; done
            tar -C "$src" -cf - "${files[@]}" 2>/dev/null \
                | on "$n" -- "mkdir -p $dir && tar -m -xf - -C $dir" || { echo "✘ 送不過去"; return 1; }
            local flag=""
            [ "$act" = reset ] && flag="--reset"
            # cd 要單獨一句：「cd … && setsid … &」會把整串放進背景子 shell，它握著 ssh 的輸出，ssh 就不會結束
            on "$n" -- "{ $stop; } >/dev/null; sleep 0.5; cd $dir || exit 1; \
                setsid nohup $run --port $rport $flag >> $log 2>&1 < /dev/null & sleep 2.5; \
                pgrep -u \"\$(id -un)\" -f $pat >/dev/null && tail -n 2 $dir/$log \
                || { echo '✘ 沒有啟動起來：'; tail -n 15 $dir/$log; exit 1; }" || return 1
            local host="${N_TARGET[$n]#*@}"
            if [ -n "${N_JUMP[$n]:-}" ] || [ "$host" = localhost ]; then
                echo "  廠區網路，這台直接連不到；看網頁：bash deploy/hiba_ctl.sh factory ui $n"
            elif curl -s -m 5 -o /dev/null "http://$host:$rport/"; then
                echo "  ✔ http://$host:$rport/"
                if [ -n "$open" ] && command -v cmd.exe >/dev/null 2>&1; then cmd.exe //c start "" "http://$host:$rport/" >/dev/null 2>&1; fi
            else
                echo "  ⚠ 從這台連不到 http://$host:$rport/（$n 有防火牆的話要開 TCP $rport）"
            fi
            ;;
        stop) on "$n" -- "$stop" ;;
        status)
            on "$n" -- "pgrep -u \"\$(id -un)\" -af $pat || echo '沒在跑'; ss -ltn 2>/dev/null | grep -q ':$rport ' && echo '埠 $rport 在聽'; \
                ls -l $dir/*.db 2>/dev/null | awk '{print \$5, \$NF}'; tail -n 2 $dir/$log 2>/dev/null"
            ;;
    esac
}

cmd_overview() {  # overview [節點] [start|stop|status]
    local n="${1:-205}" act="${2:-start}" src="$REPO/deploy/factory_view" dir='~/factory_view' rport=8310
    local pat="'^python3 overview\.py'"
    local stop="pkill -u \"\$(id -un)\" -f $pat && echo '已停止' || echo '本來就沒在跑'"
    [ -n "${N_TARGET[$n]:-}" ] || die "沒有節點「$n」"
    hdr "$n：工廠資料總覽"
    case "$act" in
        start)
            tar -C "$src" -cf - overview.py overview.html 2>/dev/null \
                | on "$n" -- "mkdir -p $dir && tar -m -xf - -C $dir" || die "送不過去"
            on "$n" -- "{ $stop; } >/dev/null; sleep 0.5; cd $dir || exit 1; \
                setsid nohup python3 overview.py --port $rport >> overview.out 2>&1 < /dev/null & sleep 2; \
                pgrep -u \"\$(id -un)\" -f $pat >/dev/null && tail -n 1 $dir/overview.out \
                || { echo '✘ 沒有啟動起來：'; tail -n 15 $dir/overview.out; exit 1; }" || return 1
            local host="${N_TARGET[$n]#*@}"
            if [ -n "${N_JUMP[$n]:-}" ] || [ "$host" = localhost ]; then
                echo "  廠區網路，這台直接連不到 http://<IP>:$rport/"
            elif curl -s -m 5 -o /dev/null "http://$host:$rport/"; then
                echo "  ✔ http://$host:$rport/（第一輪讀取約 10～20 秒）"
            else
                echo "  ⚠ 從這台連不到 http://$host:$rport/（$n 有防火牆的話要開 TCP $rport）"
            fi
            ;;
        stop) on "$n" -- "$stop" ;;
        status) on "$n" -- "pgrep -u \"\$(id -un)\" -af $pat || echo '沒在跑'; tail -n 2 $dir/overview.out 2>/dev/null; \
                    wc -l < $dir/overview_audit.log 2>/dev/null | sed 's/^/讀取紀錄 /;s/$/ 筆/'" ;;
        *) die "用法：overview [節點] [start|stop|status]" ;;
    esac
}

cmd_datasource() {  # datasource [節點|all|a,b] [show|set|remove] [設定目錄]
    local target="${1:-all}" act="${2:-show}" dir="${3:-$REPO/deploy/factory/datasources}" list n conf
    case "$act" in show|set|remove) ;; *) die "用法：datasource [節點|all|a,b] [show|set|remove] [設定目錄]" ;; esac
    if [ "$target" = all ]; then list=("${FACTORY_ORDER[@]}"); else IFS=, read -ra list <<< "$target"; fi
    for n in "${list[@]}"; do
        [ -n "${FACTORY_SYS[$n]:-}" ] || die "節點「$n」沒有分配工廠系統（有：${FACTORY_ORDER[*]}）"
    done
    for n in "${list[@]}"; do
        hdr "$n：${FACTORY_SYS[$n]}"
        conf="-"
        if [ "$act" = set ]; then
            [ -f "$dir/${FACTORY_SYS[$n]}.json" ] || die "找不到 $dir/${FACTORY_SYS[$n]}.json"
            conf=$(python -c 'import json,sys,base64; print(base64.b64encode(json.dumps(json.load(open(sys.argv[1],encoding="utf-8")),ensure_ascii=False).encode()).decode())' \
                "$dir/${FACTORY_SYS[$n]}.json") || die "$dir/${FACTORY_SYS[$n]}.json 不是合法的 JSON"
        fi
        # 改 env.json：先備份、寫到暫存檔再換名（權限維持 600），其他欄位與順序不動
        on "$n" -- python3 - "$act" "${FACTORY_SYS[$n]}" "$conf" <<'EOF' || return 1
import base64, json, os, sys, time, shutil
act, name, conf = sys.argv[1], sys.argv[2], sys.argv[3]
path = os.path.expanduser("~/HiBA/env.json")
with open(path, encoding="utf-8") as f:
    env = json.load(f)
cur = env.get("DataSources")
if act == "show":
    print(json.dumps(cur, ensure_ascii=False, indent=2) if cur else "（沒有設定 DataSources）")
    sys.exit(0)
new = dict(cur or {})
if act == "set":
    new[name] = json.loads(base64.b64decode(conf).decode())
else:
    new.pop(name, None)
if new == (cur or {}):
    print("沒有變更：", json.dumps(cur, ensure_ascii=False))
    sys.exit(0)
bak = path + ".bak." + time.strftime("%Y%m%d-%H%M%S")
shutil.copy2(path, bak)
if new:
    env["DataSources"] = new
else:
    env.pop("DataSources", None)
tmp = path + ".tmp"
with open(tmp, "w", encoding="utf-8") as f:
    json.dump(env, f, ensure_ascii=False, indent=4)
    f.write("\n")
os.chmod(tmp, 0o600)
os.replace(tmp, path)
print("已更新（備份 %s）：" % os.path.basename(bak),
      ", ".join("%s → %s" % (k, list((v or {}).get("queries", {}))) for k, v in new.items()))
print("HiBA 啟動時才讀這個設定：下次換版或重啟後生效")
EOF
    done
}

cmd_data() {  # data <節點> <來源> <查詢> [名稱=值...] [--raw]
    [ $# -ge 3 ] || die "用法：data <節點> <來源> <查詢> [名稱=值...] [--raw]，例：data 205 scada machines"
    local node="$1" src="$2" query="$3" raw="" a
    shift 3
    local kv=()
    for a in "$@"; do
        if [ "$a" = --raw ]; then raw=--raw; else kv+=("$a"); fi
    done
    local json
    # MSYS_NO_PATHCONV：Git Bash 會把 /xxx 這種參數當成路徑改成 C:/Program Files/Git/xxx
    json=$(MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' python -c '
import json, sys
src, q, kv = sys.argv[1], sys.argv[2], sys.argv[3:]
params = {}
for a in kv:
    if "=" not in a:
        sys.exit("參數要寫成 名稱=值：" + a)
    k, v = a.split("=", 1)
    params[k] = v
req = {"serviceName": "getData", "requestName": "getData", "source": src, "query": q}
if params:
    req["params"] = params
print(json.dumps(req, ensure_ascii=False))' "$src" "$query" "${kv[@]}") || die "組不出請求"
    local out t0 t1
    t0=$(date +%s%3N)
    out=$(printf '%s' "$json" | on "$node" -- \
        'curl -s -m 90 -X POST http://localhost:8092/ -H "Content-Type: application/json" --data-binary @-') \
        || die "送不到 $node 的 HiBA"
    t1=$(date +%s%3N)
    if [ "$raw" = --raw ]; then printf '%s\n' "$out"; return 0; fi
    printf '%s' "$out" | ROUNDTRIP_MS=$((t1 - t0)) PYTHONIOENCODING=utf-8 python -c '
import json, os, sys
try:
    r = json.load(sys.stdin)
except Exception:
    print("✘ 回應不是 JSON"); sys.exit(1)
if not r.get("success"):
    e = r.get("error") or {}
    print("✘ 讀取失敗：", e.get("message") if isinstance(e, dict) else e)
    print("  requestId", r.get("requestId")); sys.exit(1)
d = r.get("data") or {}
print("✔ 從 %s 讀到 %s/%s%s：HTTP %s，%s bytes%s，雜湊 %s… %s" % (
    d.get("node"), d.get("source"), d.get("query"), " " + d["params"] if d.get("params") else "",
    d.get("status"), d.get("bytes"), "，%s 筆" % d["rows"] if d.get("rows") is not None else "",
    str(d.get("sha256"))[:12], "吻合" if d.get("verified") else "✘ 不吻合"))
print("  來源系統回應 %s ms；含 SSH 的往返 %s ms" % (d.get("elapsedMs"), os.environ.get("ROUNDTRIP_MS")))
print("  requestId", r.get("requestId"))
body = d.get("json")
if isinstance(body, list):
    print("  內容：%d 筆" % len(body))
    for row in body[:5]:
        print("   ", json.dumps(row, ensure_ascii=False)[:160])
    if len(body) > 5: print("    …")
elif isinstance(body, dict):
    print("  內容：", json.dumps(body, ensure_ascii=False)[:600])
else:
    print("  內容：", str(d.get("body"))[:600])
'
}

factory_ui() {  # factory ui <節點> [本機埠]：SSH 通道看該節點的工廠系統（廠區網路的 11、12 只能這樣看）
    [ $# -ge 1 ] || die "用法：factory ui <節點> [本機埠]"
    local n="$1"
    [ -n "${FACTORY_SYS[$n]:-}" ] || die "節點「$n」沒有分配工廠系統（有：${FACTORY_ORDER[*]}）"
    local port="${2:-$((18300 + 10#$n % 100))}"
    [[ "$port" =~ ^[0-9]+$ ]] && [ "$port" -ge 1024 ] && [ "$port" -le 65535 ] || die "本機埠要是 1024–65535"
    local url="http://localhost:$port/"
    echo "開啟 SSH 通道：本機 127.0.0.1:$port → $n（${FACTORY_SYS[$n]^^}）的 8300"
    echo "瀏覽器開 $url ；按 Ctrl+C 關閉通道（系統本身繼續在 $n 上跑）"
    if command -v cmd.exe >/dev/null 2>&1; then
        (sleep 3; cmd.exe //c start "" "$url" >/dev/null 2>&1) &
    fi
    trap 'echo; echo "通道已關閉"; exit 0' INT
    on "$n" -N -o ExitOnForwardFailure=yes -L "127.0.0.1:$port:127.0.0.1:$FACTORY_PORT" -- \
        || die "通道開不起來（埠 $port 被占用就換一個：factory ui $n <埠>；或 $n 上的系統沒在跑：factory $n start）"
}

# ---------------------------------------------------------------------------
sub="${1:-}"; shift || true
case "$sub" in
    check) cmd_check ;;
    keys) cmd_keys ;;
    status) cmd_status ;;
    run) cmd_run "$@" ;;
    sudo) cmd_sudo "$@" ;;
    restart) cmd_restart "$@" ;;
    log) cmd_log "$@" ;;
    task) cmd_task "$@" ;;
    deploy) cmd_deploy "$@" ;;
    ai-key) cmd_ai_key "$@" ;;
    wait) cmd_wait "$@" ;;
    admin) cmd_admin "$@" ;;
    gov) cmd_gov "$@" ;;
    gov-ui) cmd_gov_ui "$@" ;;
    files-ui) cmd_files_ui "$@" ;;
    erp-ui) cmd_erp_ui "$@" ;;
    erp-lan) cmd_erp_lan "$@" ;;
    factory) cmd_factory "$@" ;;
    datasource) cmd_datasource "$@" ;;
    data) cmd_data "$@" ;;
    erp) cmd_factory "${1:-141}" "${2:-start}" ;;
    overview) cmd_overview "$@" ;;
    ""|-h|--help|help) sed -n '2,/^set /{/^set /!p}' "$0" ;;
    *) die "不認得的指令：$sub（bash $0 help 看說明）" ;;
esac
