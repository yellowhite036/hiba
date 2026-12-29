#!/usr/bin/env python3
"""鏈停住時自動恢復：QBFT 每一輪的等待時間會加倍，停久了或各台分批開機後，輪次錯開，要很久才會恢復。

每台 Validator 各自執行（crontab，每 5 分鐘），不需要總指揮：
  1. 最新區塊太久沒前進（空區塊間隔 + 60 秒）才算停住；正常的鏈不會被重啟。
  2. 直接連得到的 Validator（含自己）達到出塊人數才動作；人數不夠時重啟也沒用，只記錄。
  3. 隔 40 秒再確認一次，兩次都成立，才在同一秒重啟自己的 Besu，大家一起從第 0 輪開始。
同一個區塊連續試 4 次沒恢復，之後只在整點和 30 分再試。

usage: python3 besu_watchdog.py install     安裝到 crontab（可重複執行）；Besu 還沒啟動時加 --no-check
       python3 besu_watchdog.py uninstall   從 crontab 移除
       python3 besu_watchdog.py status      只看狀態，不重啟
       python3 besu_watchdog.py run         crontab 用；加 --dry-run 只記錄、不重啟
"""
import fcntl, json, os, subprocess, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
RPC = os.environ.get("BESU_RPC", "http://127.0.0.1:8545")
STATE, LOG = os.path.join(HERE, "watchdog.json"), os.path.join(HERE, "watchdog.log")
SLOT, RECHECK, RESTART_AT = 300, 40, 50   # 每 5 分鐘一個時段；第 40 秒再確認；第 50 秒重啟
MARGIN, FAST_TRIES = 60, 4
MARK = "# besu_watchdog"


def keccak256(data):
    """Ethereum 的 Keccak-256（和 hashlib.sha3_256 的補位不同）。"""
    m = (1 << 64) - 1
    rol = lambda v, n: ((v << n) | (v >> (64 - n))) & m if n else v
    a = [[0] * 5 for _ in range(5)]
    p = bytearray(data) + b"\x01" + b"\x00" * (135 - len(data) % 136)
    p[-1] |= 0x80
    for off in range(0, len(p), 136):
        for i in range(17):
            a[i % 5][i // 5] ^= int.from_bytes(p[off + i * 8:off + i * 8 + 8], "little")
        r = 1
        for _ in range(24):
            c = [a[x][0] ^ a[x][1] ^ a[x][2] ^ a[x][3] ^ a[x][4] for x in range(5)]
            for x in range(5):
                d = c[(x + 4) % 5] ^ rol(c[(x + 1) % 5], 1)
                for y in range(5):
                    a[x][y] ^= d
            x, y, cur = 1, 0, a[1][0]
            for t in range(24):
                x, y = y, (2 * x + 3 * y) % 5
                cur, a[x][y] = a[x][y], rol(cur, (t + 1) * (t + 2) // 2 % 64)
            for y in range(5):
                row = [a[x][y] for x in range(5)]
                for x in range(5):
                    a[x][y] = row[x] ^ (~row[(x + 1) % 5] & m & row[(x + 2) % 5])
            for j in range(7):
                r = ((r << 1) ^ ((r >> 7) * 0x71)) % 256
                if r & 2:
                    a[0][0] ^= 1 << ((1 << j) - 1)
    return b"".join(a[i][0].to_bytes(8, "little") for i in range(4))


def address(enode):
    """enode://<公鑰>@… → Validator 位址"""
    return "0x" + keccak256(bytes.fromhex(enode.split("//", 1)[1].split("@", 1)[0]))[-20:].hex()


def quorum(n):
    return (2 * n + 2) // 3   # ⌈2n/3⌉


def snapshot():
    """目前的區塊、時間、Validator 名單、直接連得到的 Validator。"""
    from qbft_rpc import call

    def ws(method, params):
        r = call(method, params)
        if "result" not in r:
            raise RuntimeError(f"{method}: {r.get('error')}")
        return r["result"]
    req = urllib.request.Request(RPC, json.dumps({"jsonrpc": "2.0", "id": 1, "method": "eth_getBlockByNumber",
                                                  "params": ["latest", False]}).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as f:
        block = json.load(f)["result"]
    validators = {v.lower() for v in ws("qbft_getValidatorsByBlockNumber", ["latest"])}
    me = address(ws("admin_nodeInfo", [])["enode"])
    online = {address(p["enode"]) for p in ws("admin_peers", [])} | {me}
    return {"block": int(block["number"], 16), "blockTime": int(block["timestamp"], 16),
            "validators": len(validators), "online": len(validators & online), "isValidator": me in validators}


def empty_period():
    with open(os.path.join(HERE, "genesis.json")) as f:
        q = json.load(f)["config"]["qbft"]
    return max(int(q.get("emptyblockperiodseconds", 0)), int(q["blockperiodseconds"]))


def judge(s, now, period):
    """→ ok / halted-no-quorum / halted（人數夠，可以重啟）"""
    if now - s["blockTime"] <= period + MARGIN:
        return "ok"
    return "halted" if s["online"] >= quorum(s["validators"]) else "halted-no-quorum"


def may_restart(state, block, slot_start):
    """同一個區塊先每 5 分鐘試，試滿 FAST_TRIES 次後只在整點和 30 分試。"""
    tries = state.get("tries", 0) if state.get("triedBlock") == block else 0
    return tries < FAST_TRIES or slot_start % 1800 == 0


def load():
    try:
        with open(STATE) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def save(state):
    with open(STATE + ".tmp", "w") as f:
        json.dump(state, f)
    os.replace(STATE + ".tmp", STATE)


def log(msg):
    if os.path.exists(LOG) and os.path.getsize(LOG) > 200_000:
        os.replace(LOG, LOG + ".1")
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(time.strftime("%F %T ") + msg + "\n")


def container():
    out = subprocess.run(["docker", "ps", "--format", "{{.Names}}\t{{.Image}}"], capture_output=True, text=True, timeout=20, check=True).stdout
    names = [l.split("\t")[0] for l in out.splitlines() if "hyperledger/besu" in l.split("\t")[-1]]
    if len(names) != 1:
        raise RuntimeError(f"執行中的 Besu 容器應該剛好一個，找到 {names}")
    return names[0]


def run(dry):
    lock = open(os.path.join(HERE, ".watchdog.lock"), "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        return
    now = time.time()
    slot = int(now // SLOT * SLOT)
    state, period = load(), empty_period()

    def look():
        try:
            s = snapshot()
            return s, judge(s, time.time(), period)
        except Exception as e:   # Besu 沒開或正在啟動：不處理，交給 Docker 的自動重啟
            return None, f"unreadable: {e}"

    def note(s, verdict):
        if verdict != state.get("verdict"):
            log(f"{verdict}" + (f"（區塊 {s['block']}，Validator 在線 {s['online']}/{s['validators']}，要 {quorum(s['validators'])}）" if s else ""))
        state.update(verdict=verdict, checkedAt=int(time.time()), **(s or {}))
        if s and verdict == "ok":
            state.pop("tries", None), state.pop("triedBlock", None)
        save(state)

    first, verdict = look()
    note(first, verdict)
    if verdict != "halted" or not first["isValidator"] or not may_restart(state, first["block"], slot):
        return
    if now - slot > RECHECK - 5:   # 不是 crontab 準時啟動的，等下一個時段，避免和別台錯開
        return
    time.sleep(max(0, slot + RECHECK - time.time()))
    again, verdict = look()
    note(again, verdict)
    if verdict != "halted" or again["block"] != first["block"]:
        return
    name = container()
    time.sleep(max(0, slot + RESTART_AT - time.time()))
    tries = (state.get("tries", 0) if state.get("triedBlock") == again["block"] else 0) + 1
    log(f"{'（試跑，不重啟）' if dry else ''}重啟 {name}：停在區塊 {again['block']}，第 {tries} 次")
    if dry:
        return
    state.update(tries=tries, triedBlock=again["block"], restartedAt=int(time.time()))
    save(state)
    r = subprocess.run(["docker", "restart", "-t", "15", name], capture_output=True, text=True, timeout=90)
    if r.returncode:
        log(f"重啟失敗：{r.stderr.strip()[:300]}")


def cron(line):
    r = subprocess.run(["crontab", "-l"], capture_output=True, text=True)
    if r.returncode and "no crontab" not in r.stderr:
        sys.exit(f"讀不到 crontab，沒有修改：{r.stderr.strip()}")
    keep = [l for l in r.stdout.splitlines() if not l.endswith(MARK)]
    subprocess.run(["crontab", "-"], input="".join(l + "\n" for l in keep + ([line] if line else [])), text=True, check=True)


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "install":
        empty_period()
        if "--no-check" not in sys.argv:
            container(), snapshot()   # 先確認這台真的能用，再加排程
        cron(f"*/5 * * * * python3 {os.path.abspath(__file__)} run >/dev/null 2>>{LOG} {MARK}")
        print("已安裝，每 5 分鐘檢查一次；紀錄：" + LOG)
    elif cmd == "uninstall":
        cron(None)
        print("已從 crontab 移除")
    elif cmd == "status":
        s = snapshot()
        print(json.dumps({**s, "ageSeconds": int(time.time()) - s["blockTime"], "need": quorum(s["validators"]),
                          "verdict": judge(s, time.time(), empty_period())}))
    elif cmd == "run":
        run("--dry-run" in sys.argv)
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main()
