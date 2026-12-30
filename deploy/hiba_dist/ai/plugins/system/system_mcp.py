#!/usr/bin/env python3
"""唯讀的電腦狀態 MCP 工具（stdio）：磁碟、記憶體、開機時間、服務、執行中的程式。不能啟動或停止任何東西，也不給啟動指令（裡面可能有密碼）。
本機網頁問的都能看；別台問的預設不能，管理員開放後也只能看磁碟等狀態和指定的服務：
  system_mcp.py share on|off|full       別台能不能看；full 連程式清單和所有服務都能看
  system_mcp.py service add|remove 名稱  別台可以查的服務
  system_mcp.py show"""
import json, os, re, subprocess, sys, time

WIN = os.name == "nt"
LOG = os.path.expanduser("~/.local/state/files_mcp.log")
SETTINGS = os.environ.get("AI_ACCESS") or os.path.expanduser("~/.config/local_catalog/settings.json")
LOCAL = os.environ.get("AI_ORIGIN") == "local"  # ai_ask.py 設定；沒有設定就當成別台
TOOLS = [
    {"name": "status", "description": "這台電腦現在的狀態：磁碟剩餘空間、記憶體、CPU、開機多久、作業系統。", "inputSchema": {"type": "object", "properties": {}}},
    {"name": "services", "description": "查服務或程式有沒有在執行，例如 ERP、資料庫、hiba。別台來問時只能查管理員指定的，不給 name 會列出可以查哪些。",
     "inputSchema": {"type": "object", "properties": {"name": {"type": "string", "description": "名稱的一部分"}}}},
    {"name": "processes", "description": "這台電腦執行中的程式清單，和各用多少記憶體、CPU。別台來問時，要管理員開放完整等級才能用。",
     "inputSchema": {"type": "object", "properties": {"contains": {"type": "string"}, "sortBy": {"type": "string", "enum": ["memory", "cpu", "name"]}}}},
]


class ToolError(Exception):
    pass


def settings():
    try:
        with open(SETTINGS, encoding="utf-8-sig") as f:
            d = json.load(f)
        if not isinstance(d, dict):
            return {}
        r = d.get("remoteServices")
        return {**d, "remoteServices": [x for x in r if isinstance(x, str) and x] if isinstance(r, list) else []}
    except (OSError, ValueError):
        return {}


def full():
    """本機提問，或管理員讓別台也能看完整內容"""
    d = settings()
    return LOCAL or d.get("remoteStatus") is True and d.get("remoteProcesses") is True


def gb(n):
    return round(n / 1024 ** 3, 1)


def text(args):
    try:
        return subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10).stdout.decode("utf-8", "replace")
    except (OSError, subprocess.TimeoutExpired):
        return ""


if WIN:
    import ctypes, platform, shutil, socket, struct, urllib.parse
    from ctypes import wintypes as w
    K, ADV, NT = ctypes.WinDLL("kernel32", use_last_error=True), ctypes.WinDLL("advapi32", use_last_error=True), ctypes.WinDLL("ntdll")
    ADV.OpenSCManagerW.restype = w.HANDLE
    ADV.EnumServicesStatusExW.argtypes = [w.HANDLE, ctypes.c_int, w.DWORD, w.DWORD, ctypes.c_void_p, w.DWORD, ctypes.POINTER(w.DWORD), ctypes.POINTER(w.DWORD), ctypes.POINTER(w.DWORD), w.LPCWSTR]
    ADV.CloseServiceHandle.argtypes = [w.HANDLE]
    K.GetTickCount64.restype = ctypes.c_ulonglong

    class Mem(ctypes.Structure):
        _fields_ = [("n", w.DWORD), ("load", w.DWORD)] + [(x, ctypes.c_ulonglong) for x in ("total", "free", "a", "b", "c", "d", "e")]

    def disks():
        out = []
        for i in range(26):
            r = f"{chr(65 + i)}:\\"
            if K.GetLogicalDrives() >> i & 1 and K.GetDriveTypeW(r) == 3:
                try:
                    d = shutil.disk_usage(r)
                    out.append((r, d.total, d.free))
                except OSError:
                    pass
        return out

    def memory():
        m = Mem(); m.n = ctypes.sizeof(m)
        K.GlobalMemoryStatusEx(ctypes.byref(m))
        return m.total, m.free

    def uptime():
        return K.GetTickCount64() / 1000

    def busy():  # → (忙碌, 全部)
        a = [ctypes.c_ulonglong() for _ in range(3)]
        K.GetSystemTimes(*map(ctypes.byref, a))
        return a[1].value + a[2].value - a[0].value, a[1].value + a[2].value

    def system():
        return f"Windows {platform.version()}"

    def procs():
        """→ {pid: (名稱, 記憶體, CPU 秒數)}。用系統的程序表，低權限帳號也看得到每個程式的用量"""
        size, need = 1 << 20, w.DWORD()
        while True:
            buf = ctypes.create_string_buffer(size)
            r = NT.NtQuerySystemInformation(5, buf, size, ctypes.byref(need)) & 0xFFFFFFFF
            if r == 0:
                break
            if r != 0xC0000004 or size > 1 << 27:
                raise ToolError("讀不到程式清單")
            size = max(size * 2, need.value + 65536)
        out, o, start = {}, 0, ctypes.addressof(buf)
        while True:
            nxt, = struct.unpack_from("<I", buf, o)
            user, kern, n = *struct.unpack_from("<qq", buf, o + 40), struct.unpack_from("<H", buf, o + 56)[0]
            p, pid, ws = struct.unpack_from("<Q", buf, o + 64)[0], struct.unpack_from("<Q", buf, o + 80)[0], struct.unpack_from("<Q", buf, o + 144)[0]
            if pid and n and start <= p < start + size:
                out[pid] = (ctypes.wstring_at(p, n // 2), ws, (user + kern) / 1e7)
            if not nxt:
                return out
            o += nxt

    def hiba():
        """HiBA 在 Windows 是排程工作，低權限帳號看不到，所以看它的網頁埠有沒有回應"""
        u = urllib.parse.urlsplit(os.environ.get("HIBA_URL") or "http://127.0.0.1:8095")
        try:
            socket.create_connection((u.hostname, u.port or 80), 2).close()
            on = True
        except OSError:
            on = False
        return "HiBA Node", "HiBA 節點", on

    def services():
        """→ [(名稱, 顯示名稱, 執行中)]"""
        h = ADV.OpenSCManagerW(None, None, 4)
        if not h:
            raise ToolError("讀不到服務清單")
        try:
            need, n, res = w.DWORD(), w.DWORD(), w.DWORD(0)
            buf, out = ctypes.create_string_buffer(256 * 1024), [hiba()]  # 一次最多 256 KB，分批讀
            while True:
                done = ADV.EnumServicesStatusExW(h, 0, 0x30, 3, buf, len(buf), ctypes.byref(need), ctypes.byref(n), ctypes.byref(res), None)
                if not done and ctypes.get_last_error() != 234:
                    raise ToolError("讀不到服務清單")
                for i in range(n.value):
                    a, b, _, state = struct.unpack_from("<QQII", buf, i * 56)
                    out.append((ctypes.wstring_at(a), ctypes.wstring_at(b), state == 4))
                if done or not n.value:
                    return out
        finally:
            ADV.CloseServiceHandle(h)
else:
    def disks():
        out, seen = [], set()
        for l in open("/proc/mounts", encoding="utf-8"):
            dev, where, kind = l.split()[:3]
            where = re.sub(r"\\([0-7]{3})", lambda m: chr(int(m[1], 8)), where)
            if not dev.startswith("/dev/") or dev.startswith("/dev/loop") or dev in seen or kind in ("squashfs", "iso9660", "vfat"):
                continue
            seen.add(dev)
            try:
                s = os.statvfs(where)
                out.append((where, s.f_blocks * s.f_frsize, s.f_bavail * s.f_frsize))
            except OSError:
                pass
        return out

    def memory():
        m = {l.split(":")[0]: int(l.split()[1]) * 1024 for l in open("/proc/meminfo")}
        return m["MemTotal"], m["MemAvailable"]

    def uptime():
        return float(open("/proc/uptime").read().split()[0])

    def busy():
        v = [int(x) for x in open("/proc/stat").readline().split()[1:9]]
        return sum(v) - v[3] - v[4], sum(v)

    def system():
        m = re.search(r'^PRETTY_NAME="?([^"\n]*)', open("/etc/os-release", encoding="utf-8").read(), re.M)
        return m[1] if m else "Linux"

    def procs():
        out, page, tick = {}, os.sysconf("SC_PAGE_SIZE"), os.sysconf("SC_CLK_TCK")
        for pid in filter(str.isdigit, os.listdir("/proc")):
            try:
                s = open(f"/proc/{pid}/stat", encoding="utf-8", errors="replace").read()
            except OSError:
                continue
            name, f = s[s.index("(") + 1:s.rindex(")")], s[s.rindex(")") + 2:].split()
            if int(f[21]) > 0:  # 核心執行緒沒有記憶體，不列
                out[int(pid)] = (name, int(f[21]) * page, (int(f[11]) + int(f[12])) / tick)
        return out

    def services():
        out = []
        for l in text(["systemctl", "list-units", "--type=service", "--all", "--plain", "--no-legend", "--no-pager"]).splitlines():
            p = l.split(None, 4)
            if len(p) >= 4 and p[1] != "not-found":
                out.append((p[0].removesuffix(".service"), p[4] if len(p) > 4 else "", p[3] == "running"))
        for l in text(["docker", "ps", "-a", "--format", "{{.Names}}\t{{.Image}}\t{{.State}}"]).splitlines():
            p = l.split("\t")
            if len(p) == 3:
                out.append((p[0], f"Docker：{p[1]}", p[2] == "running"))
        return out


def opened():
    if not LOCAL and settings().get("remoteStatus") is not True:
        raise ToolError("這台的管理員沒有開放別台查電腦狀態，只能在這台電腦上提問")


def usage():
    a, t = busy(), procs() if full() else {}
    time.sleep(1)
    b = busy()
    return round(100 * (b[0] - a[0]) / max(1, b[1] - a[1])), t


def status(_):
    opened()
    cpu, _ = usage()
    total, free = memory()
    s = int(uptime())
    return {"system": system(), "uptime": f"{s // 86400} 天 {s % 86400 // 3600} 小時 {s % 3600 // 60} 分", "bootTime": time.strftime("%Y-%m-%d %H:%M", time.localtime(time.time() - s)), "cpuPercent": cpu,
            "memoryGB": {"total": gb(total), "free": gb(free)}, "disks": [{"disk": d, "totalGB": gb(t), "freeGB": gb(f), "usedPercent": round(100 * (t - f) / t) if t else 0} for d, t, f in disks()]}


def find(want, exact):
    want = want.lower()
    hit = (lambda *x: want in map(str.lower, x)) if exact else (lambda *x: any(want in y.lower() for y in x))
    out = [{"service": n, "description": d, "running": r} for n, d, r in services() if hit(n, d)]
    seen = {}
    for name, _, _ in procs().values():
        if hit(name, name.removesuffix(".exe")):
            seen[name] = seen.get(name, 0) + 1
    return out, [{"program": n, "running": True, "count": c} for n, c in sorted(seen.items())]


def query(a):
    opened()
    want = str(a.get("name") or "").strip()[:80]
    if full():
        if not want:
            r = [n for n, _, on in services() if on]
            return {"runningServices": r[:200], "count": len(r), "note": "只列名稱；要看某一個請給 name"}
        s, p = find(want, False)
        return {"services": s[:40], "programs": p[:40], **({} if s or p else {"note": "沒有這個名稱的服務或執行中的程式"})}
    names = settings().get("remoteServices", [])
    pick = [n for n in names if want.lower() in n.lower()]
    if not pick:
        return {"allowed": names, "note": "管理員只開放別台查 allowed 裡的服務，其他的不能說有沒有"}
    out = []
    for n in pick[:20]:
        s, p = find(n, True)
        out.append({"name": n, "running": any(x["running"] for x in s + p)} if s or p else {"name": n, "note": "找不到這個名稱的服務或執行中的程式，不能確定有沒有在執行"})
    return {"services": out}


def listing(a):
    opened()
    if not full():
        raise ToolError("這台的管理員沒有開放別台看程式清單，只能在這台電腦的 http://127.0.0.1:8312 提問")
    t = time.monotonic()
    _, before = usage()
    now, wait, cores = procs(), time.monotonic() - t, os.cpu_count() or 1
    want, rows = str(a.get("contains") or "").lower(), {}
    for pid, (name, mem, cpu) in now.items():
        if want in name.lower():
            r = rows.setdefault(name, [0, 0, 0.0])
            r[0] += 1; r[1] += mem
            if pid in before:
                r[2] += max(0, cpu - before[pid][2])
    key = {"cpu": lambda x: -x[1][2], "name": lambda x: x[0].lower()}.get(a.get("sortBy"), lambda x: -x[1][1])
    top = sorted(rows.items(), key=key)
    return {"processCount": sum(r[0] for r in rows.values()), "programCount": len(rows),
            "programs": [{"name": n, "count": c, "memoryMB": round(m / 1048576), "cpuPercent": round(100 * u / wait / cores, 1)} for n, (c, m, u) in top[:60]],
            **({"note": f"只列前 60 個，另外還有 {len(top) - 60} 個；可以用 contains 縮小"} if len(top) > 60 else {})}


def call(p):
    name, args, err, res = p.get("name"), p.get("arguments") or {}, None, None
    try:
        fn = {"status": status, "services": query, "processes": listing}.get(name)
        if not fn:
            raise ToolError(f"沒有這個工具：{name}")
        res = fn(args)
    except ToolError as e:
        err = str(e)
    except Exception as e:
        err = f"工具內部錯誤：{type(e).__name__}"
        print(repr(e), file=sys.stderr, flush=True)
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps({"t": time.time(), "tool": name, "args": args, "ok": err is None, "source": {"status": "電腦狀態", "services": "服務狀態", "processes": "執行中的程式"}.get(name)}, ensure_ascii=False) + "\n")
    return {"content": [{"type": "text", "text": err or json.dumps(res, ensure_ascii=False)}], "isError": err is not None}


def configure(a):
    d = settings()
    names = d.get("remoteServices", [])
    if a[:1] == ["share"] and a[1:] in (["on"], ["off"], ["full"]):
        d["remoteStatus"], d["remoteProcesses"] = a[1] != "off", a[1] == "full"
    elif a[:1] == ["service"] and len(a) == 3 and a[1] in ("add", "remove") and re.fullmatch(r"[\w .\-@()]{1,80}", a[2]):
        names = [n for n in names if n.lower() != a[2].lower()] + ([a[2]] if a[1] == "add" else [])
        d["remoteServices"] = names
    elif a != ["show"]:
        raise SystemExit(__doc__)
    if a != ["show"]:
        os.makedirs(os.path.dirname(SETTINGS), mode=0o700, exist_ok=True)
        with os.fdopen(os.open(SETTINGS + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
            json.dump(d, f, ensure_ascii=False)
        os.replace(SETTINGS + ".tmp", SETTINGS)
    print(f"別台查電腦狀態：{'不行' if d.get('remoteStatus') is not True else '可以，包含程式清單和所有服務' if d.get('remoteProcesses') is True else '可以'}；別台可以查的服務：{'、'.join(d.get('remoteServices') or []) or '（沒有）'}")


def main():
    if sys.argv[1:]:
        sys.stdout.reconfigure(encoding="utf-8")
        return configure(sys.argv[1:])
    for line in sys.stdin.buffer:
        try:
            m = json.loads(line)
        except ValueError:
            continue
        if "id" not in m or "method" not in m:
            continue
        k, rep = m["method"], {"jsonrpc": "2.0", "id": m["id"]}
        if k == "initialize":
            rep["result"] = {"protocolVersion": (m.get("params") or {}).get("protocolVersion", "2025-06-18"), "capabilities": {"tools": {}}, "serverInfo": {"name": "system", "version": "0.1.0"}}
        elif k == "tools/list":
            rep["result"] = {"tools": TOOLS}
        elif k == "tools/call":
            rep["result"] = call(m.get("params") or {})
        elif k == "ping":
            rep["result"] = {}
        else:
            rep["error"] = {"code": -32601, "message": f"unknown method {k}"}
        sys.stdout.buffer.write((json.dumps(rep, ensure_ascii=False) + "\n").encode())
        sys.stdout.buffer.flush()


if __name__ == "__main__":
    main()
