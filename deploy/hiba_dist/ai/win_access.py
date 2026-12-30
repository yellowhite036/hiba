"""Windows 專用：系統管理員勾選要給 AI 讀的資料夾和 SQLite 資料庫（由 ai_access.ps1 呼叫）。
AI 只看這裡記下的項目：access.json（資料夾）和 databases.json（資料庫），兩個檔案 AI 都不能改。
  win_access.py scan            找出執行中的系統用到的資料庫和文件資料夾（只找不開放），輸出 JSON
  win_access.py check 路徑       這個資料夾可不可以開放
  win_access.py add-db 路徑 | remove-db 名稱 | list-db"""
import json, os, re, sys, time

import find_files as F
import win_file

ACCESS = os.environ.get("AI_ACCESS", "")
DOCS = F.EXT + ("txt",)
SECONDS = 45


def norm(p):
    return os.path.normcase(os.path.abspath(p)).rstrip("\\")


def env(n):
    return norm(os.environ[n]) if os.environ.get(n) else None


def under(p, top):
    return p == top or p.startswith(top + "\\")


def refuse(path):
    """不能開放的原因；可以開放就回 None"""
    if not re.fullmatch(r"[A-Za-z]:\\.*", path):
        return "只能用這台電腦的資料夾，例如 D:\\ERP\\報表"
    p = norm(path)
    if not os.path.isdir(p) or os.path.normcase(os.path.realpath(p)).rstrip("\\") != p:
        return "找不到這個資料夾，或它是捷徑"
    if len(p) < 3:
        return "不能開放整個磁碟，請選裡面的資料夾"
    keep = [x for x in map(env, ("SystemRoot", "ProgramData", "ProgramFiles", "ProgramFiles(x86)")) if x]
    users = os.path.dirname(env("PUBLIC") or "c:\\users\\public")
    if any(under(k, p) for k in keep + [users]) or os.path.dirname(p) == users:
        return "範圍太大，請選更裡面的資料夾"
    if under(p, keep[0]):
        return "這是 Windows 的資料夾"
    own = [x for x in (env("HIBA_PROGRAM"), env("HIBA_DATA"), env("AI_DIR")) if x]
    if any(under(p, o) or under(o, p) for o in own):
        return "這是 HiBA 自己的資料夾"
    if under(p, users) and "appdata" in p.split("\\"):
        return "這裡有瀏覽器和程式的個人資料"
    if any(x.startswith(".") for x in p.split("\\")):
        return "這是隱藏的設定資料夾"
    return None


def config():
    try:
        with open(ACCESS, encoding="utf-8-sig") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def docs(root, limit, end=None):
    """→ [(相對路徑, 完整路徑, stat)]，隱藏檔、連結和名稱像密碼的不列"""
    n = 0
    for d, dirs, files in os.walk(root):
        dirs[:] = sorted(x for x in dirs if not x.startswith((".", "$")) and not win_file.linked(os.path.join(d, x)) and not hidden(os.path.join(d, x)))
        if end and time.monotonic() > end:
            return
        for f in sorted(files):
            p = os.path.join(d, f)
            rel = os.path.relpath(p, root).replace("\\", "/")
            if f.rsplit(".", 1)[-1].lower() not in DOCS or f.startswith(".") or F.SECRET.search(rel):
                continue
            try:
                st = os.lstat(p)
            except OSError:
                continue
            if win_file.hidden(f, st):
                continue
            n += 1
            if n > limit:
                return
            yield rel, p, st


def hidden(p):
    try:
        return bool(os.lstat(p).st_file_attributes & 6)
    except OSError:
        return True


def folders():
    """給 files_mcp.py：管理員指定的資料夾裡的文件，格式和 find_files.scan() 相同"""
    files, places = {}, []
    for x in config().get("folders") or []:
        root = os.path.realpath(x["path"])
        n = 0
        if not refuse(x["path"]):
            for rel, p, st in docs(root, F.MAX_FILES - len(files)):
                files[f"{F.PREFIX}/{x['name']}/{rel}"] = {"root": root, "path": p, "size": st.st_size, "mtime": int(st.st_mtime)}
                n += 1
        places.append({"system": x["name"], "where": x["path"] if n else "還沒有文件，或讀不到", "files": n})
    return files, places


def processes():
    """執行中的程式的執行檔"""
    import ctypes
    from ctypes import wintypes as w
    k, ps = ctypes.WinDLL("kernel32", use_last_error=True), ctypes.WinDLL("psapi", use_last_error=True)
    k.OpenProcess.restype = w.HANDLE
    k.OpenProcess.argtypes = [w.DWORD, w.BOOL, w.DWORD]
    k.CloseHandle.argtypes = [w.HANDLE]
    k.QueryFullProcessImageNameW.argtypes = [w.HANDLE, w.DWORD, w.LPWSTR, ctypes.POINTER(w.DWORD)]
    ids, got, out = (w.DWORD * 8192)(), w.DWORD(), set()
    ps.EnumProcesses(ids, ctypes.sizeof(ids), ctypes.byref(got))
    for pid in ids[:got.value // 4]:
        h = k.OpenProcess(0x1000, False, pid)
        if not h:
            continue
        buf, n = ctypes.create_unicode_buffer(32768), w.DWORD(32768)
        if k.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(n)):
            out.add(buf.value)
        k.CloseHandle(h)
    return out


def scan(extra=()):
    """從執行中的程式找它的資料夾，再看同名的 ProgramData；只列出來，不開放"""
    import lite_db as L
    end, roots = time.monotonic() + SECONDS, {}
    data = os.environ.get("ProgramData", "C:\\ProgramData")
    for exe in list(processes()) + list(extra):
        d = os.path.dirname(exe)
        while os.path.basename(d).lower() in ("bin", "sbin", "app", "server", "x64", "win64", "scripts", "dist", "build"):
            d = os.path.dirname(d)
        if len(d) > 3 and not refuse(d):
            roots.setdefault(d, os.path.basename(exe))
            for v in (os.path.basename(d), os.path.basename(os.path.dirname(d))):
                q = os.path.join(data, v)
                if v and os.path.isdir(q) and not refuse(q):
                    roots.setdefault(q, os.path.basename(exe))
    dbs, places = {}, []
    tops = [r for r in sorted(roots) if not any(r != o and under(norm(r), norm(o)) for o in roots)]
    for r in tops:
        for d, dirs, fs in os.walk(r):
            if time.monotonic() > end:
                break
            dirs[:] = [x for x in dirs if not x.startswith((".", "$")) and x.lower() not in F.SKIP_DIR and d[len(r):].count("\\") < 5 and not win_file.linked(os.path.join(d, x))]
            for f in fs:
                p = os.path.realpath(os.path.join(d, f))
                if f.lower().endswith(L.EXTS) and not F.SECRET.search(f) and L.real(p):
                    dbs[p] = roots[r]
        n = sum(1 for _ in docs(r, 500, end))
        if n:
            places.append({"path": r, "program": roots[r], "files": n})
    known = {norm(c["path"]) for c in __import__("db_access").load().values() if c.get("path")}
    info = lambda p: {"size": os.path.getsize(p), "modified": time.strftime("%Y-%m-%d %H:%M", time.localtime(os.path.getmtime(p)))}
    return {"databases": [{"path": p, "program": x, "added": norm(p) in known, **info(p)} for p, x in sorted(dbs.items())], "folders": places, "complete": time.monotonic() < end}


def main():
    import db_access as A, lite_db as L
    sys.stdout.reconfigure(encoding="utf-8")
    a = sys.argv[1:]
    if a[:1] == ["scan"]:
        res = scan(a[1:])
    elif a[:1] == ["check"] and len(a) == 2:
        res = {"path": os.path.realpath(a[1]), "refused": refuse(a[1])}
    elif a[:1] == ["add-db"] and len(a) == 2:
        p = os.path.realpath(a[1])
        bad = refuse(os.path.dirname(p))
        if bad or not L.real(p):
            raise SystemExit(bad or "這不是 SQLite 資料庫，或它是捷徑")
        have = {n: norm(c.get("path") or "") for n, c in A.load().items()}
        stem = re.sub(r"[/\\\s]+", "_", os.path.splitext(os.path.basename(p))[0])
        name = next((n for n, q in have.items() if q == norm(p)), None)
        names = [stem, re.sub(r"\s+", "_", os.path.basename(os.path.dirname(p))) + "-" + stem] + [f"{stem}-{i}" for i in range(2, 99)]
        name = name or next(n for n in names if n not in have)
        n = A.grant({"system": name, "kind": "lite", "path": p, "cid": p})
        res = {"name": name, "tables": sum(n.values())}
    elif a[:1] == ["remove-db"] and len(a) == 2:
        d = A.load()
        res = {"removed": d.pop(a[1], None) is not None}
        A.save(d)
    elif a == ["list-db"]:
        res = [{"name": n, "path": c["path"], "tables": len(c["tables"])} for n, c in A.load().items()]
    else:
        raise SystemExit(__doc__)
    print(json.dumps(res, ensure_ascii=False))


if __name__ == "__main__":
    main()
