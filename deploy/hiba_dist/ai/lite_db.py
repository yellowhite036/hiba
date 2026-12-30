"""SQLite：找出執行中的系統正在用的資料庫檔案，並以唯讀方式查詢。
SQLite 沒有帳號，所以授權的表和欄位由 db_access.py 記下來，查詢時交給 SQLite 的 authorizer 逐欄檢查，沒有列在裡面的一律拒絕。"""
import os, pathlib, re, sqlite3, stat, time
import find_files as F

EXTS = (".db", ".db3", ".sqlite", ".sqlite3")
FUNCS = {"count", "sum", "lower", "substr", "replace", "nullif", "coalesce", "trim", "julianday", "datetime", "like"}
SECONDS = {True: 15, False: 5}  # 查詢最多幾秒；不是 WAL 模式時，查詢中系統不能寫入，所以短一點
ISO = re.compile(r"\d{4}-\d\d-\d\d([ T]\d\d:\d\d(:\d\d(\.\d+)?)?)?(Z|[+-]\d\d:?\d\d)?")
TIMES = re.compile(r"(^|_)(ts|at|time|timestamp|date|day|epoch)$", re.I)


def real(p):
    """一般檔案、不是連結、開頭是 SQLite 格式、我們讀得到"""
    try:
        st = os.lstat(p)
        if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or os.path.realpath(p) != p:
            return False
        with open(p, "rb") as f:
            return f.read(16) == b"SQLite format 3\0"
    except OSError:
        return False


def opened():
    """正在聽網路埠的程式現在開著的檔案（資料庫可能不在程式的資料夾裡）"""
    inodes = F.listen_inodes()
    for pid in filter(str.isdigit, os.listdir("/proc")):
        base, links = f"/proc/{pid}", []
        try:
            if os.stat(base).st_uid != os.getuid():
                continue
            args = open(base + "/cmdline", "rb").read().decode("utf-8", "replace").split("\0")
            if any("/.local/lib/ai_erp/" in a or os.path.basename(a) == "opencode" for a in args[:4]):
                continue
            for x in os.listdir(base + "/fd"):
                try:
                    links.append(os.readlink(f"{base}/fd/{x}"))
                except OSError:
                    pass
        except OSError:
            continue
        if any(l.startswith("socket:[") and l[8:-1] in inodes for l in links):
            yield from (l for l in links if l.startswith("/") and not l.endswith(("-wal", "-shm", "-journal")))


def find(taken=()):
    """→ [{system, cid, kind, path}]；名稱用檔名，重複時加上資料夾名稱"""
    paths = {p for p in opened() if F.usable(os.path.dirname(p)) and not F.SECRET.search(p) and real(p)}
    for _, root in F.programs():
        for d, dirs, fs in os.walk(root):
            dirs[:] = [x for x in dirs if not x.startswith(".") and x.lower() not in F.SKIP_DIR and d[len(root):].count("/") < 4]
            paths |= {os.path.join(d, f) for f in fs if f.lower().endswith(EXTS) and not f.startswith(".") and not F.SECRET.search(f) and real(os.path.join(d, f))}
    out, names = [], set(taken)
    for p in sorted(paths):
        stem = re.sub(r"[/\s]+", "_", os.path.splitext(os.path.basename(p))[0])
        n, k = stem if stem not in names else f"{re.sub(r'[/ ]+', '_', os.path.basename(os.path.dirname(p)))}-{stem}", 2
        base = n
        while n in names:
            n, k = f"{base}-{k}", k + 1
        names.add(n)
        out.append({"system": n, "cid": p, "kind": "lite", "path": p, "maria": False})
    return out


def connect(path, allow=None):
    """唯讀開啟；給 allow（{表: 可看的欄位}）時，由 SQLite 檢查每個用到的表和欄位"""
    if not real(path):
        raise sqlite3.OperationalError("資料庫檔案不見了，或已經換成別的檔案")
    with open(path, "rb") as f:
        wal = f.read(20)[18:20] == b"\2\2"
    # WAL 模式而沒有 -wal 檔：系統目前沒有開著資料庫。唯讀帳號不能建立 -wal，改用不動任何檔案的方式開（run 會再確認讀的時候沒有變動）
    still = wal and not os.path.exists(path + "-wal")
    c = sqlite3.connect(pathlib.Path(path).as_uri() + ("?immutable=1" if still else "?mode=ro"), uri=True, timeout=3)
    c.text_factory = lambda b: b.decode("utf-8", "replace")
    c.execute("pragma query_only=on")
    c.execute("pragma trusted_schema=off")
    end = time.monotonic() + SECONDS[wal]
    c.set_progress_handler(lambda: time.monotonic() > end, 20000)
    if allow is not None:
        ok = {t.lower(): {x.lower() for x in cols} for t, cols in allow.items()}

        def check(action, a, b, db, inner):
            if action == sqlite3.SQLITE_SELECT:
                return sqlite3.SQLITE_OK
            if action == sqlite3.SQLITE_READ and inner is None:  # 欄位是空的：只數筆數，沒有讀內容
                t = (a or "").lower()
                return sqlite3.SQLITE_OK if t in ok and (not b or b.lower() in ok[t]) or not a else sqlite3.SQLITE_DENY
            if action == sqlite3.SQLITE_FUNCTION and (b or "").lower() in FUNCS:
                return sqlite3.SQLITE_OK
            return sqlite3.SQLITE_DENY
        c.set_authorizer(check)
    return c


def qi(n):
    return '"' + n.replace('"', '""') + '"'


def kind_of(t):
    """宣告的型別 → 查詢工具認得的型別"""
    t = (t or "").lower()
    return ("text" if re.search(r"char|text|clob|uuid", t) or not t else "boolean" if t.startswith("bool") else "date" if re.search(r"date|time", t) else
            "numeric" if "number" in t else "json" if "json" in t else t)


def columns(path):
    """→ {表: [(欄位, 型別)]}，只含一般資料表"""
    c = connect(path)
    try:
        out = {}
        for (t,) in c.execute("select name from sqlite_master where type='table' and name not like 'sqlite\\_%' escape '\\' and sql not like 'create virtual%' order by name").fetchall():
            out[t] = [(r[1], kind_of(r[2])) for r in c.execute(f"pragma table_info({qi(t)})")]
        return out
    finally:
        c.close()


def keys(path, tables):
    """→ (外鍵 [表,欄,對應表,對應欄], {表: 主鍵})。沒有宣告外鍵、但欄位名稱和另一張表的主鍵相同（sku、machine_id）也算"""
    c = connect(path)
    try:
        pk, links, seen = {}, [], set()
        for t in tables:
            k = [r[1] for r in c.execute(f"pragma table_info({qi(t)})") if r[5]]
            if len(k) == 1:
                pk[t] = k[0]
        for t in tables:
            fk = {}
            for r in c.execute(f"pragma foreign_key_list({qi(t)})"):
                fk.setdefault(r[0], []).append(r)
            for r in fk.values():
                to = next((x for x in tables if x.lower() == r[0][2].lower()), None)
                if len(r) == 1 and to and (r[0][4] or pk.get(to)):
                    links.append([t, r[0][3], to, r[0][4] or pk[to]]); seen.add((t, r[0][3]))
        for t in tables:
            for col in tables[t]:
                own = [x for x, k in pk.items() if k == col]
                if (t, col) not in seen and pk.get(t) != col and len(own) == 1 and col.lower() not in ("id", "rowid", "name", "code", "ref", "no", "number"):
                    links.append([t, col, own[0], col])
        return links, pk
    finally:
        c.close()


def real_type(c, t, col, typ):
    """SQLite 常把時間存成文字或整數，看實際的值才知道"""
    text = typ in ("text", "date")
    if not text and not (TIMES.search(re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", col)) and re.search("int|real|numeric", typ)):
        return typ
    v = [r[0] for r in c.execute(f"select v from (select {qi(col)} as v from {qi(t)} limit 2000) where v<>'' limit 20")]
    if v and all(isinstance(x, str) and ISO.fullmatch(x) for x in v):
        return "date"
    if v and TIMES.search(re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", col)) and all(isinstance(x, (int, float)) for x in v):
        for name, lo in (("date epoch", 946684800), ("date epochms", 946684800000)):
            if all(lo <= x < lo * 4.4 for x in v):
                return name
    if typ == "date" and v or not text:
        return typ if not text else "text"
    return "date" if text and not v and re.search(r"(_at|_date|_time)$", col, re.I) else typ


def mark(path):
    st = os.stat(path)
    return st.st_size, st.st_mtime_ns, os.path.exists(path + "-wal")


def run(path, allow, text):
    """→ [{欄名: 值}]"""
    for _ in range(3):
        before = mark(path)
        try:
            got = once(path, allow, text)
        except sqlite3.DatabaseError:
            if before[2] or mark(path) == before:
                raise
            continue
        if before[2] or mark(path) == before:  # 沒有 -wal 時，讀的期間檔案不能有變動
            return got
    raise sqlite3.OperationalError("資料正在變動，請再試一次")


def once(path, allow, text):
    c = connect(path, allow)
    try:
        cur = c.execute(text.rstrip().rstrip(";"))
        names = [d[0] for d in cur.description]
        return [{n: None if isinstance(v, bytes) else v for n, v in zip(names, r)} for r in cur.fetchmany(1000)]
    finally:
        c.close()
