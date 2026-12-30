#!/usr/bin/env python3
"""AI 問答：這台的問題交給這台的 AI，或經 HiBA 送到別台的 AI；保存問答紀錄 7 天。只聽 127.0.0.1。
沒有安裝 AI 的裝置也能用，只是只能問別台。

給 HiBA（別台裝置）：
  GET /ask?q=問題       → {"id": …}；一次處理一題，最多排 3 題
  GET /result?id=…      → {"state": "waiting|running|done|failed", "answer": …}，馬上回覆（HiBA 每個請求最多 30 秒，不能在這裡等）
給這台的瀏覽器（沒有登記到 HiBA，別台讀不到）：
  GET /   GET /api/list   GET /api/targets   POST /api/ask {"q", "target"}   POST /api/delete {"id"} 或 {"all": true}
"""
import hashlib, json, os, queue, re, secrets, shutil, socket, sqlite3, subprocess, sys, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hiba_link as link

PORT, LIMIT, KEEP_DAYS = int(os.environ.get("AI_ASK_PORT", "8312")), int(os.environ.get("AI_ASK_LIMIT", "600")), 7
HOME = os.path.expanduser("~")
HERE = os.path.dirname(os.path.realpath(__file__))
AGENT, FLOG = os.environ.get("AI_ASK_AGENT", f"{HOME}/.local/lib/ai_erp/agent"), f"{HOME}/.local/state/files_mcp.log"
DB = os.environ.get("AI_ASK_DB", f"{HOME}/.local/state/ai_ask.db")
OPENCODE = os.environ.get("AI_ASK_OPENCODE") or shutil.which("opencode", path=f"{os.environ.get('PATH', '')}:{HOME}/.local/bin:/usr/local/bin") or f"{HOME}/.local/bin/opencode"
CONF = os.environ.get("OPENCODE_CONFIG", f"{HOME}/.config/opencode/opencode.json")  # OpenCode 也認這個變數
OCDB = os.environ.get("AI_ASK_OCDB", f"{HOME}/.local/share/opencode/opencode.db")
OCLOG = os.path.join(os.path.dirname(OCDB), "log", "opencode.log")
LOCAL = "本機網頁"


def has_ai():
    return os.path.isdir(AGENT) and os.path.exists(OPENCODE)


def remote_files():  # 別台問的能不能讀自動找到的系統文件；沒有設定就是不行
    try:
        return json.load(open(SETTINGS, encoding="utf-8-sig")).get("remoteSystemFiles") is True
    except (OSError, ValueError, AttributeError):
        return False


def agent(origin):  # 這台網頁問的能讀 ~/ai_files 和自動找到的系統文件；別台問的看設定
    return AGENT + "_local" if (origin == LOCAL or remote_files()) and os.path.isdir(AGENT + "_local") else AGENT


LOCK, TODO = threading.RLock(), queue.Queue(3)
BASE = ("id", "created", "origin", "question", "state", "answer", "error", "files", "seconds", "session")
EXTRA = {"target": "text", "remote_id": "text", "signatures": "integer", "agent": "text", "model": "text", "logged": "integer"}
COLS = BASE + tuple(EXTRA)
SETTINGS = os.environ.get("AI_ACCESS", f"{HOME}/.config/local_catalog/settings.json")
REMOTE_WAIT, REMOTE_MAX, POLL = 2700, 5, float(os.environ.get("AI_ASK_POLL", "6"))


def db(sql, args=()):
    with LOCK:
        cur = CON.execute(sql, args)
        CON.commit()
        names = [c[0] for c in cur.description or ()]
        return [dict(zip(names, r)) for r in cur.fetchall()], cur.rowcount


def open_db():
    global CON
    os.umask(0o077)
    CON = sqlite3.connect(DB, check_same_thread=False)
    CON.execute("pragma secure_delete=on")
    CON.execute("create table if not exists jobs (id text primary key, created real, origin text, question text, state text,"
                " answer text, error text, files text, seconds integer, session text)")
    have = {r[1] for r in CON.execute("pragma table_info(jobs)")}
    for c, t in EXTRA.items():
        if c not in have:
            CON.execute(f"alter table jobs add column {c} {t}")
    db("update jobs set state='failed', error='服務重新啟動，這題沒有答完，請重送' where state in ('waiting','running') and remote_id is null")
    for j in db("select * from jobs where state in ('waiting','running')")[0]:  # 已經送到別台的，接著等
        threading.Thread(target=remote, args=(j["id"], j["target"], j["question"], j["remote_id"]), daemon=True).start()


def model():
    c = json.load(open(CONF, encoding="utf-8"))
    p, v = next(iter(c["provider"].items()))
    return p + "/" + next(iter(v["models"]))


def used_files(t0):
    out = []
    try:
        for l in open(FLOG, encoding="utf-8"):
            r = json.loads(l)
            src = r["args"].get("path") if r["tool"] == "read_file" else r.get("source")  # 檔案，或查過的資料表
            if r["t"] >= t0 and r["ok"] and src and src not in out:
                out.append(src)
    except (OSError, ValueError):
        pass
    return out


def used_tool(t0):
    try:
        return any(json.loads(l)["t"] >= t0 for l in open(FLOG, encoding="utf-8"))
    except (OSError, ValueError):
        return False


def drop_session(sid, folder):
    """刪掉 OpenCode 的對話；本來就不在也算成功"""
    if not re.fullmatch(r"ses_[A-Za-z0-9]+", sid):
        return False
    try:
        p = subprocess.run([OPENCODE, "session", "delete", "--standalone", sid], cwd=folder, stdin=subprocess.DEVNULL,
                           capture_output=True, encoding="utf-8", errors="replace", timeout=30)
    except (OSError, subprocess.TimeoutExpired):
        return False
    if p.returncode and "not found" not in (p.stdout + p.stderr).lower():
        print("刪除對話失敗", (p.stdout + p.stderr)[-300:], file=sys.stderr, flush=True)
        return False
    return True


def parse(stdout):  # → 最後一段文字、OpenCode 對話編號
    text, session = "", None
    for l in stdout.splitlines():
        try:
            e = json.loads(l)
        except ValueError:
            continue
        part = e.get("part") or {}
        session = e.get("sessionID") or part.get("sessionID") or session
        if e.get("type") == "text" and part.get("text"):
            text = part["text"]
    return text.strip(), session


def work():
    while True:
        jid = TODO.get()
        t0, r = time.time(), {}
        if not db("update jobs set state='running' where id=? and state='waiting'", (jid,))[1]:
            continue  # 排隊時已被刪除
        j = db("select * from jobs where id=?", (jid,))[0][0]
        q, folder = j["question"], agent(j["origin"])
        db("update jobs set agent=? where id=?", (folder, jid))
        try:
            db("update jobs set model=? where id=?", (model(), jid))
            for hint in ("", "\n（先用工具查資料，再回答。）"):
                p = subprocess.run([OPENCODE, "run", "--standalone", "--archived", "--format", "json", "-m", model()],
                                   cwd=folder, env={**os.environ, "AI_ORIGIN": "local" if j["origin"] == LOCAL else "remote"},  # system_mcp.py 用
                                   input="問題：" + q + hint, capture_output=True, encoding="utf-8", errors="replace",
                                   timeout=max(1, LIMIT - (time.time() - t0)))  # 問題不放在指令上，才不會留在紀錄檔或程序清單
                text, r["session"] = parse(p.stdout)
                # OpenCode 只等工具約 2 秒，沒接上就直接問模型，答案會是「讀不到檔案」。完全沒用到工具就重問一次
                if hint or not text or used_tool(t0) or time.time() - t0 > LIMIT / 2 or not drop_session(r["session"] or "", folder):
                    break
                r["session"] = None
                print(time.strftime("%m-%d %H:%M:%S"), jid, "沒有用到工具，重問一次", flush=True)
            if text:
                r.update(answer=text[:6000], state="done")
            else:
                r.update(error="AI 沒有回答，可能連不上模型", state="failed")
                print(p.stderr[-600:], file=sys.stderr, flush=True)
        except subprocess.TimeoutExpired as e:
            out = e.stdout or ""  # Linux 是 bytes，Windows 是 str
            r["session"] = parse(out.decode("utf-8", "replace") if isinstance(out, bytes) else out)[1]
            r.update(error=f"超過 {LIMIT} 秒還沒答完", state="failed")
        except Exception as e:
            r.update(error=f"執行失敗：{type(e).__name__}", state="failed")
        sec = round(time.time() - t0)
        db("update jobs set state=?, answer=?, error=?, files=?, seconds=?, session=? where id=?",
           (r["state"], r.get("answer"), r.get("error"), json.dumps(used_files(t0), ensure_ascii=False), sec, r.get("session"), jid))
        print(time.strftime("%m-%d %H:%M:%S"), jid, r["state"], sec, "s", flush=True)  # 不記問題，刪除紀錄才刪得乾淨


def remote(jid, target, q, rid=None):
    """把問題經 HiBA 送到別台，等它答完。送出只做一次，查結果可以重試。"""
    t0, bad = time.time(), 0
    try:
        if not rid:
            try:
                d, _ = link.call(target, "ask", {"q": q})
                rid = str(d["id"])
            except (KeyError, TypeError):
                raise link.LinkError("對方的回覆格式不正確")
            db("update jobs set remote_id=? where id=?", (rid, jid))
        while True:
            time.sleep(POLL if time.time() - t0 < 60 else POLL * 2.5)  # 每次查詢都是一個 HiBA 任務，久了就查慢一點
            if time.time() - t0 > REMOTE_WAIT:
                raise link.LinkError("等太久，已放棄；對方可能還在處理")
            try:
                d, _ = link.call(target, "result", {"id": rid})
                bad = 0
            except link.LinkError as e:
                bad += 1
                if not e.retry or bad >= 12:
                    raise
                continue
            state = d.get("state")
            if state in ("done", "failed"):
                db("update jobs set state=?, answer=?, error=?, files=?, seconds=?, signatures=? where id=?",
                   (state, d.get("answer"), d.get("error"), json.dumps(d.get("files") or [], ensure_ascii=False),
                    round(time.time() - t0), d.get("signatures"), jid))
                break
            if state == "running":
                db("update jobs set state='running' where id=?", (jid,))
    except link.LinkError as e:
        db("update jobs set state='failed', error=?, seconds=? where id=?", (str(e), round(time.time() - t0), jid))
    except Exception as e:
        db("update jobs set state='failed', error=? where id=?", (f"執行失敗：{type(e).__name__}", jid))
        print("remote", type(e).__name__, e, file=sys.stderr, flush=True)
    r = db("select state, seconds from jobs where id=?", (jid,))[0]
    print(time.strftime("%m-%d %H:%M:%S"), jid, "→", target, *(r[0].values() if r else ["已刪除"]), flush=True)


def who(jid, sha12):
    """HiBA 執行完才會寫紀錄，等一下再查是誰問的。"""
    for wait in (0.5, 1, 2, 4):
        time.sleep(wait)
        found = link.initiator(sha12)
        if found:
            db("update jobs set origin=?, signatures=? where id=?", (found[0] + "（經 HiBA）", found[1], jid))
            return


# ---- 鏈上紀錄：原文留在這裡，HiBA 只把加了隨機值的雜湊寫上鏈 ----
CHECKED, SEEN = {}, [0.0]  # 編號 → (內容, 狀態, 時間)；最近一次有人看紀錄的時間


def facts(j):
    return {"question": j["question"], "answer": j["answer"] or j["error"] or "",
            "context": json.dumps({"files": json.loads(j["files"] or "[]"), "model": j["model"]}, ensure_ascii=False, sort_keys=True)}


def hand_over(j):
    """這台 AI 處理的題目交給 HiBA 排隊上鏈；問別台的由 HiBA 自己記。沒交成功丟出 LinkError；功能沒啟用回 False。"""
    if j["target"] or j["logged"]:
        return True
    outcome = {"done": 0, "failed": 1}.get(j["state"], 2)
    r = link.ask_log({"record": {"id": j["id"], "peer": j["origin"], "outcome": outcome,
                                 "at": int((j["created"] + (j["seconds"] or 0)) * 1000), **facts(j)}})
    if r:
        db("update jobs set logged=1 where id=?", (j["id"],))
    return bool(r)


def check_chain():
    todo = []
    for j in db("select * from jobs where state in ('done','failed') order by created desc limit 300")[0]:
        if j["target"] and not j["remote_id"] or not j["target"] and not j["logged"]:
            continue
        # 問別台的：這台只記了問題；這台答的：問題、回答、檔案都對照
        body = {"kind": 0, "id": j["remote_id"], "question": j["question"]} if j["target"] else {"kind": 1, "id": j["id"], **facts(j)}
        key = json.dumps(body, sort_keys=True)
        old = CHECKED.get(j["id"])
        if not old or old[0] != key or time.time() - old[2] > (600 if old[1] == "ok" else 10):
            todo.append((j["id"], key, body))
    size, batch = 0, []
    for t in todo:  # 一次最多 10 筆、約 200 KB，其他的下一輪再查
        size += len(t[1])
        if len(batch) == 10 or batch and size > 200_000:
            break
        batch.append(t)
    if batch:
        r = link.ask_log({"check": [b for _, _, b in batch]})
        for jid, key, b in batch if r else ():
            CHECKED[jid] = (key, r["records"].get(b["id"], {}).get("state"), time.time())


def chain_loop():
    while True:
        time.sleep(3)
        try:
            for j in db("select * from jobs where state in ('done','failed') and target is null and logged is null and created < ?"
                        " order by created limit 20", (time.time() - 10,))[0]:  # 等 10 秒，讓 who() 先查出是誰問的
                if not hand_over(j):
                    time.sleep(60)
                    break
            if time.time() - SEEN[0] < 60:
                check_chain()
        except link.LinkError:
            time.sleep(20)
        except Exception as e:
            print("鏈上紀錄", type(e).__name__, e, file=sys.stderr, flush=True)
            time.sleep(60)


def remove(j):
    """連 OpenCode 的對話（裡面有讀到的檔案內容）一起刪；對話刪不掉就保留紀錄。"""
    if j["state"] in ("waiting", "running") and j["target"]:
        return False
    if j["state"] == "waiting":  # 先取消，免得同時開始處理
        if not db("update jobs set state='failed', error='已取消' where id=? and state='waiting'", (j["id"],))[1]:
            return False
        j = {**j, "error": "已取消"}
    try:
        hand_over(j)  # 原文刪掉前，先確定紀錄已經交給 HiBA
    except link.LinkError:
        return False
    if j["session"]:
        if not drop_session(j["session"], j["agent"] or AGENT):
            return False
    return db("delete from jobs where id=? and state != 'running'", (j["id"],))[1] == 1


def clean_log():
    """OpenCode 會把整個指令寫進自己的紀錄檔。以前問題放在指令上，這裡清掉那時留下的。"""
    try:
        with open(OCLOG, "r+b") as f:
            lines = f.readlines()
            keep = [l for l in lines if b'\\"--archived\\"' not in l]
            if len(keep) != len(lines):
                f.seek(0)
                f.writelines(keep)
                f.truncate()
    except FileNotFoundError:
        pass
    except OSError as e:
        print("整理 OpenCode 紀錄檔失敗", e, file=sys.stderr, flush=True)


def compact():
    """刪除後資料庫檔案裡還會留下舊文字，重整一次才會真的消失；AI 在忙就等下一次。"""
    if not os.path.exists(OCDB) or db("select * from jobs where state='running'")[0]:
        return
    clean_log()
    try:
        c = sqlite3.connect(OCDB, timeout=5, isolation_level=None)
        try:
            c.execute("vacuum")
            c.execute("pragma wal_checkpoint(truncate)")
        finally:
            c.close()
    except sqlite3.Error as e:
        print("整理 OpenCode 資料庫失敗", e, file=sys.stderr, flush=True)


def purge():
    while True:
        for j in db("select * from jobs where created < ? and state in ('done','failed')", (time.time() - KEEP_DAYS * 86400,))[0]:
            remove(j)
        compact()
        time.sleep(3600)


def ask_page(q):
    target = q.get("target") or ""
    if not target:
        return ask(q, LOCAL, 500) if has_ai() else (400, {"error": "這台沒有 AI，請選擇要問哪一台"})
    text = q.get("q").strip() if isinstance(q.get("q"), str) else ""
    if not text or len(text) > 100 or re.search(r"[\x00-\x1f]", text):
        return 400, {"error": "問別台的問題要在 1 到 100 個字之間，而且不能換行"}
    try:
        if target not in link.targets():
            return 409, {"error": f"{str(target)[:20]} 現在不在線上"}
    except link.LinkError as e:
        return 502, {"error": str(e)}
    jid = secrets.token_hex(8)
    with LOCK:
        if len(db("select id from jobs where target is not null and state in ('waiting','running')")[0]) >= REMOTE_MAX:
            return 503, {"error": "已經有 5 題在等別台回答，請稍後再送"}
        db("insert into jobs (id, created, origin, question, state, target) values (?,?,?,?,'waiting',?)", (jid, time.time(), LOCAL, text, target))
    threading.Thread(target=remote, args=(jid, target, text), daemon=True).start()
    return 200, {"id": jid, "state": "waiting"}


def page_targets(_):
    try:
        t, err = link.targets(), None
    except link.LinkError as e:
        t, err = {}, str(e)
    mine = link.local_sources() if has_ai() else set()
    return 200, {"local": has_ai(), "remoteFiles": remote_files(), "error": err,
                 "targets": [{"source": s, "node": n} for s, n in sorted(t.items()) if s not in mine]}


def ask(q, origin="經 HiBA", limit=128):
    if not has_ai():
        return 409, {"error": "這台沒有安裝 AI，不能回答問題"}
    text = q.get("q")
    text = text.strip() if isinstance(text, str) else ""
    if not text or len(text) > limit:
        return 400, {"error": f"問題要在 1 到 {limit} 個字之間"}
    jid = secrets.token_hex(8)
    with LOCK:
        if TODO.full():
            return 503, {"error": "AI 正在忙，請稍後再送"}
        db("insert into jobs (id, created, origin, question, state) values (?,?,?,?,'waiting')", (jid, time.time(), origin, text))
        TODO.put_nowait(jid)
    return 200, {"id": jid, "state": "waiting"}


def view(j):
    old = CHECKED.get(j["id"])
    j["chain"] = old and old[1]
    for k in ("session", "agent", "remote_id", "model", "logged"):
        j.pop(k, None)
    j["files"] = json.loads(j["files"] or "[]")
    return {k: v for k, v in j.items() if v is not None}


def result(q):
    rows = db("select * from jobs where id=?", (q.get("id", ""),))[0]
    return (200, view(rows[0])) if rows else (404, {"error": "沒有這個編號，可能紀錄已刪除，請重送問題"})


def listing(_):
    SEEN[0] = time.time()
    return 200, {"keepDays": KEEP_DAYS, "jobs": [view(j) for j in db("select * from jobs order by created desc limit 300")[0]]}


def delete(q):
    if q.get("all") is True:
        rows = db("select * from jobs where state in ('done','failed')")[0]
    else:
        rows = db("select * from jobs where id=?", (str(q.get("id")),))[0]
        if not rows:
            return 404, {"error": "沒有這筆紀錄"}
        if rows[0]["state"] == "running" or rows[0]["state"] == "waiting" and rows[0]["target"]:
            return 409, {"error": "這題還在處理，完成後才能刪除"}
    bad = sum(not remove(j) for j in rows)
    compact()
    return (500, {"error": f"有 {bad} 筆沒有刪掉，請再試一次"}) if bad else (200, {"deleted": len(rows)})


class H(BaseHTTPRequestHandler):
    def allowed(self):  # 擋掉別的網站透過瀏覽器偷用這個服務
        host = (self.headers.get("Host") or "").rsplit(":", 1)[0]
        return host in ("127.0.0.1", "localhost") and self.headers.get("Sec-Fetch-Site", "none") in ("none", "same-origin")

    def reply(self, code, body, kind="application/json", extra=()):
        b = body if isinstance(body, bytes) else json.dumps(body, ensure_ascii=False).encode()
        self.send_response(code)
        for k, v in (("Content-Type", kind + "; charset=utf-8"), ("Content-Length", str(len(b))), ("Cache-Control", "no-store"),
                     ("X-Content-Type-Options", "nosniff"), ("Referrer-Policy", "no-referrer"), *extra):
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if not self.allowed():
            return self.reply(403, {"error": "只能從這台電腦開啟"})
        u = urllib.parse.urlparse(self.path)
        if u.path == "/":
            n = secrets.token_urlsafe(16)
            with open(f"{HERE}/ai_ask_page.html", encoding="utf-8") as f:
                page = f.read().replace("__NONCE__", n).encode()
            return self.reply(200, page, "text/html", [("Content-Security-Policy", f"default-src 'none'; script-src 'nonce-{n}'; style-src 'nonce-{n}';"
                              " connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")])
        q = {k: v[0] for k, v in urllib.parse.parse_qs(u.query).items()}
        fn = {"/ask": ask, "/result": result, "/api/list": listing, "/api/targets": page_targets}.get(u.path)
        code, body = fn(q) if fn else (404, {"error": "沒有這個網址"})
        b = json.dumps(body, ensure_ascii=False).encode()
        if u.path == "/ask" and code == 200:
            threading.Thread(target=who, args=(body["id"], hashlib.sha256(b).hexdigest()[:12]), daemon=True).start()
        self.reply(code, b)

    def do_POST(self):
        fn = {"/api/ask": ask_page, "/api/delete": delete}.get(self.path)
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = -1
        if not self.allowed() or self.headers.get("X-AI-Page") != "1":
            self.close_connection = True
            return self.reply(403, {"error": "只能從這台電腦的網頁操作"})
        if not fn or not 0 < n <= 8192:
            self.close_connection = True
            return self.reply(400, {"error": "請求不正確"})
        try:
            q = json.loads(self.rfile.read(n))
        except ValueError:
            q = None
        self.reply(*(fn(q) if isinstance(q, dict) else (400, {"error": "請求不正確"})))

    def log_message(self, *a):
        pass


class Server(ThreadingHTTPServer):
    if os.name == "nt":  # Windows 的 SO_REUSEADDR 會讓兩個程式同時聽同一個埠，改用獨占
        allow_reuse_address = False

        def server_bind(self):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            super().server_bind()


if __name__ == "__main__":
    server = Server(("127.0.0.1", PORT), H)  # 先占住埠，確定只有一份在跑再動資料庫
    open_db()
    threading.Thread(target=work, daemon=True).start()
    threading.Thread(target=purge, daemon=True).start()
    threading.Thread(target=chain_loop, daemon=True).start()
    server.serve_forever()
