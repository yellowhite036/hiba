#!/usr/bin/env python3
"""本機系統盤點（唯讀，只聽 127.0.0.1）：找出這台有哪些系統、認出種類，並代為登入讀取。

GET /catalog                                         這台找到的系統，以及可以讀的資料
GET /read?system=&object=[&status=&customer=&ref=&limit=&offset=]   讀資料（已整理欄位）
金鑰放 ~/.config/local_catalog/credentials.json（權限 600），只在這裡使用，不會出現在回應或 log。
"""
import collections, concurrent.futures, datetime, json, os, re, socket, stat, sys, threading, time, urllib.error, urllib.parse, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("CATALOG_PORT", "8311"))
CRED = os.path.expanduser("~/.config/local_catalog/credentials.json")
SKIP = {22, 25, 53, 111, 631, 2211, 2212, 4322, 8088, 8091, 8092, 8095, 8545, 8546, 30303, 8312, PORT}  # 系統服務、HiBA、Besu
ENV = os.path.expanduser("~/HiBA/env.json")
MAX_BODY = 30 * 1024 * 1024

# (種類, 名稱, 類別, 首頁或標頭要出現的特徵)
KNOWN = [
    ("dolibarr", "Dolibarr", "ERP", r"dolibarr"),
    ("odoo", "Odoo", "ERP", r"\bodoo\b"),
    ("erpnext", "ERPNext", "ERP", r"erpnext|frappe"),
    ("gauzy", "Ever Gauzy", "ERP", r"gauzy"),
    ("akaunting", "Akaunting", "會計", r"akaunting"),
]
CATEGORY = [("ERP", r"\berp\b"), ("MES", r"\bmes\b"), ("WMS", r"\bwms\b"), ("QMS", r"\bqms\b"), ("SCADA", r"\bscada\b")]


class Err(Exception):
    def __init__(self, code, msg):
        super().__init__(msg)
        self.code = code


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # 只跟到同一台、同一個埠，金鑰才不會被帶走
        a, b = urllib.parse.urlparse(req.full_url), urllib.parse.urlparse(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl) if a.netloc == b.netloc else None


OPEN = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect)


def get(url, headers=None, timeout=20, cap=MAX_BODY):
    with OPEN.open(urllib.request.Request(url, headers=headers or {}), timeout=timeout) as r:
        body = r.read(cap + 1)
        if len(body) > cap and cap == MAX_BODY:
            raise Err(502, "來源系統回傳太多資料")
        return r, body[:cap]


def ports():
    out = set()
    for f in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            for l in open(f).read().splitlines()[1:]:
                p = l.split()
                if p[3] == "0A":
                    out.add(int(p[1].rsplit(":", 1)[1], 16))
        except OSError:
            pass
    return sorted(out - SKIP)


def probe(port):
    url = f"http://127.0.0.1:{port}"
    try:
        r, body = get(url + "/", timeout=4, cap=60000)
        heads = str(r.headers)
    except urllib.error.HTTPError as e:
        body, heads = e.read(60000), str(e.headers)
    except Exception:
        return None  # 不是 HTTP 服務
    text = body.decode("utf-8", "replace")
    m = re.search(r"<title[^>]*>(.*?)</title>", text, re.S | re.I)
    title = re.sub(r"\s+", " ", m.group(1)).strip()[:80] if m else ""
    s = {"url": url, "port": port, "title": title, "kind": "unknown", "name": title or f"埠 {port} 的網頁服務", "category": "未知"}
    for kind, name, cat, pat in KNOWN:
        if re.search(pat, text + heads, re.I):
            s.update(kind=kind, name=name, category=cat)
            return s
    for cat, pat in CATEGORY:
        if re.search(pat, title, re.I):
            s["category"] = cat
            break
    return s


def day(v):
    try:
        n = int(float(v))
        return datetime.date.fromtimestamp(n).isoformat() if n > 0 else None
    except (TypeError, ValueError):
        return str(v)[:10] if v else None


def num(v):
    try:
        return round(float(v), 2)
    except (TypeError, ValueError):
        return None


class Dolibarr:
    PATH = "/api/index.php/"
    ORDER = {-1: "已取消", 0: "草稿", 1: "已確認", 2: "出貨中", 3: "已送達"}
    INVOICE = {0: "草稿", 1: "未付清", 2: "已付清", 3: "已作廢"}
    PROPOSAL = {0: "草稿", 1: "已送出", 2: "已簽回", 3: "未成交", 4: "已開發票"}
    OBJECTS = {"orders": ("銷售訂單", ORDER), "invoices": ("客戶發票", INVOICE), "proposals": ("報價單", PROPOSAL),
               "customers": ("客戶與廠商", None), "products": ("產品與服務", None)}

    def __init__(self, url, cred):
        self.url, self.cred = url, cred

    def all(self, path):
        out = []
        for page in range(50):
            try:
                _, b = get(f"{self.url}{self.PATH}{path}?limit=100&page={page}&sortfield=t.rowid", {self.cred["header"]: self.cred["value"]})
            except urllib.error.HTTPError as e:
                if e.code == 404:  # Dolibarr 沒有資料時回 404
                    return out
                raise Err(502, "登入被拒絕，金鑰無效或權限不足" if e.code in (401, 403) else f"來源系統回 HTTP {e.code}")
            rows = json.loads(b)
            out += rows
            if len(rows) < 100:
                return out
        raise Err(502, "資料超過 5000 筆，請縮小範圍")

    def rows(self, obj):
        if obj == "customers":
            return [{"ref": x.get("code_client") or x.get("code_fournisseur"), "name": x.get("name"), "town": x.get("town"),
                     "country": x.get("country_code"), "is_customer": str(x.get("client")) in ("1", "3"),
                     "is_supplier": str(x.get("fournisseur")) == "1"} for x in self.all("thirdparties")]
        if obj == "products":
            return [{"ref": x.get("ref"), "name": x.get("label"), "type": "服務" if str(x.get("type")) == "1" else "產品",
                     "price": num(x.get("price"))} for x in self.all("products")]
        names = {str(x.get("id")): x.get("name") for x in self.all("thirdparties")}
        label = self.OBJECTS[obj][1]
        out = []
        for x in self.all(obj):
            st = int(x.get("status") or x.get("statut") or 0)
            r = {"ref": x.get("ref"), "customer": names.get(str(x.get("socid"))), "date": day(x.get("date")),
                 "status": label.get(st, str(st)), "total": num(x.get("total_ttc"))}
            if obj == "invoices":
                r["remaining"] = num(x.get("remaintopay"))
            r["_lines"] = [{"product": l.get("product_label") or l.get("label") or re.sub(r"<[^>]+>", "", str(l.get("desc") or ""))[:60],
                            "qty": num(l.get("qty")), "total": num(l.get("total_ttc"))} for l in x.get("lines") or []]
            out.append(r)
        return out


READERS = {"dolibarr": Dolibarr}


def creds():
    try:
        if stat.S_IMODE(os.stat(CRED).st_mode) & 0o077:
            print("credentials.json 權限太寬，要 600，先不使用", file=sys.stderr, flush=True)
            return {}
        return json.load(open(CRED))
    except (OSError, ValueError):
        return {}


LOCK, CACHE = threading.Lock(), {"at": 0, "systems": {}}


def systems():
    with LOCK:
        if time.time() - CACHE["at"] > 60:
            with concurrent.futures.ThreadPoolExecutor(16) as ex:
                found = [s for s in ex.map(probe, ports()) if s]
            out = {}
            for s in found:
                base = s["kind"] if s["kind"] != "unknown" else f"port{s['port']}"
                out[base if base not in out else f"{base}-{s['port']}"] = s
            CACHE.update(at=time.time(), systems=out)
        return CACHE["systems"]


def registered():
    """這台在 HiBA 登記過的資料來源（只取名稱、位址和查詢名），以及系統現在有沒有開。"""
    try:
        conf = json.load(open(ENV, encoding="utf-8")).get("DataSources") or {}
    except (OSError, ValueError):
        return []
    out = []
    for name, d in conf.items():
        if not isinstance(d, dict) or not d.get("url"):
            continue
        u = urllib.parse.urlparse(d["url"])
        port = u.port or (443 if u.scheme == "https" else 80)
        if port in (PORT, 8312):
            continue
        try:
            socket.create_connection((u.hostname, port), 3).close()
            up = True
        except OSError:
            up = False
        out.append({"source": name, "port": port, "local": u.hostname in ("127.0.0.1", "localhost", "::1"),
                    "running": up, "queries": sorted(d.get("queries") or {})})
    return out


def catalog():
    c, out, reg = creds(), [], registered()
    for sid, s in systems().items():
        e = {"system": sid, "name": s["name"], "category": s["category"], "title": s["title"], "port": s["port"]}
        reader = READERS.get(s["kind"])
        src = next((r for r in reg if r["local"] and r["port"] == s["port"]), None)
        if src and not (reader and s["kind"] in c):
            src["name"], src["category"] = s["name"], s["category"]  # 已經有 HiBA 查詢，列在 sources
            continue
        if reader and s["kind"] in c:
            e["readable"] = True
            e["objects"] = [{"object": k, "內容": d, **({"status": list(m.values())} if m else {})} for k, (d, m) in reader.OBJECTS.items()]
        else:
            e["readable"] = False
            e["reason"] = "認得這套系統，但還沒輸入登入金鑰" if reader else "找到了，但還沒有讀取這套系統的方法"
        out.append(e)
    return {"systems": out, "sources": [{k: v for k, v in r.items() if k not in ("port", "local")} for r in reg]}


def read(q):
    sid, obj = q.get("system", ""), q.get("object", "")
    s = systems().get(sid)
    if not s:
        raise Err(404, f"這台沒有系統 {sid[:40]}")
    reader, c = READERS.get(s["kind"]), creds().get(s["kind"])
    if not reader or not c:
        raise Err(409, f"{s['name']} 目前還不能讀取")
    if obj not in reader.OBJECTS:
        raise Err(404, f"沒有這種資料。可用：{', '.join(reader.OBJECTS)}")
    rows = reader(s["url"], c).rows(obj)
    total = len(rows)
    labels = reader.OBJECTS[obj][1]
    if q.get("status"):
        if not labels or q["status"] not in labels.values():
            raise Err(400, f"status 可用：{', '.join(labels.values()) if labels else '這種資料沒有狀態'}")
        rows = [r for r in rows if r["status"] == q["status"]]
    if q.get("customer"):
        rows = [r for r in rows if q["customer"].lower() in str(r.get("customer") or r.get("name") or "").lower()]
    if q.get("ref"):
        rows = [r for r in rows if str(r.get("ref")).lower() == q["ref"].lower()]
    out = {"system": sid, "name": s["name"], "object": obj, "total": total, "matched": len(rows)}
    if labels:
        out["statusCounts"] = dict(collections.Counter(r["status"] for r in rows))
        out["sumTotal"] = round(sum(r["total"] or 0 for r in rows), 2)
        rows.sort(key=lambda r: -(r["total"] or 0))
        out["sortedBy"] = "total 由大到小"
    lim, off = max(1, min(int(q.get("limit") or 15), 60)), max(0, int(q.get("offset") or 0))
    page = [dict(r) for r in rows[off:off + lim]]
    for r in page:
        lines = r.pop("_lines", None)
        if q.get("ref") and lines is not None:
            r["lines"] = lines[:40]
    out.update(offset=off, returned=len(page), rows=page)
    return out


class H(BaseHTTPRequestHandler):
    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        try:
            if u.path == "/catalog":
                code, body = 200, catalog()
            elif u.path == "/read":
                code, body = 200, read(q)
            else:
                code, body = 404, {"error": "只有 /catalog 和 /read"}
        except Err as e:
            code, body = e.code, {"error": str(e)}
        except Exception as e:
            print(f"{type(e).__name__}: {e}", file=sys.stderr, flush=True)
            code, body = 502, {"error": f"讀取失敗：{type(e).__name__}"}
        b = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def log_message(self, fmt, *a):
        print(time.strftime("%m-%d %H:%M:%S"), fmt % a, flush=True)


if __name__ == "__main__":
    print(f"本機盤點 http://127.0.0.1:{PORT}/catalog", flush=True)
    ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
