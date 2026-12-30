#!/usr/bin/env python3
"""從正在執行的系統反查它把文件放在哪裡（不寫死路徑）。只列文件類檔案，只讀不寫。
1. Docker：每個容器掛載的資料夾，加上沒有掛載、直接存在容器裡的新檔案（資料庫、區塊鏈等容器除外），透過容器讀取
   Odoo 的附件檔名是雜湊值，從它自己的資料庫查原始檔名
2. 一般程式：正在聽網路埠的程式所在的資料夾
單獨執行 python3 find_files.py 會列出找到什麼。"""
import calendar, json, os, re, stat, subprocess, time
from concurrent.futures import ThreadPoolExecutor

HOME = os.path.realpath(os.path.expanduser("~"))
PREFIX = "系統檔案"
EXT = ("pdf", "docx", "xlsx", "csv", "doc", "xls")
SECRET = re.compile(r"passw|passwd|secret|credential|token|apikey|api_key|private.?key|密碼|金鑰|憑證", re.I)
SKIP_DIR = {"node_modules", "vendor", "site-packages", "dist-packages", "doctemplates", "templates", "__pycache__", "tests", "test",
            "cache", "tmp", "temp", "sessions", "backup", "backups", "admin"}
SKIP_IMAGE = re.compile(r"mysql|mariadb|postgres|redis|mongo|memcached|rabbitmq|elasticsearch|opensearch|minio|besu|geth|traefik", re.I)
SKIP_HOME = {"HiBA", "hiba_dist", "besu", "ai_erp", "ai_files"}
USER_DIRS = {"Desktop", "Documents", "Downloads", "Pictures", "Music", "Videos", "Public", "Templates", "snap"}
BASES = ("/opt", "/srv", "/data", "/mnt", "/media", "/var/www", "/var/lib/odoo")
MAX_FILES, MAX_BYTES, FRESH = 5000, 30 * 1024 * 1024, 60
CACHE = {"t": 0, "files": {}, "places": []}


# 在 Odoo 容器內執行：用它自己的設定連資料庫，只查附件的檔名（唯讀交易）
ODOO = r"""
import configparser, json, os, sys, psycopg2
c = configparser.ConfigParser(interpolation=None); c.read(os.environ.get("ODOO_RC") or "/etc/odoo/odoo.conf"); o = dict(c["options"]) if c.has_section("options") else {}
def v(k, e, d): x = o.get(k); return x if x and x != "False" else os.environ.get(e) or d
root = sys.argv[1]
for db in sorted(os.listdir(root)):
    try:
        k = psycopg2.connect(dbname=db, host=v("db_host", "HOST", "db"), port=v("db_port", "PORT", "5432"), user=v("db_user", "USER", "odoo"), password=v("db_password", "PASSWORD", "odoo"), connect_timeout=5)
        k.set_session(readonly=True); q = k.cursor()
        q.execute("select id, name, store_fname, coalesce(res_model,''), file_size, extract(epoch from write_date)::bigint from ir_attachment where type='binary' and store_fname is not null and res_field is null and coalesce(res_model,'') not in ('ir.ui.view','ir.module.module') and name ~* '[.](pdf|docx|xlsx|csv|doc|xls)$' order by id desc limit 3000")
        for x in q.fetchall():
            if os.path.isfile(os.path.join(root, db, x[2])): print(json.dumps([db, *x]))
    except Exception as e: print(json.dumps({"error": type(e).__name__}))
"""


def run(args, timeout=15, partial=False):
    try:
        p = subprocess.run(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return p.stdout if p.returncode == 0 or partial and p.returncode == 1 else None  # find 遇到沒權限的資料夾會回 1，找到的仍然有效


def wanted(rel):
    parts = rel.split("/")
    return (rel.rsplit(".", 1)[-1].lower() in EXT and not SECRET.search(rel) and "\n" not in rel
            and not any(x.startswith(".") or x.lower() in SKIP_DIR for x in parts[:-1]) and not parts[-1].startswith((".", "~$")))


def containers():
    ids = (run(["docker", "ps", "-q", "--no-trunc"]) or b"").decode().split()
    if not ids:
        return
    done = set()
    for c in json.loads(run(["docker", "inspect", *ids]) or b"[]"):
        if SKIP_IMAGE.search(c["Config"].get("Image", "")):
            continue
        labels = c["Config"].get("Labels") or {}
        name = labels.get("com.docker.compose.project") or c["Name"].strip("/")
        src = {m["Destination"].rstrip("/"): m.get("Source") for m in c.get("Mounts") or [] if m["Type"] in ("bind", "volume")}
        made = calendar.timegm(time.strptime(c["Created"][:19], "%Y-%m-%dT%H:%M:%S"))
        dests, image = sorted(src), c["Config"].get("Image", "").split("@")[0]
        dests = [d for d in dests if d.count("/") >= 1 and len(d) > 1 and not re.match(r"/(proc|sys|dev|etc|run|var/run)(/|$)", d)]
        dests = [d for d in dests if not any(d.startswith(o + "/") for o in dests)]  # 重疊的只留外層
        for d in dests:
            if src[d] not in done:  # 同一套系統常有好幾個容器共用一個資料夾，只列一次
                yield name, c["Id"], d, image, made
        done.update(src[d] for d in dests)
        yield name, c["Id"], None, image, made  # 沒有掛載的部分


def odoo_files(cid, store):
    out = run(["docker", "exec", cid, "python3", "-c", ODOO, store], 25)
    for l in (out or b"").decode("utf-8", "replace").splitlines():
        try:
            x = json.loads(l)
        except ValueError:
            continue
        if isinstance(x, list) and re.fullmatch(r"[0-9a-f]{2}/[0-9a-f]{40}", x[3]):
            db, i, fname, sf, model, size, mt = x
            rel = f"{db}/{model or '其他'}/{i}/{str(fname).replace('/', '_')}"
            if wanted(rel):
                yield rel, {"docker": cid, "path": f"{store}/{db}/{sf}", "size": int(size or 0), "mtime": int(mt or 0)}


def by_ext(cid, top, *cond):
    """在容器內列出文件 → [(完整路徑, 資訊)]；容器不能執行 find 時回 None"""
    names = []
    for e in EXT:
        names += ["-o", "-iname", "*." + e]
    out = run(["docker", "exec", cid, "find", top, *cond, "-type", "f", "(", *names[1:], ")", "-exec", "stat", "-c", "%s %Y %n", "{}", "+"], 25, True)
    if out is None:
        return None
    ms = (re.match(r"(\d+) (\d+) (/.*)$", l) for l in out.decode("utf-8", "replace").splitlines())
    return [(m[3], {"docker": cid, "path": m[3], "size": int(m[1]), "mtime": int(m[2])}) for m in ms if m]


def inside(cid, dests, created):
    """容器建立後才出現、又不在掛載資料夾裡的文件（映像自帶的範例不算）"""
    mins = str(max(1, int((time.time() - created) / 60) + 1))
    for p, info in by_ext(cid, "/", "-xdev", "(", "-path", "/proc", "-o", "-path", "/sys", "-o", "-path", "/usr", "-o", "-path", "/tmp", ")", "-prune", "-o", "-mmin", "-" + mins) or []:
        if wanted(p[1:]) and not re.match(r"/(dev|etc|run|var/run|tmp|usr)(/|$)", p) and not any(p.startswith(d + "/") for d in dests):
            yield p[1:], info


def look(cid, dest, dests, created):
    """一個容器的一個資料夾 → [(位置, [(路徑, 資訊)], 有沒有問題)]"""
    if dest is None:
        return [("容器內（沒有掛載的資料夾）", list(inside(cid, dests, created)), False)]
    if run(["docker", "exec", cid, "python3", "-c", "import psycopg2"]) is not None:  # 可能是 Odoo；filestore 的深度不一定
        out = run(["docker", "exec", cid, "find", dest, "-maxdepth", "6", "-type", "d", "-name", "filestore"], 15, True) or b""
        stores = [x for x in out.decode("utf-8", "replace").splitlines() if x.startswith(dest + "/")]
        if stores:
            return [(f"容器內 {st}（檔名由 Odoo 資料庫查出）", list(odoo_files(cid, st)), False) for st in stores]
    out = by_ext(cid, dest)
    items = [(p[1:], i) for p, i in out or [] if p.startswith(dest + "/") and wanted(p[len(dest) + 1:])]
    return [(f"容器內 {dest}", items, out is None)]


def listen_inodes():
    out = set()
    for f in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            for l in open(f).readlines()[1:]:
                p = l.split()
                if p[3] == "0A":
                    out.add(p[9])
        except OSError:
            pass
    return out


def usable(d):
    d = os.path.realpath(d)
    if d.startswith(HOME + "/"):
        rel = d[len(HOME) + 1:].split("/")
        return not any(x.startswith(".") for x in rel) and rel[0] not in SKIP_HOME and not (rel[0] in USER_DIRS and len(rel) == 1)
    return any(d.startswith(b + "/") or d == b == "/var/lib/odoo" for b in BASES) and "/." not in d


def programs():
    inodes, seen = listen_inodes(), set()
    for pid in filter(str.isdigit, os.listdir("/proc")):
        base, mine, dirs = f"/proc/{pid}", False, []
        try:
            args = open(base + "/cmdline", "rb").read().decode("utf-8", "replace").split("\0")
            if any("/.local/lib/ai_erp/" in a or os.path.basename(a) == "opencode" for a in args[:4]):
                continue  # 我們自己的程式
            mine = os.stat(base).st_uid == os.getuid()
            if mine:
                links = []
                for x in os.listdir(base + "/fd"):
                    try:
                        links.append(os.readlink(f"{base}/fd/{x}"))
                    except OSError:
                        pass
                if not any(l.startswith("socket:[") and l[8:-1] in inodes for l in links):
                    continue
            cwd = os.readlink(base + "/cwd") if mine else None
        except OSError:
            continue
        if cwd:
            dirs.append(cwd)
        for a in args[:12]:  # 別的帳號開的程式看不到工作資料夾，只能看啟動指令裡的路徑
            a = os.path.join(cwd or "/", a) if a and not a.startswith("-") else ""
            if a.count("/") >= 2 and os.path.isfile(a):
                d = os.path.dirname(os.path.realpath(a))
                if os.path.basename(d).lower() in ("bin", "sbin", "app", "src", "server", "backend", "dist", "build"):
                    d = os.path.dirname(d)
                dirs.append(d)
        for d in dirs:
            d = os.path.realpath(d)
            if d not in seen and os.path.isdir(d) and usable(d):
                seen.add(d)
    for d in sorted(seen):
        if not any(d.startswith(o + "/") for o in seen):
            yield os.path.basename(d), d


def scan():
    if time.time() - CACHE["t"] < FRESH:
        return CACHE
    if os.name == "nt":  # Windows 不自動開放，只看管理員勾選的資料夾
        import win_access
        files, places = win_access.folders()
        CACHE.update(t=time.time(), files=files, places=places)
        return CACHE
    files, places = {}, []

    def add(name, rel, info):
        v = f"{PREFIX}/{name}/{rel}"
        if v in files and files[v].get("docker") != info.get("docker"):  # 同一套系統的不同容器有同名檔案
            v = f"{PREFIX}/{name}/{info.get('docker', '')[:6]}/{rel}"
        if len(files) < MAX_FILES:
            files.setdefault(v, info)

    used = {}
    def unique(name, key):  # 不同位置同名時加編號
        name = re.sub(r"[/\s]+", "_", name)
        n, k = name, 2
        while used.setdefault(n, key) != key:
            n, k = f"{name}-{k}", k + 1
        return n

    jobs = list(containers())
    mounts = {}
    for _, cid, dest, _, _ in jobs:
        mounts.setdefault(cid, []).append(dest)
    with ThreadPoolExecutor(6) as pool:
        found = list(pool.map(lambda j: look(j[1], j[2], [d for d in mounts[j[1]] if d], j[4]), jobs))
    for (name, cid, dest, image, _), res in zip(jobs, found):
        name = unique(name, "docker:" + name)
        for where, items, bad in res:
            for rel, info in items:
                add(name, rel, info)
            if items or dest:
                places.append({"system": name, "product": image, "where": where, "files": len(items), **({"problem": "這個容器不能列出檔案"} if bad else {})})
    for name, root in programs():
        name, n = unique(name, root), 0
        for d, dirs, fs in os.walk(root):
            dirs[:] = sorted(x for x in dirs if not x.startswith(".") and x.lower() not in SKIP_DIR)
            for f in fs:
                p = os.path.join(d, f)
                rel = os.path.relpath(p, root)
                if n >= MAX_FILES or not wanted(rel):
                    continue
                try:
                    st = os.lstat(p)
                except OSError:
                    continue
                if stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and os.access(p, os.R_OK):
                    add(name, rel, {"root": root, "path": p, "size": st.st_size, "mtime": int(st.st_mtime)})
                    n += 1
        places.append({"system": name, "where": root, "files": n})
    busy = {p["system"] for p in places if p["files"]}
    kept, empty = [], set()
    for p in places:  # 空的資料夾不列；整套系統都沒有文件時才列一行
        if p["files"]:
            kept.append(p)
        elif p["system"] not in busy and p["system"] not in empty:
            empty.add(p["system"])
            kept.append({**p, "where": "還沒有文件"})
    places = kept
    CACHE.update(t=time.time(), files=files, places=places)
    return CACHE


def docker_read(info):
    """只讀掃描時列出的檔案；在容器內用 cat，最多 30 MB。"""
    if info["size"] > MAX_BYTES:
        return None
    return run(["docker", "exec", info["docker"], "cat", info["path"]], 30)


if __name__ == "__main__":
    s = scan()
    for p in s["places"]:
        print(f"{p['system']}{'（' + p['product'] + '）' if p.get('product') else ''}：{p['where']}，{p['files']} 個文件", p.get("problem", ""))
    for v in list(s["files"])[:60]:
        print("  ", v)
