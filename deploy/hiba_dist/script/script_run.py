#!/usr/bin/env python3
"""這台的腳本執行服務：HiBA 的 getData 把腳本送到 POST /run，在這台重播後回傳讀到的資料。只聽本機。
  script_run.py               啟動服務（127.0.0.1:8313）
  script_run.py login 系統     輸入這個系統的唯讀帳號，只存在這台（檔案權限 600），不會顯示也不會送出去
能做什麼由 replay.py 和 systems/<系統>.json 決定，送來的腳本改不了。"""
import getpass, hashlib, json, os, re, sys, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import replay
from playwright.sync_api import sync_playwright, Error

CRED = os.path.expanduser(os.environ.get("SCRIPT_CRED", "~/.config/erp_script/login.json"))
LOG = os.path.expanduser(os.environ.get("SCRIPT_LOG", "~/.local/state/script_run.log"))
PORT = int(os.environ.get("SCRIPT_PORT", "8313"))
BUSY, SESSION = threading.Lock(), {}  # 一次只跑一份；登入狀態只放在記憶體


def creds():
    try:
        with open(CRED, encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        return {}


def system(name):
    if not re.fullmatch(r"[a-z0-9]{1,30}", str(name)):
        raise replay.Bad("腳本格式不對")
    try:
        with open(os.path.join(replay.HERE, "systems", name + ".json"), encoding="utf-8") as f:
            return json.load(f)
    except FileNotFoundError:
        raise replay.Bad(f"這台沒有開放 {name} 這個系統")


def login(name):
    conf, c = system(name), creds().get(name)
    if not c:
        raise replay.Bad(f"這台還沒設定 {name} 的帳號，請在這台執行 script_run.py login {name}")
    with sync_playwright() as p:
        b = p.chromium.launch()
        try:
            x = b.new_context(locale=conf.get("locale", "zh-TW")); g = x.new_page(); g.set_default_timeout(10000)
            x.route("**/*", lambda r: r.continue_() if r.request.url.startswith(conf["url"] + "/") else r.abort())
            g.goto(conf["url"] + "/")
            g.fill(conf["userField"], c["user"]); g.fill(conf["loginField"], c["password"]); g.press(conf["loginField"], "Enter")
            g.wait_for_load_state()
            if g.locator(conf["loginField"]).count():
                raise replay.Bad(f"{name} 登入失敗，請在這台重新設定帳號")
            return x.storage_state()
        except Error:
            raise replay.Bad(f"連不上 {name}，或登入頁和設定不同")
        finally:
            b.close()


def play(script, given):
    replay.check(script); replay.values(script, given)  # 先檢查，格式不對就不用登入
    name = script["system"]; system(name)
    for again in (False, True):
        if again or name not in SESSION:
            SESSION[name] = login(name)
        try:
            return replay.run(script, SESSION[name], given)
        except replay.Expired:
            if again:
                raise


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def reply(self, code, d):
        b = json.dumps(d, ensure_ascii=False).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json; charset=utf-8"); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)

    def do_POST(self):
        t, code, script, given, h = time.time(), 200, {}, {}, None
        try:
            n = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(min(max(n, 0), 1 << 20))  # 先讀完，拒絕時對方才收得到原因
            # 只收 HiBA 送的：瀏覽器的網頁不能替使用者送出（Origin、Host、Content-Type 都要對）
            if self.path != "/run" or self.headers.get("Origin") or self.headers.get("Host", "").split(":")[0] != "127.0.0.1" or not self.headers.get("Content-Type", "").startswith("application/json"):
                return self.reply(404, {"error": "沒有這個功能"})
            if not 0 < n <= 20000:
                raise replay.Bad("內容太長或是空的")
            body = json.loads(raw)
            h = hashlib.sha256(str(body.get("script")).encode()).hexdigest()
            script, given = json.loads(body["script"]), json.loads(body.get("variables") or "{}")
            if not isinstance(given, dict):
                raise replay.Bad("variables 要是物件")
            if not BUSY.acquire(timeout=5):
                raise replay.Bad("這台正在執行另一份腳本，請稍後再試")
            try:
                out = {**play(script, given), "scriptSha256": h}
            finally:
                BUSY.release()
        except replay.Bad as e:
            code, out = 422, {"error": str(e)}
        except (ValueError, KeyError, TypeError, AttributeError):
            code, out = 422, {"error": "script 或 variables 不是正確的 JSON"}
        except Exception as e:
            code, out = 500, {"error": "執行失敗"}; print(repr(e), file=sys.stderr, flush=True)
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        with open(LOG, "a", encoding="utf-8") as f:  # 不記讀到的資料，只記誰的哪份腳本、成功與否
            f.write(json.dumps({"t": round(t), "node": self.headers.get("X-HiBA-Node"), "sha256": h, "name": script.get("name") if isinstance(script, dict) else None, "ok": code == 200, "error": out.get("error"), "seconds": round(time.time() - t, 1)}, ensure_ascii=False) + "\n")
        self.reply(code, out)


def main(a):
    os.umask(0o077)
    if len(a) == 2 and a[0] == "login":
        system(a[1])
        user = input(f"{a[1]} 唯讀帳號：").strip(); pw = getpass.getpass("密碼（不會顯示）：")
        if not user or not pw:
            raise SystemExit("沒有輸入，沒有變更")
        d = creds(); old = d.get(a[1]); d[a[1]] = {"user": user, "password": pw}
        os.makedirs(os.path.dirname(CRED), mode=0o700, exist_ok=True)

        def save():
            with os.fdopen(os.open(CRED + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8") as f:
                json.dump(d, f)
            os.replace(CRED + ".tmp", CRED)
        save()
        try:
            login(a[1])
        except replay.Bad as e:
            d.pop(a[1]); d.update({a[1]: old} if old else {}); save()
            raise SystemExit(f"{e}（沒有儲存）")
        print("登入成功，已儲存")
    elif a:
        raise SystemExit(__doc__)
    else:
        ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()


if __name__ == "__main__":
    main(sys.argv[1:])
