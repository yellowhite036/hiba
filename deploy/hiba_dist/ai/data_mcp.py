#!/usr/bin/env python3
"""通用資料庫查詢 MCP 工具（stdio）。不認識任何特定系統：自己找資料庫、讀出資料表和欄位，由 AI 選表和條件，程式組查詢並計算。
只用 db_access.py 授權的唯讀帳號或表（SQLite）；AI 不能自己寫 SQL。"""
import json, os, re, sys, threading, time
from concurrent.futures import ThreadPoolExecutor
import sqlite3
import db_access as A, lite_db as L

LOG = os.path.expanduser("~/.local/state/files_mcp.log")  # 和檔案工具共用，問答網頁從這裡知道用了哪些資料
HINTS = os.path.join(os.path.dirname(os.path.realpath(__file__)), "data_hints.json")
MAX_CHARS, FRESH = 9000, 300
OPS = ["=", "!=", ">", ">=", "<", "<=", "contains", "empty", "not_empty"]
TOOLS = [
    {"name": "find_data", "description": "找出這台各系統（ERP、會計、工時等）的資料庫裡，哪些資料表和主題有關。問到筆數、金額、清單、庫存、狀態等現在的資料時先用這個。不給 keywords 會列出有哪些系統。",
     "inputSchema": {"type": "object", "properties": {
         "keywords": {"type": "array", "items": {"type": "string"}, "description": "英文單字，例如 [\"order\",\"sale\"]；資料表名稱多半是英文"},
         "system": {"type": "string", "description": "只找這個系統，用 find_data 列出的名稱"}}}},
    {"name": "describe_data", "description": "看一張資料表的欄位、欄位有哪些值、範例資料。查詢前先用這個，確認狀態和類型的值。",
     "inputSchema": {"type": "object", "required": ["system", "table"], "properties": {"system": {"type": "string"}, "table": {"type": "string"}}}},
    {"name": "query_data", "description": "查一張資料表。count、sum、groups 都由程式算好，直接引用，不要自己加總。欄位後面加 .name 可以取得對應的名稱，例如 partner_id.name。",
     "inputSchema": {"type": "object", "required": ["system", "table"], "properties": {
         "system": {"type": "string"}, "table": {"type": "string"},
         "where": {"type": "array", "description": "條件，全部都要符合", "items": {"type": "object", "required": ["column", "op"], "properties": {
             "column": {"type": "string"}, "op": {"type": "string", "enum": OPS}, "value": {"type": "string", "description": "日期可寫 2026-12-24，或用 = 2026-12 表示整個月"}}}},
         "columns": {"type": "array", "items": {"type": "string"}, "description": "要看的欄位；不給會自動挑"},
         "groupBy": {"type": "string", "description": "依這個欄位分組；日期欄位可加 :month 或 :year"},
         "sum": {"type": "string", "description": "要加總的數字欄位；也可以寫 數量 * 單價，或 結束時間 - 開始時間（得到小時）"},
         "orderBy": {"type": "string", "description": "例如 date_order desc"},
         "limit": {"type": "integer", "minimum": 1, "maximum": 50}, "offset": {"type": "integer", "minimum": 0}}}},
]
# 一般商業用語的同義字（不是針對某個系統）；鍵可以用中文問
SYN = {"order": "訂單 commande sale_order sales_order", "invoice": "發票 帳單 bill facture account_move document", "quotation": "報價 quote propal proposal estimate sale_order",
       "customer": "客戶 顧客 client partner societe contact organization_contact", "supplier": "供應商 廠商 vendor fournisseur partner societe contact",
       "product": "產品 商品 item produit article", "stock": "庫存 inventory quant warehouse bin stock_level", "payment": "付款 收款 paiement transaction",
       "employee": "員工 人員 user staff", "timesheet": "工時 time_log time_slot timelog task_time", "project": "專案 projet", "task": "任務 工作",
       "purchase": "採購 purchase_order commande_fournisseur", "account": "科目 帳戶", "company": "公司 organization", "line": "明細 item detail det",
       "pick": "揀貨 撿貨 picking", "receipt": "收貨 進貨 入庫 receiving", "work_order": "工單 製令 workorder", "inspection": "檢驗 quality_inspection", "ncr": "不合格 不良 nonconformance",
       "machine": "機台 設備 equipment", "alarm": "警報 告警 alert"}
NUM = re.compile(r"int|numeric|decimal|double|real|float|money", re.I)
DATE = re.compile(r"date|timestamp", re.I)
CAT = re.compile(r"(^|_)(status|state|statut|type|kind|docstatus|paid|paye|active|enabled|category|billable|source|result|level)$|^is_", re.I)
GONE = {"deleted_at", "deletedat"}


class ToolError(Exception):
    pass


CACHE, LOCK = {"t": 0, "s": {}}, threading.Lock()


def systems():
    """→ {名稱: 資料庫連線資訊}；一套系統有多個資料庫時，名稱加上資料庫名"""
    with LOCK:
        if time.time() - CACHE["t"] > 60:
            cred, out, no = A.load(), {}, []
            apps = {}
            ids = "" if os.name == "nt" else A.docker(["ps", "--format", '{{.Label "com.docker.compose.project"}}\t{{.Image}}'])[1]
            for l in ids.splitlines():
                p, _, img = l.partition("\t")
                if p and not re.search(r"mysql|mariadb|postgres|redis|nginx|mongo", img, re.I):
                    apps[re.sub(r"[/\s]+", "_", p)] = img.split("@")[0]
            for s in A.servers():
                c = A.mine(s, cred)
                if not c:
                    no.append(s["system"])
                    continue
                for db in c["databases"]:
                    n = s["system"] if len(c["databases"]) == 1 else f"{s['system']}/{db}"
                    old = CACHE["s"].get(n)
                    out[n] = old if old and old["cid"] == s["cid"] else {**s, "db": db, "password": c.get("password"), "allow": c.get("tables"), "pk": c.get("pk") or {}, "links": (c.get("links") or {}).get(db, []), "product": f"SQLite（{'/'.join(s['path'].replace(chr(92), '/').split('/')[-2:])}）" if s["kind"] == "lite" else apps.get(s["system"]) or apps.get(re.sub(r"-\d+$", "", s["system"]), "")}
            CACHE.update(t=time.time(), s=out, no=no)
        return CACHE["s"]


def system(name):
    s = systems().get(str(name or ""))
    if not s:
        raise ToolError(f"沒有這個系統：{str(name)[:60]}。可用：{'、'.join(systems()) or '（沒有已授權的系統）'}")
    return s


def sql(s, text):
    """用唯讀帳號執行，回傳每列一個 JSON"""
    if s["kind"] == "pg":
        args = ["exec", "-i", "-e", "PGPASSWORD", s["cid"], "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", A.USER, "-d", s["db"]]
        env, text = {"PGPASSWORD": s["password"]}, "set client_encoding='UTF8';\n" + text
    else:
        args = ["exec", "-i", "-e", "MYSQL_PWD", s["cid"], "sh", "-c", A.MY + '-u"$1" "$2" -N --raw --default-character-set=utf8mb4', "sh", A.USER, s["db"]]
        env, text = {"MYSQL_PWD": s["password"]}, ("set session max_statement_time=15" if s["maria"] else "set session max_execution_time=15000") + ";\n" + text
    try:
        rc, out, err = A.docker(args, text.encode(), env, 25)
    except Exception:
        raise ToolError("資料庫沒有回應，或查詢太久")
    if rc:
        m = re.search(r"ERROR[^\n]*", err)
        raise ToolError("資料庫不接受這個查詢：" + (m[0] if m else "連不上")[:200])
    return out.splitlines()


def rows(s, text):
    if s["kind"] == "lite":
        try:
            return L.run(s["path"], s["allow"], text)
        except sqlite3.Error as e:
            raise ToolError("查詢太久，請加條件縮小範圍" if "interrupt" in str(e) else f"資料庫不接受這個查詢：{str(e)[:160]}")
    return [json.loads(l) for l in sql(s, text) if l]


def q(s, name):
    if not A.SAFE.fullmatch(name):
        raise ToolError("欄位名稱不正確")
    c = "`" if s["kind"] == "my" else '"'
    return c + name + c


def lit(s, v):  # 值一律轉成十六進位，不會被當成指令
    h = str(v).encode("utf-8", "replace").hex()
    if s["kind"] == "lite":
        return f"cast(x'{h}' as text)"
    return f"convert_from(decode('{h}','hex'),'UTF8')" if s["kind"] == "pg" else f"convert(x'{h}' using utf8mb4)" if h else "''"


def text_of(s, e):
    if s["kind"] == "lite":
        return f"cast({e} as text)"
    return f"({e})::text" if s["kind"] == "pg" else f"convert({e} using utf8mb4)"


def day(s, e, part):
    """日期 → 年、月或日的文字"""
    if s["kind"] == "lite":
        return f"substr({e},1,{ {'year': 4, 'month': 7, 'day': 10}[part] })"
    pg, my = {"month": ("YYYY-MM", "%Y-%m"), "year": ("YYYY", "%Y"), "day": ("YYYY-MM-DD", "%Y-%m-%d")}[part]
    return f"to_char({e},'{pg}')" if s["kind"] == "pg" else f"date_format({e},'{my}')"


def lite_schema(s):
    """授權時記下的表和欄位，去掉現在已經不存在或規則不再開放的"""
    try:
        now = A.L.columns(s["path"])
        c = L.connect(s["path"], s["allow"])
        try:
            return {t: {n: L.real_type(c, t, n, typ) for n, typ in cols if n in s["allow"][t] and n in A.visible(t, cols)} for t, cols in now.items() if t in s["allow"] and A.visible(t, cols)}
        finally:
            c.close()
    except sqlite3.Error as e:
        raise ToolError(f"讀不到資料庫：{str(e)[:160]}")


def schema(s):
    """唯讀帳號看得到的表和欄位（沒授權的在這裡就不存在）→ {表: {欄位: 型別}}，並找出欄位之間的關聯"""
    with LOCK:
        if time.time() - s.get("at", 0) < FRESH:
            return s["tables"]
        me = "current_schema()" if s["kind"] == "pg" else "database()"
        cat = (lambda *c: "||chr(9)||".join(c)) if s["kind"] == "pg" else (lambda *c: f"concat_ws(char(9),{','.join(c)})")
        t = lite_schema(s) if s["kind"] == "lite" else {}
        for l in [] if s["kind"] == "lite" else sql(s, f"select {cat('table_name', 'column_name', 'data_type')} from information_schema.columns where table_schema={me} order by table_name,ordinal_position"):
            a = l.split("\t")
            if len(a) == 3 and A.allowed_table(a[0]) and A.allowed_column(*a):
                t.setdefault(a[0], {})[a[1]] = a[2]
        if s["kind"] == "pg":
            fk = ("select c.conrelid::regclass::text||chr(9)||a.attname||chr(9)||c.confrelid::regclass::text||chr(9)||b.attname from pg_constraint c"
                  " join pg_attribute a on a.attrelid=c.conrelid and a.attnum=c.conkey[1] join pg_attribute b on b.attrelid=c.confrelid and b.attnum=c.confkey[1]"
                  " where c.contype='f' and array_length(c.conkey,1)=1")
        ref = {}
        for a in [[x.strip('"') for x in l.split("\t")] for l in sql(s, fk)] if s["kind"] == "pg" else s["links"]:
            if len(a) == 4 and a[1] in t.get(a[0], {}) and a[3] in t.get(a[2], {}):
                ref[(a[0], a[1])] = (a[2], a[3])
        first = {}
        for n in t:
            first[A.WORD(n).split("_")[0]] = first.get(A.WORD(n).split("_")[0], 0) + 1
        top = max(first, key=first.get) if first else ""
        s["prefix"] = top + "_" if len(t) > 5 and first[top] > 0.8 * len(t) else "tab" if sum(n.startswith("tab") for n in t) > 0.8 * len(t) else ""
        short = {bare(s, n): n for n in t}
        for n, cols in t.items():  # 沒有外鍵的資料庫，用欄位名稱推測：contact_id → contacts
            for c in cols:
                m = re.fullmatch(r"(?:fk_(\w+)|(\w+)_id)", A.WORD(c))
                if m and (n, c) not in ref:
                    x = m[1] or m[2]
                    for guess in (x, x + "s", x[:-1] + "ies", x + "es"):
                        k = short.get(guess)
                        key = next((p for p in ("id", "rowid") if k and p in t[k]), None)
                        if key:
                            ref[(n, c)] = (k, key)
                            break
                    else:  # 縮寫：fk_soc → societe，只有一張表符合時才算
                        k = [y for y in short if len(x) >= 3 and y.startswith(x) and "_" not in y]
                        key = next((p for p in ("id", "rowid") if len(k) == 1 and p in t[short[k[0]]]), None)
                        if key:
                            ref[(n, c)] = (short[k[0]], key)
        ref = {k: v for k, v in ref.items() if t[k[0]][k[1]] == t[v[0]][v[1]] or NUM.search(t[k[0]][k[1]]) and NUM.search(t[v[0]][v[1]])}  # 型別不同就不是關聯
        s.update(tables=t, ref=ref, at=time.time())
        return t


def bare(s, t):
    w = A.WORD(t)
    return w[len(s["prefix"]):].lstrip("_") if s["prefix"] and w.startswith(s["prefix"]) else w


def table(s, name):
    t, name = schema(s), str(name or "")
    if name in t:
        return name
    low = {x.lower(): x for x in t} | {bare(s, x): x for x in t}
    if A.WORD(name) in low or name.lower() in low:
        return low.get(name.lower()) or low[A.WORD(name)]
    raise ToolError(f"沒有這張表，或沒有開放：{name[:60]}。先用 find_data 找")


def col(s, t, name):
    cols = schema(s)[t]
    if name in cols:
        return name
    m = [c for c in cols if A.WORD(c) == A.WORD(name)]
    if not m:
        raise ToolError(f"{t} 沒有欄位 {str(name)[:60]}，或沒有開放。欄位有：{', '.join(cols)[:1500]}")
    return m[0]


class Query:
    """收集需要連接的表"""
    def __init__(self, s, t):
        self.s, self.t, self.joins, self.alias = s, t, [], {}

    def join(self, alias, t, c):
        k = (alias, c)
        if k not in self.alias:
            rt, rc = self.s["ref"][(t, c)]
            a = self.alias[k] = f"r{len(self.alias)}"
            self.joins.append(f" left join {q(self.s, rt)} {a} on {a}.{q(self.s, rc)}={alias}.{q(self.s, c)}")
        return self.alias[k], self.s["ref"][(t, c)][0]

    def label(self, alias, t, depth=0):
        """這張表裡最像「名稱」的內容"""
        s, cols = self.s, schema(self.s)[t]
        w = {A.WORD(c): c for c in cols}
        for n in ("display_name", "full_name", "name", "employee_name", "label", "title", "nom"):
            if n in w:
                e = f"{alias}.{q(s, w[n])}"
                if cols[w[n]] == "jsonb":  # 多語言名稱
                    e = f"coalesce({e}->>'zh_TW',{e}->>'en_US',{e}::text)"
                return e
        for a, b in (("first_name", "last_name"), ("firstname", "lastname")):
            if a in w and b in w:
                x, y = f"{alias}.{q(s, w[a])}", f"{alias}.{q(s, w[b])}"
                return f"trim(coalesce({x},'')||' '||coalesce({y},''))" if s["kind"] == "lite" else f"trim(concat({x},' ',{y}))"
        if depth < 2:
            for c in sorted(cols, key=lambda c: len(c)):
                if (t, c) in s["ref"] and re.search(r"^(user|partner|contact|party|person|product_tmpl|employee|resource)_id$", A.WORD(c)) and s["ref"][(t, c)][0] != t:
                    a, rt = self.join(alias, t, c)
                    e = self.label(a, rt, depth + 1)
                    if e:
                        return e
        for n in ("login", "username", "ref", "number", "code"):
            if n in w:
                return f"{alias}.{q(s, w[n])}"

    def at(self, alias, t, c):
        """一個欄位的 SQL；SQLite 的時間統一成 2026-12-30 08:00:00 這種文字，沒有填的當成空的"""
        e, typ = f"{alias}.{q(self.s, c)}", schema(self.s)[t][c]
        if self.s["kind"] == "lite" and typ.startswith("date"):
            e = f"nullif(replace({e},'T',' '),'')" if typ == "date" else f"datetime({e}{'/1000' if typ.endswith('ms') else ''},'unixepoch','localtime')"
        return e

    def expr(self, name):
        """欄位或 欄位.name／欄位.另一欄 → (SQL, 型別, 正式名稱)"""
        s, name = self.s, str(name)
        m = re.fullmatch(r"\s*([\w .]+?)\s*([*-])\s*([\w .]+?)\s*", name)
        if m and name not in schema(s)[self.t]:  # 兩個欄位相減或相乘；日期相減得到小時
            (a, ta, na), (b, tb, nb) = self.expr(m[1]), self.expr(m[3])
            if m[2] == "-" and DATE.search(ta) and DATE.search(tb):
                e = f"(julianday({a})-julianday({b}))*24.0" if s["kind"] == "lite" else f"extract(epoch from ({a}-{b}))/3600.0" if s["kind"] == "pg" else f"timestampdiff(second,{b},{a})/3600.0"
                return e, "numeric", f"{na} - {nb}（小時）"
            if NUM.search(ta) and NUM.search(tb):
                return f"({a}{m[2]}{b})", "numeric", f"{na} {m[2]} {nb}"
            raise ToolError("只能用兩個數字欄位相減、相乘，或兩個時間欄位相減")
        head, _, tail = name.partition(".")
        c = col(s, self.t, head)
        if not tail:
            return self.at("t", self.t, c), schema(s)[self.t][c], c
        if (self.t, c) not in s["ref"]:
            if tail == "name":
                return f"t.{q(s, c)}", schema(s)[self.t][c], c
            raise ToolError(f"{c} 沒有對應到其他資料表，不能用 {name[:60]}")
        a, rt = self.join("t", self.t, c)
        if tail == "name" and "name" not in schema(s)[rt] or tail == "name" and schema(s)[rt]["name"] == "jsonb":
            e = self.label(a, rt)
            if e:
                return e, "text", f"{c}.name"
            if "name" not in schema(s)[rt]:  # 對應的表沒有名稱，就給編號
                return f"t.{q(s, c)}", schema(s)[self.t][c], c
        k = col(s, rt, tail)
        return self.at(a, rt, k), schema(s)[rt][k], f"{c}.{k}"


def condition(Q, w):
    s = Q.s
    if isinstance(w, str):
        m = re.fullmatch(r"\s*([\w .]+?)\s*(!=|>=|<=|=|>|<|contains)\s*'?(.*?)'?\s*", w)
        if not m:
            raise ToolError("where 要用 {column, op, value}")
        w = {"column": m[1], "op": m[2], "value": m[3]}
    if not isinstance(w, dict) or w.get("op") not in OPS:
        raise ToolError("where 的 op 只能是 " + " ".join(OPS))
    e, typ, _ = Q.expr(w.get("column"))
    op, v = w["op"], w.get("value")
    v = "true" if v is True else "false" if v is False else str("" if v is None else v).strip()
    if op in ("empty", "not_empty"):
        blank = f"({e} is null or {text_of(s, e)}='')"
        return blank if op == "empty" else f"not {blank}"
    if op == "contains":
        v = v.lower().replace("|", "||").replace("%", "|%").replace("_", "|_")
        like = f"'%'||{lit(s, v)}||'%'" if s["kind"] == "lite" else f"concat('%',{lit(s, v)},'%')"
        return f"lower({text_of(s, e)}) like {like} escape '|'"
    if v == "" or v.lower() == "null":
        return f"{e} is null" if op == "=" else f"{e} is not null"
    if DATE.search(typ):
        if re.fullmatch(r"\d{4}(-\d\d)?", v) and op in ("=", "!="):
            return f"{day(s, e, 'month' if len(v) == 7 else 'year')}{op}{lit(s, v)}"
        if not re.fullmatch(r"\d{4}-\d\d-\d\d([ T]\d\d:\d\d(:\d\d)?)?", v):
            raise ToolError("日期要寫成 2026-12-24，整個月用 = 2026-12")
        if s["kind"] == "lite":  # 文字比大小，兩邊取一樣的長度
            v = v.replace("T", " ")
            return f"substr({e},1,{len(v)}){op}{lit(s, v)}"
        return f"cast({e} as date){op}cast('{v}' as date)" if len(v) == 10 else f"{e}{op}cast('{v}' as {'timestamp' if s['kind'] == 'pg' else 'datetime'})"
    if typ == "boolean":
        if v.lower() not in ("true", "false", "t", "f", "1", "0", "yes", "no"):
            raise ToolError("這個欄位只能是 true 或 false")
        return f"{e}{op}{'true' if v.lower() in ('true', 't', '1', 'yes') else 'false'}"
    if NUM.search(typ):
        v = {"true": "1", "false": "0"}.get(v.lower(), v.replace(",", ""))
        if not re.fullmatch(r"-?\d{1,18}(\.\d{1,9})?", v):
            raise ToolError(f"{w['column']} 是數字欄位，不能和「{v[:30]}」比較；要用名稱請寫 {w['column']}.name")
        return f"{e}{op}{v}"
    return f"{text_of(s, e)}{op}{lit(s, v)}"


def base(Q, where):
    """共用條件：使用者的條件，加上自動略過已刪除的資料"""
    w, note = [condition(Q, x) for x in where], []
    gone = next((c for c in schema(Q.s)[Q.t] if A.WORD(c).replace("_", "") in {"deletedat"}), None)
    if gone and not any(gone in str(x) for x in where):
        w.append(f"t.{q(Q.s, gone)} is null")
        note.append("已刪除的資料不計算在內")
    return w, note


def select(Q, items, w, tail=""):
    s = Q.s
    f = f" from {q(s, Q.t)} t{''.join(Q.joins)}" + (" where " + " and ".join(w) if w else "")
    if s["kind"] != "my":
        named = f"select {','.join(f'{e} as ' + chr(34) + n.replace(chr(34), '') + chr(34) for n, e in items)}{f}{tail}"
        return named if s["kind"] == "lite" else f"select row_to_json(z) from ({named}) z;"
    inner = ",".join(f"{e} as c{i}" for i, (_, e) in enumerate(items))
    return f"select json_object({','.join(f'{lit(s, n)},c{i}' for i, (n, _) in enumerate(items))}) from (select {inner}{f}{tail}) z;"


def hint(s, t, c):
    """代碼的意思（data_hints.json），沒有就是空的"""
    try:
        d = json.load(open(HINTS, encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    for k, v in d.items():
        if isinstance(v, dict) and k in s["product"].lower():
            return (v.get(t) or {}).get(c) or (v.get("*") or {}).get(c) or {}
    return {}


def mean(s, t, c, v):
    h = hint(s, t, c)
    return {f"{k}（{h[k]}）" if k in h else k: n for k, n in v.items()} if v else v


def clean(r):
    out = {}
    for k, v in r.items():
        if v is None or v == "":
            continue
        out[k] = round(v, 4) if isinstance(v, float) else v[:200] + "…" if isinstance(v, str) and len(v) > 200 else v
    return out


def pick(Q):
    """沒指定欄位時，挑最有用的：編號、名稱、日期、狀態、金額數量、對應名稱"""
    s, cols, best = Q.s, schema(Q.s)[Q.t], []
    for i, c in enumerate(cols):
        w, typ = A.WORD(c), cols[c]
        ref = (Q.t, c) in s["ref"]
        sc = (100 if w in ("name", "ref", "number", "label", "title", "document_number", "invoice_number", "nom") else 95 if w in ("id", "rowid") or c == s["pk"].get(Q.t) else
              90 if CAT.search(w) and re.search(r"stat", w) else 85 if re.search(r"(amount_)?(grand_)?total(_ttc|_value)?$|^amount$", w) else
              80 if DATE.search(typ) and not re.search(r"creat|updat|modif|write|tms|delet|archiv", w) else 75 if w == "type" else
              72 if ref and re.search(r"partner|customer|contact|soc|supplier|employee|product|project|order|user_id", w) and not re.search(r"creat|updat|delet|write|invoice_id|shipping", w) else
              70 if re.search(r"customer|supplier|item_code|item_name", w) else 65 if re.search(r"^(qty|quantity|duration|price|reel|stock|actual_qty)", w) or w.endswith("_quantity") else
              60 if re.search(r"currency|description|email|phone", w) else 0)
        if sc:
            best.append((-sc, i, c + ".name" if ref else c))
    out, many = [], {}
    for sc, _, c in sorted(best):  # 同類欄位最多兩個，免得都是金額或狀態
        many[sc] = many.get(sc, 0) + 1
        if sc in (-100, -95) or many[sc] <= (3 if sc in (-72, -80) else 2):
            out.append(c)
    return out[:12] or list(cols)[:10]


def words(a):
    k = a.get("keywords") or a.get("query") or a.get("keyword") or []
    k = re.split(r"[,\s]+", k) if isinstance(k, str) else [str(x) for x in k]
    out = {}
    for x in k:
        x = A.WORD(x.strip())
        x = x[:-1] if len(x) > 4 and x.endswith("s") and not x.endswith("ss") else x
        if not x:
            continue
        for key, v in SYN.items():
            if x == key or any(x == y or y in x for y in v.split() if not y.isascii()):
                out[key] = 3
                for y in v.split():
                    if y.isascii():
                        out[y] = max(out.get(y, 0), 2)
        if x.isascii():
            out[x] = 3
    return out


def counts(s, names):
    """精確筆數；一張表數不了就略過"""
    u = " union all ".join(f"select {lit(s, n)} as n,count(*) as c from {q(s, n)}" for n in names)
    if not u:
        return {}
    if s["kind"] == "lite":
        return {r["n"]: r["c"] for r in rows(s, u)}
    return {r["n"]: r["c"] for r in rows(s, f"select {'row_to_json(z)' if s['kind'] == 'pg' else 'json_object(' + chr(39) + 'n' + chr(39) + ',n,' + chr(39) + 'c' + chr(39) + ',c)'} from ({u}) z;")}


def used(s):
    """有資料的表名（只看有沒有第一筆，大表也快）"""
    if time.time() - s.get("used_at", 0) > FRESH:
        names, out = list(schema(s)), []
        for i in range(0, len(names), 150):
            if s["kind"] == "lite":
                out += [r["n"] for r in rows(s, " union all ".join(f"select * from (select {lit(s, n)} as n from {q(s, n)} limit 1)" for n in names[i:i + 150]))]
                continue
            u = " union all ".join(f"(select {lit(s, n)} as n from {q(s, n)} limit 1)" for n in names[i:i + 150])
            out += [r["n"] for r in rows(s, f"select {'row_to_json(z)' if s['kind'] == 'pg' else 'json_object(' + chr(39) + 'n' + chr(39) + ',n)'} from ({u}) z;")]
        s.update(used=out, used_at=time.time())
    return s["used"]


def find_data(a):
    sys_, w = systems(), words(a)
    if a.get("system"):
        sys_ = {a["system"]: system(a["system"])}
    if not sys_:
        return {"systems": [], "note": "沒有已授權的資料庫", **({"notAuthorized": CACHE["no"]} if CACHE.get("no") else {})}
    if not w:
        return {"systems": [{"system": n, "product": s["product"]} for n, s in sys_.items()], **({"notAuthorized": CACHE["no"]} if CACHE.get("no") else {})}

    def one(item):
        n, s = item
        try:
            have, hit = set(used(s)), []
            for t in schema(s):
                b = bare(s, t)
                tok = [x[:-1] if len(x) > 4 and x.endswith("s") and not x.endswith("ss") else x for x in b.split("_")]
                sc = sum(v * (3 if "_".join(tok) == k else 1) for k, v in w.items() if set(k.split("_")) <= set(tok) or len(k) > 4 and k in b)
                if sc:
                    hit.append((-(sc * 4 - len(tok)), t))
            hit.sort()
            full = [t for _, t in hit if t in have][:8]
            c = counts(s, full)
            r = {"system": n, "product": s["product"], "tables": [{"table": t, "rows": c.get(t)} for t in full]}
            if not full:
                r["note"] = "相關的表都是空的" if hit else "沒有名稱相關的表"
                if a.get("system") or len(schema(s)) <= 40:
                    r["tablesWithData"] = [t for t in used(s)][:150]
            elif [t for _, t in hit if t not in have]:
                r["empty"] = [t for _, t in hit if t not in have][:5]
            return r
        except ToolError as e:
            return {"system": n, "product": s["product"], "error": str(e)}
    with ThreadPoolExecutor(5) as p:
        return {"systems": list(p.map(one, sys_.items())), **({"notAuthorized": CACHE["no"]} if CACHE.get("no") else {})}


def values(Q, c, w):
    e, typ, _ = Q.expr(c)
    r = rows(Q.s, select(Q, [("v", e), ("n", "count(*)")], w, f" group by {e} order by count(*) desc limit 13"))
    return None if len(r) > 12 else {str(x.get("v")): x["n"] for x in r}


def describe_data(a):
    s = system(a.get("system")); t = table(s, a.get("table"))
    cols, Q = schema(s)[t], Query(s, t)
    w, note = base(Q, [])
    cat = [c for c in cols if CAT.search(A.WORD(c)) and not DATE.search(cols[c])][:8]
    out = {"system": s["system"], "table": t, "rows": rows(s, select(Q, [("n", "count(*)")], w))[0]["n"]}
    with ThreadPoolExecutor(4) as p:
        vals = dict(zip(cat, p.map(lambda c: values(Query(s, t), c, w), cat)))
    show = []
    for c, typ in cols.items():
        kind = "數字" if NUM.search(typ) else "日期" if DATE.search(typ) else "是否" if typ == "boolean" else ""
        r = s["ref"].get((t, c))
        show.append(c + (f"（{kind}）" if kind and not r else "") + (f" → {r[0]}" if r else ""))
    out["columns"] = show[:90]
    if len(show) > 90:
        out["moreColumns"] = len(show) - 90
    out["values"] = {k: mean(s, t, k, v) for k, v in vals.items() if v}
    Q = Query(s, t)
    items = [(n, e) for e, _, n in (Q.expr(c) for c in pick(Q))]
    out["sample"] = [clean(r) for r in rows(s, select(Q, items, w, " limit 2"))]
    if note:
        out["note"] = note[0]
    if any(NUM.search(cols[c]) and re.search("stat", A.WORD(c)) and not hint(s, t, c) for c in out["values"]):
        out["note"] = "；".join(note + ["狀態是代碼，資料庫沒有寫意思；不確定時要說明，不要猜"])
    return out


def query_data(a):
    s = system(a.get("system")); t = table(s, a.get("table"))
    cols, where = schema(s)[t], a.get("where") or []
    if isinstance(where, str) and where.strip().startswith(("[", "{")):
        where = json.loads(where)
    where = where if isinstance(where, list) else [where]
    Q = Query(s, t)
    w, note = base(Q, where)
    out, head = {"system": s["system"], "table": t}, [("count", "count(*)")]
    total = None
    if a.get("sum"):
        total, typ, n = Q.expr(a["sum"])
        if not NUM.search(typ):
            raise ToolError(f"{n} 不是數字欄位，不能加總。數字欄位有：{', '.join(c for c in cols if NUM.search(cols[c]) and (t, c) not in s['ref'])[:800]}")
        head.append(("sum", f"sum({total})"))
    h = rows(s, select(Q, head, w))[0]
    out["count"] = h["count"]
    if total:
        out["sum"], out["sumOf"] = clean({"x": h.get("sum") or 0})["x"], a["sum"]
        cur = next((c for c in cols if re.fullmatch(r"currency(_id|_code)?|multicurrency_code", A.WORD(c))), None)
        if cur:
            Q2 = Query(s, t); w2, _ = base(Q2, where)
            e, _, _ = Q2.expr(cur + ".name" if (t, cur) in s["ref"] else cur)
            r = rows(s, select(Q2, [("v", e), ("n", f"sum(t.{q(s, col(s, t, a['sum']))})" if re.fullmatch(r"\w+", a["sum"]) else "count(*)")], w2, f" group by {e} limit 10"))
            r = [x for x in r if x.get("n")]
            known = [x for x in r if x.get("v")]
            if len(known) == 1:
                out["currency"] = known[0]["v"]
            elif len(known) > 1 and re.fullmatch(r"\w+", a["sum"]):
                out["sumByCurrency"] = {str(x.get("v")): x.get("n") for x in r}
                note.append("有多種幣別，sum 不能直接當總額，請分幣別回答")
    limit, off = max(1, min(int(a.get("limit") or 20), 50)), max(0, int(a.get("offset") or 0))
    if a.get("groupBy"):
        g, _, part = str(a["groupBy"]).partition(":")
        e, typ, n = Q.expr(g + ".name" if "." not in g and (t, col(s, t, g)) in s["ref"] else g)
        if part and DATE.search(typ):
            if part not in ("day", "month", "year"):
                raise ToolError("日期分組只能用 :day、:month、:year")
            e = day(s, e, part)
        keys = [e]
        items = [(n, e)]
        if n.endswith(".name") and "." not in g:  # 名稱可能重複，用編號分組才不會混在一起
            k, _, kn = Q.expr(g)
            items.insert(0, (kn, k)); keys.insert(0, k)
        rank = f"sum({total})" if total else "count(*)"
        out["groups"] = [clean(r) for r in rows(s, select(Q, items + head, w, f" group by {','.join(keys)} order by {'1' if part else rank + ' desc'} limit {limit} offset {off}"))]
        h = hint(s, t, n)
        for x in out["groups"]:
            if str(x.get(n)) in h:
                x["意思"] = h[str(x[n])]
        out["groupCount"] = rows(s, select(Q, [("n", "count(distinct " + (f"{keys[0]}" if len(keys) == 1 else keys[0]) + ")")], w))[0]["n"]
        if out["groupCount"] > off + len(out["groups"]):
            note.append(f"還有其他組，用 offset {off + limit} 繼續看")
    else:
        items = [(n, e) for e, _, n in (Q.expr(c) for c in (a.get("columns") or pick(Q))[:20])]
        order = ""
        if a.get("orderBy"):
            m = re.fullmatch(r"\s*([\w .]+?)(?:\s+(asc|desc))?\s*", str(a["orderBy"]), re.I)
            if not m:
                raise ToolError("orderBy 要寫成 欄位 desc")
            e = Q.expr(m[1])[0]
            order = f" order by {e} is null, {e} {(m[2] or 'asc').lower()}"
        else:
            k = next((c for c in cols if c in ("id", "rowid", "name")), s["pk"].get(t))
            order = f" order by t.{q(s, k)}" if k else ""
        got, size, page = rows(s, select(Q, items, w, f"{order} limit {limit} offset {off}")), 0, []
        for r in got:
            r = clean(r)
            size += len(json.dumps(r, ensure_ascii=False))
            if page and size > MAX_CHARS:
                break
            page.append(r)
        out["rows"] = page
        if off + len(page) < out["count"]:
            out["nextOffset"] = off + len(page)
            note.append("只列出一部分；總數看 count")
    st = next((c for n in ("status", "state", "fk_statut", "statut", "docstatus") for c in cols if A.WORD(c) == n and (t, c) not in s["ref"]), None)
    if st and out["count"] > 1 and a.get("groupBy") != st:
        Q3 = Query(s, t); w3, _ = base(Q3, where)
        v = values(Q3, st, w3)
        if v and len(v) > 1:
            out["statusCounts"] = {st: mean(s, t, st, v)}
    kind = next((c for n in ("type", "move_type", "invoice_type", "document_type", "kind") for c in cols if A.WORD(c) == n and (t, c) not in s["ref"]), None)
    if kind and out["count"] > 1 and not str(a.get("groupBy") or "").startswith(kind) and not any(kind in str(x) for x in where):  # 發票和折讓單常放在同一張表，合計沒有意義
        Q4 = Query(s, t); w4, _ = base(Q4, where)
        e, extra = Q4.expr(kind)[0], [("sum", f"sum({Q4.expr(a['sum'])[0]})")] if a.get("sum") else []
        r = rows(s, select(Q4, [("v", e), ("count", "count(*)"), *extra], w4, f" group by {e} order by count(*) desc limit 13"))
        if 1 < len(r) < 13:
            h = hint(s, t, kind)
            out["byType"] = [clean({kind: f"{x['v']}（{h[str(x['v'])]}）" if str(x.get("v")) in h else x.get("v"), "count": x["count"], "sum": x.get("sum")}) for x in r]
            note.append(f"這裡混了 {len(r)} 種 {kind}，回答時照 byType 分開說，不要只給合計")
    if note:
        out["note"] = "；".join(note)
    return out


def call(p):
    name, args, err, res = p.get("name"), p.get("arguments") or {}, None, None
    try:
        fn = {"find_data": find_data, "describe_data": describe_data, "query_data": query_data}.get(name)
        if not fn:
            raise ToolError(f"沒有這個工具：{name}")
        res = fn(args)
    except ToolError as e:
        err = str(e)
    except Exception as e:
        err = f"工具內部錯誤：{type(e).__name__}"
        print(repr(e), file=sys.stderr, flush=True)
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    rec = {"t": time.time(), "tool": name, "args": args, "ok": err is None}
    if name in ("query_data", "describe_data") and res:
        rec["source"] = f"資料庫/{res['system']}/{res['table']}"
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    return {"content": [{"type": "text", "text": err or json.dumps(res, ensure_ascii=False)}], "isError": err is not None}


def main():
    for line in sys.stdin:
        try:
            m = json.loads(line)
        except ValueError:
            continue
        if "id" not in m or "method" not in m:
            continue
        k, rep = m["method"], {"jsonrpc": "2.0", "id": m["id"]}
        if k == "initialize":
            rep["result"] = {"protocolVersion": (m.get("params") or {}).get("protocolVersion", "2025-06-18"), "capabilities": {"tools": {}}, "serverInfo": {"name": "data", "version": "0.1.0"}}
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
