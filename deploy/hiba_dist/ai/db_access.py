#!/usr/bin/env python3
"""讓 AI 可以查系統資料庫：在正在執行的資料庫容器裡建立只能讀的帳號 ai_reader，每套系統授權一次。
SQLite 沒有帳號，改成記下可以看的表和欄位，查詢時由 SQLite 逐欄檢查（lite_db.py）。
  db_access.py list              列出找到的資料庫、授權了沒
  db_access.py grant 系統 | --all 授權（重複執行會依規則重新整理，例如系統升級後有新的表）
  db_access.py revoke 系統|--all  移除帳號
帳號只看得到一般資料表和欄位；密碼、金鑰、薪資、銀行帳號、信件、系統設定不授權，由資料庫本身拒絕。"""
import json, os, re, secrets, subprocess, sys
import lite_db as L

USER = "ai_reader"
CRED = os.path.expanduser(os.environ.get("DB_READERS", "~/.config/local_catalog/db_readers.json"))
SAFE = re.compile(r"[\w \-.&()/]{1,64}")
WORD = lambda s: re.sub(r"[\s_\-]+", "_", re.sub(r"([a-z0-9])([A-Z])", r"\1_\2", s)).lower()
# 整張表不開放
TABLE = re.compile(r"passw|password|secret|token|credential|api_?key|apikey|oauth|openid|ldap|session|totp|otp|private_key|share_key|entitlement_key|idempotency"
                   r"|salar|payroll|payslip|wage|hr_contract|expense_claim|bank|rib$|_rib_|payment_provider|payment_account|payment_method|custom_smtp|smtp|mail|email|sms_"
                   r"|setting|config|_const$|singles$|default_?value|parameter|__|(^|_)auth($|_)|blockedlog|(?<!time)_logs?$|^logs?$|error_log|deleted_document|version$|snapshot|cronjob|webhook|integration"
                   r"|invit|verification|deletion_request|ever_connect|embed_|adherent|member_card|medical|appraisal|leave_|audit|event_(outbox|delivery)|change_password|identitycheck", re.I)
# 欄位不開放
COLUMN = re.compile(r"passw|passwd|(^|_)pass(_|$)|pass$|(^|_)pwd|secret|token|hash|salt|credential|api_?key|apikey|(^|_)otp|totp|private|signature|qr_?code|authorization_code"
                    r"|salar|wage|payroll|(^|_)ctc|bill_?rate|billing_rate|pay_?rate|pay_period|costing_rate|hour(ly)?_(rate|cost)|(^|_)thm$|(^|_)tjm$"
                    r"|iban|swift|(^|_)bic|cle_rib|bank_ac|bank_account|account_number|acc_number|passport|(^|_)ssn|ssnid|national_id|identification|birth|(^|_)dob$|card_(no|num)"
                    r"|key$|key_?hash|smtp|import_key|ip_address|user_agent|payload", re.I)
# 人員資料表只開放認人用的欄位
PERSON = re.compile(r"(^|_)(users?|employees?|candidates?)$", re.I)
PERSON_OK = re.compile(r"^(id|rowid|name|firstname|lastname|first_?name|last_?name|full_?name|employee_name|display_name|user_id|employee_id|partner_id|resource_id|department(_id)?|parent_id"
                       r"|job(_id|_title)?|designation|company(_id)?|organization_id|tenant_id|active|is_active|is_archived|deleted_at|status|statut|enabled)$", re.I)
TEXTY = re.compile(r"json|bytea|blob|binary|tsvector|vector|geometry|xml|^bit", re.I)


def allowed_table(t):
    return bool(SAFE.fullmatch(t)) and not TABLE.search(WORD(t))


def allowed_column(t, c, typ):
    w = WORD(c)
    if not SAFE.fullmatch(c) or COLUMN.search(w) or TEXTY.search(typ) and not (typ == "jsonb" and w in ("name", "label", "title")):
        return False
    return bool(PERSON_OK.match(w)) if PERSON.search(WORD(t)) else True


def visible(t, cols):
    """這張表可以開放的欄位；cols 是 [(欄位, 型別)]"""
    if not allowed_table(t):
        return []
    bank = any(WORD(c).startswith("bank_") for c, _ in cols)  # 銀行帳戶表的帳號欄位常常只叫 number
    return [c for c, typ in cols if allowed_column(t, c, typ) and not (bank and re.search(r"^bank_|(^|_)(number|iban|account_no)$", WORD(c)))]


def docker(args, data=None, env=None, timeout=60):
    try:
        p = subprocess.run(["docker", *args], input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout, env={**os.environ, **(env or {})})
    except FileNotFoundError:  # 這台沒有 Docker
        return 127, "", "沒有 Docker"
    return p.returncode, p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace")


def servers():
    """正在執行的資料庫容器 → [{system, cid, kind}]。用映像裡的客戶端程式判斷，不看容器名稱。"""
    if os.name == "nt":  # Windows 只有管理員勾選過的 SQLite（win_access.py）
        return [{"system": n, "cid": c["path"], "kind": "lite", "path": c["path"], "maria": False} for n, c in load().items() if c.get("path")]
    ids = docker(["ps", "-q", "--no-trunc"])[1].split()
    out = []
    for c in json.loads(docker(["inspect", *ids])[1]) if ids else []:
        env = {e.split("=", 1)[0] for e in c["Config"].get("Env") or []}
        kind = "pg" if "PGDATA" in env or "POSTGRES_USER" in env else "my" if env & {"MARIADB_VERSION", "MYSQL_VERSION", "MARIADB_ROOT_PASSWORD", "MYSQL_ROOT_PASSWORD"} else None
        if kind:
            labels = c["Config"].get("Labels") or {}
            out.append({"system": re.sub(r"[/\s]+", "_", labels.get("com.docker.compose.project") or c["Name"].strip("/")), "cid": c["Id"], "kind": kind,
                        "maria": "mariadb" in c["Config"].get("Image", "").lower() or any("MARIADB" in e for e in env)})
    n = {}
    for s in out:  # 一套系統有兩個資料庫容器時加編號
        n[s["system"]] = n.get(s["system"], 0) + 1
        if n[s["system"]] > 1:
            s["system"] += f"-{n[s['system']]}"
    return out + L.find({s["system"] for s in out})


def mine(s, d):
    """這個系統的授權資料；SQLite 要連檔案位置都相同才算，免得同名的別的資料庫被當成已授權"""
    c = d.get(s["system"])
    return c if c and c.get("path") == s.get("path") else None


MY = 'exec "$(command -v mariadb || command -v mysql)" '


def admin(s, sql, db=None):
    """用容器自己的管理帳號執行；密碼只在容器裡取用，不會印出來。"""
    if s["kind"] == "pg":
        cmd = 'exec psql -XqAt -v ON_ERROR_STOP=1 -U "${POSTGRES_USER:-postgres}" -d "$1"'
        rc, out, err = docker(["exec", "-i", s["cid"], "sh", "-c", cmd, "sh", db or "postgres"], sql.encode())
    else:
        cmd = 'export MYSQL_PWD="${MARIADB_ROOT_PASSWORD:-$MYSQL_ROOT_PASSWORD}"; ' + MY + '-uroot --default-character-set=utf8mb4 -N --raw'
        rc, out, err = docker(["exec", "-i", s["cid"], "sh", "-c", cmd], sql.encode())
    if rc:
        raise SystemExit(f"{s['system']}：資料庫拒絕（{err.strip().splitlines()[-1][:160] if err.strip() else rc}）")
    return out


def databases(s):
    if s["kind"] == "pg":
        return admin(s, "select datname from pg_database where not datistemplate and datname<>'postgres' order by 1").split("\n")[:-1]
    return admin(s, "select schema_name from information_schema.schemata where schema_name not in ('mysql','sys','information_schema','performance_schema')").split("\n")[:-1]


def columns(s, db):
    """→ {表: [(欄位, 型別)]}，只含一般資料表"""
    if s["kind"] == "pg":
        q = ("select c.table_name||chr(9)||c.column_name||chr(9)||c.data_type from information_schema.columns c join information_schema.tables t using (table_schema,table_name)"
             " where c.table_schema='public' and t.table_type='BASE TABLE' order by c.table_name,c.ordinal_position")
    else:
        q = ("select concat_ws(char(9),c.table_name,c.column_name,c.data_type) from information_schema.columns c join information_schema.tables t using (table_schema,table_name)"
             f" where c.table_schema='{db}' and t.table_type='BASE TABLE' order by c.table_name,c.ordinal_position")
    out = {}
    for l in admin(s, q, db).splitlines():
        p = l.split("\t")
        if len(p) == 3:
            out.setdefault(p[0], []).append((p[1], p[2]))
    return out


def load():
    try:
        return json.load(open(CRED, encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save(d):
    os.makedirs(os.path.dirname(CRED), mode=0o700, exist_ok=True)
    fd = os.open(CRED + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=1)
    os.replace(CRED + ".tmp", CRED)


def drop_sql(s, dbs):
    if s["kind"] == "my":
        admin(s, f"drop user if exists '{USER}'@'localhost'")
    elif admin(s, f"select 1 from pg_roles where rolname='{USER}'").strip():
        for db in dbs:
            admin(s, f"drop owned by {USER}", db)
        admin(s, f"drop owned by {USER}; drop role {USER}")


def grant_lite(s):
    cols = L.columns(s["path"])
    tables = {t: ok for t, ok in ((t, visible(t, c)) for t, c in cols.items()) if ok}
    links, pk = L.keys(s["path"], tables)
    d = load()
    d[s["system"]] = {"path": s["path"], "databases": ["main"], "tables": tables, "links": {"main": links}, "pk": pk}
    save(d)
    return {os.path.basename(s["path"]): len(tables)}


def grant(s):
    if s["kind"] == "lite":
        return grant_lite(s)
    dbs = [d for d in databases(s) if SAFE.fullmatch(d)]
    pw, done = secrets.token_hex(24), {}
    drop_sql(s, dbs)
    if s["kind"] == "pg":
        admin(s, f"create role {USER} login nosuperuser nocreatedb nocreaterole noreplication noinherit connection limit 6 password '{pw}';"
                 f"alter role {USER} set default_transaction_read_only=on; alter role {USER} set statement_timeout='15s'")
    else:
        admin(s, f"create user '{USER}'@'localhost' identified by '{pw}' with max_user_connections 6")
    for db in dbs:
        sql, n = [], 0
        for t, cols in columns(s, db).items():
            ok = visible(t, cols)
            if not ok:
                continue
            n += 1
            if s["kind"] == "pg":
                sql.append(f'grant select ({",".join(chr(34) + c + chr(34) for c in ok)}) on public."{t}" to {USER};')
            else:
                sql.append(f"grant select ({','.join('`' + c + '`' for c in ok)}) on `{db}`.`{t}` to '{USER}'@'localhost';")
        if n:
            admin(s, "\n".join(sql), db)
            done[db] = n
    d = load()
    links = {}
    if s["kind"] == "my":  # MySQL 的唯讀帳號看不到完整的外鍵資訊，授權時先記下來（只有表和欄位名稱）
        for db in done:
            links[db] = [l.split("\t") for l in admin(s, "select concat_ws(char(9),table_name,column_name,referenced_table_name,referenced_column_name) from information_schema.key_column_usage"
                                                         f" where table_schema='{db}' and referenced_table_name is not null").splitlines()]
    d[s["system"]] = {"password": pw, "databases": sorted(done), "links": links}
    save(d)
    return done


def main():
    import fcntl
    a = sys.argv[1:] or ["list"]
    found = servers()
    if a[0] == "list":
        d = load()
        for s in found:
            print(f"{'✔ 已授權' if mine(s, d) else '✘ 未授權'}  {s['system']}（{'SQLite：' + s['path'] if s['kind'] == 'lite' else 'PostgreSQL' if s['kind'] == 'pg' else 'MySQL／MariaDB'}）")
        for x in sorted(set(d) - {s["system"] for s in found}):
            print(f"－ 沒有執行  {x}")
        return
    if a[0] not in ("grant", "revoke") or len(a) != 2:
        raise SystemExit(__doc__)
    todo = [s for s in found if a[1] in ("--all", s["system"])]
    if not todo:
        raise SystemExit("沒有找到這個系統，或它的資料庫沒有開")
    os.makedirs(os.path.dirname(CRED), mode=0o700, exist_ok=True)
    with open(CRED + ".lock", "w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        for s in todo:
            if a[0] == "grant":
                r = grant(s)
                print(f"✔ {s['system']}：" + "、".join(f"{db} 開放 {n} 張表" for db, n in r.items()))
            else:
                if s["kind"] != "lite":
                    drop_sql(s, databases(s))
                d = load(); d.pop(s["system"], None); save(d)
                print(f"已移除 {s['system']} 的授權")


if __name__ == "__main__":
    main()
