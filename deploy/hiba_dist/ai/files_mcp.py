#!/usr/bin/env python3
"""唯讀檔案 MCP 工具（stdio）。加上 --auto 時，另外可以讀自動找到的系統文件（見 find_files.py）；Windows 是管理員勾選的資料夾（win_access.py）。
只能看 ~/ai_files 裡的文字檔、PDF、Word、Excel，不能寫、不能執行。"""
import json, os, re, stat, subprocess, sys, time
import find_files as ff

AUTO = "--auto" in sys.argv[1:]
WIN = os.name == "nt"
if WIN:
    import win_file

ROOT = os.path.realpath(os.path.expanduser(os.environ.get("AI_FILES", "~/ai_files")))
LOG = os.path.expanduser("~/.local/state/files_mcp.log")
DOC = os.path.join(os.path.dirname(os.path.realpath(__file__)), "doc_text.py")
MAX_CHARS, MAX_SIZE, MAX_DOC, MAX_FILES, SEARCH_SECONDS = 12000, 5 * 1024 * 1024, 30 * 1024 * 1024, 2000, 40
CACHE = {}
OWN = {"agents.md", "opencode.json"}  # AI 自己的設定檔，不是資料
TOOLS = [
    {"name": "list_files", "description": "列出讀得到的檔案、大小和修改時間。先用這個找檔案。" + ("places 是自動找到的系統和檔案位置。檔案很多時用 contains 縮小，例如單號或系統名稱。" if AUTO else ""),
     "inputSchema": {"type": "object", "properties": {"contains": {"type": "string", "description": "只列路徑包含這段文字的"}}}},
    {"name": "read_file", "description": "讀一個檔案：文字檔、CSV、PDF、Word（.docx）、Excel（.xlsx）都可以。每行前面有行號。太長會分段，有 nextLine 就要用 startLine 接著讀完。",
     "inputSchema": {"type": "object", "required": ["path"], "properties": {
         "path": {"type": "string", "description": "list_files 列出的完整路徑"}, "startLine": {"type": "integer", "minimum": 1}}}},
    {"name": "search_files", "description": "在所有檔案內容裡找一段文字（含 PDF、Word、Excel），回傳檔名和那幾行。",
     "inputSchema": {"type": "object", "required": ["text"], "properties": {"text": {"type": "string"}}}},
]


class ToolError(Exception):
    pass


def walk():
    n = 0
    for d, dirs, files in os.walk(ROOT):  # 不跟隨連結
        dirs[:] = sorted(x for x in dirs if not x.startswith(".") and not (WIN and win_file.linked(os.path.join(d, x))))
        for f in sorted(files):
            p = os.path.join(d, f)
            try:
                st = os.lstat(p)
            except OSError:  # 剛好被刪掉
                continue
            if f.startswith(".") or f.lower() in OWN or not stat.S_ISREG(st.st_mode) or WIN and win_file.hidden(f, st):
                continue
            n += 1
            if n > MAX_FILES:
                return
            yield os.path.relpath(p, ROOT).replace(os.sep, "/")
    if AUTO:
        yield from ff.scan()["files"]


def real(p):
    try:
        return os.path.realpath(p)
    except (OSError, ValueError):  # 例如 Windows 的裝置名稱 NUL
        return None


def load(rel):
    rel = str(rel or "")
    if AUTO and rel.startswith(ff.PREFIX + "/"):
        info = ff.scan()["files"].get(rel)  # 只認掃描列出的路徑
        if not info:
            raise ToolError("只能讀 list_files 列出的檔案")
        if "root" in info:
            return read_host(info["root"], info["path"], rel)
        key = (info["docker"], info["path"], info["size"], info["mtime"])
        if key not in CACHE:
            b = ff.docker_read(info)
            if b is None:
                raise ToolError("讀不到這個檔案，可能太大、已移走或系統已停止")
            remember(key, to_lines(b))
        return CACHE[key]
    if WIN and re.search(r'[:*?"<>|\x00-\x1f]', rel):  # 冒號：磁碟代號或隱藏的資料流
        raise ToolError("只能讀 list_files 列出的檔案")
    p = os.path.normpath(os.path.join(ROOT, rel))
    if real(p) != p or not p.startswith(ROOT + os.sep) or any(x.startswith(".") or x.lower() in OWN for x in p[len(ROOT) + 1:].split(os.sep)):
        raise ToolError("只能讀 list_files 列出的檔案")
    return read_host(ROOT, p, rel)


def remember(key, res):
    if len(CACHE) >= 20:
        CACHE.pop(next(iter(CACHE)))
    CACHE[key] = res


def read_host(root, p, rel):
    if real(p) != p or not p.startswith(root + os.sep):
        raise ToolError("只能讀 list_files 列出的檔案")
    try:
        f = win_file.open_exact(p) if WIN else os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb")
    except OSError:
        raise ToolError(f"沒有這個檔案：{rel[:100]}")
    with f:
        st = os.fstat(f.fileno())
        if WIN and win_file.hidden(os.path.basename(p), st):
            raise ToolError("只能讀 list_files 列出的檔案")
        if not stat.S_ISREG(st.st_mode) or st.st_nlink > 1:
            raise ToolError("這不是一般檔案，不能讀")
        if st.st_size > MAX_DOC:
            raise ToolError("檔案超過 30 MB，不能讀")
        key = (p, st.st_ino, st.st_size, st.st_mtime_ns)
        if key in CACHE:
            return CACHE[key]
        b = f.read(MAX_DOC + 1)
    res = to_lines(b)
    remember(key, res)
    return res


def to_lines(b):
    if b[:4] in (b"PK\3\4", b"\xd0\xcf\x11\xe0") or b[:1024].lstrip().startswith(b"%PDF"):
        return document(b)
    if len(b) > MAX_SIZE:
        raise ToolError("文字檔超過 5 MB，不能讀")
    if b"\0" in b[:4096]:
        raise ToolError("不支援這種檔案，只能讀文字檔、PDF、Word（.docx）、Excel（.xlsx）")
    for enc in ("utf-8-sig", "cp950"):
        try:
            return b.decode(enc).splitlines(), []
        except UnicodeDecodeError:
            pass
    return b.decode("utf-8", "replace").splitlines(), []


def document(b):  # 另開程序解析，壞檔或超大檔不會拖垮這裡
    try:
        r = subprocess.run([sys.executable, "-I", DOC], input=b, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=40)
        d = json.loads(r.stdout)
    except subprocess.TimeoutExpired:
        raise ToolError("檔案太複雜，讀取逾時")
    except ValueError:
        raise ToolError("檔案太大或格式不正常，不能讀")
    if "error" in d:
        raise ToolError(d["error"])
    return d["lines"], d["notes"]


def list_files(a):
    out, want = [], str(a.get("contains") or "").lower()
    for rel in walk():
        if want in rel.lower():
            i = ff.scan()["files"].get(rel) if AUTO and rel.startswith(ff.PREFIX + "/") else None
            st = None if i else os.lstat(os.path.join(ROOT, rel))
            size, mt = (i["size"], i["mtime"]) if i else (st.st_size, st.st_mtime)
            out.append({"path": rel, "bytes": size, "modified": time.strftime("%Y-%m-%d %H:%M", time.localtime(mt))})
    return {"count": len(out), **({"places": ff.scan()["places"]} if AUTO and not want else {}), "files": out[:150], **({"note": "只列前 150 個，請用 contains 縮小範圍"} if len(out) > 150 else {})}


def read_file(a):
    (lines, notes), start, out, size = load(a.get("path")), max(1, int(a.get("startLine") or 1)), [], 0
    extra = {"note": "；".join(notes)} if notes else {}
    for i, l in enumerate(lines[start - 1:], start):
        l = f"{i}: {l[:2000]}"
        size += len(l) + 1
        if out and size > MAX_CHARS:
            return {"path": a["path"], "totalLines": len(lines), "nextLine": i, **extra, "text": "\n".join(out)}
        out.append(l)
    return {"path": a["path"], "totalLines": len(lines), **extra, "text": "\n".join(out)}


def search_files(a):
    t = re.sub(r"\s", "", str(a.get("text") or "")).lower()  # PDF 常在字中間多空白，比對時都去掉
    if not t:
        raise ToolError("要給搜尋文字")
    hits, bad, end = [], [], time.time() + SEARCH_SECONDS
    res = {"hits": hits}
    for rel in walk():
        if time.time() > end:
            res["note"] = "時間到，後面的檔案沒有搜尋到"
            break
        try:
            lines, _ = load(rel)
        except ToolError as e:
            bad.append(f"{rel}：{e}")
            continue
        for i, l in enumerate(lines, 1):
            if t in re.sub(r"\s", "", l).lower():
                hits.append({"path": rel, "line": i, "text": l[:300]})
                if len(hits) >= 40:
                    res["note"] = "只列前 40 筆"
                    break
        if len(hits) >= 40:
            break
    if bad:
        res["notSearched"] = bad[:20]
    return res


def call(p):
    name, args, err, res = p.get("name"), p.get("arguments") or {}, None, None
    try:
        fn = {"list_files": list_files, "read_file": read_file, "search_files": search_files}.get(name)
        if not fn:
            raise ToolError(f"沒有這個工具：{name}")
        res = fn(args)
    except ToolError as e:
        err = str(e)
    except Exception as e:
        err = f"工具內部錯誤：{type(e).__name__}"
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps({"t": time.time(), "tool": name, "args": args, "ok": err is None}, ensure_ascii=False) + "\n")
    return {"content": [{"type": "text", "text": err or json.dumps(res, ensure_ascii=False)}], "isError": err is not None}


for line in sys.stdin.buffer:
    try:
        m = json.loads(line)
    except ValueError:
        continue
    if "id" not in m or "method" not in m:
        continue
    k, rep = m["method"], {"jsonrpc": "2.0", "id": m["id"]}
    if k == "initialize":
        rep["result"] = {"protocolVersion": (m.get("params") or {}).get("protocolVersion", "2025-06-18"),
                         "capabilities": {"tools": {}}, "serverInfo": {"name": "files", "version": "0.1.0"}}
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
