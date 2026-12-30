"""重播腳本：replay.py <腳本.json> <登入狀態.json> [變數=值 ...]，結果印成 JSON。
腳本只能用下面幾種動作，不能帶程式碼。網址、哪些請求可以送出由這台的 systems/<系統>.json 決定，腳本改不了；其他會改資料的請求一律擋下。"""
import json, os, re, sys, time, urllib.parse
HERE = os.path.dirname(os.path.abspath(__file__))
os.environ.setdefault("PLAYWRIGHT_BROWSERS_PATH", os.path.join(HERE, "browsers"))
from playwright.sync_api import sync_playwright, Error, TimeoutError as Timeout
KEYS = {"open": {"path"}, "click": {"css", "role", "name"}, "fill": {"css", "value"}, "press": {"css", "key"}, "read": {"as", "css", "row"}}
ROLES, PRESS = ("link", "button", "tab", "menuitem"), ("Enter", "Tab", "Escape")


class Bad(Exception):
    pass


class Expired(Bad):
    pass


def check(s):
    if not isinstance(s, dict) or not re.fullmatch(r"[a-z0-9]{1,30}", str(s.get("system"))) or not isinstance(s.get("steps"), list) or not 1 <= len(s["steps"]) <= 50:
        raise Bad("腳本格式不對")
    for i, x in enumerate(s["steps"], 1):
        if not isinstance(x, dict) or x.get("do") not in KEYS:
            raise Bad(f"第 {i} 步：不支援的動作")
        if set(x) - {"do"} - KEYS[x["do"]] or not all(isinstance(v, str) and len(v) <= 300 for v in x.values()):
            raise Bad(f"第 {i} 步：有不支援的欄位")
        if x["do"] == "open" and not re.fullmatch(r"/(?![/\\])[^\\\x00-\x20]*|/", x.get("path", "")):
            raise Bad(f"第 {i} 步：path 只能是這個系統裡的路徑")
        if x["do"] != "open" and not (x.get("css") or x.get("role") in ROLES and x.get("name") or x.get("row")):
            raise Bad(f"第 {i} 步：沒有寫要操作哪裡")
        if x["do"] == "press" and x.get("key") not in PRESS or x["do"] == "fill" and "value" not in x or x["do"] == "read" and not x.get("as"):
            raise Bad(f"第 {i} 步：欄位不完整")


def values(s, given):
    defs = s.get("variables") or {}
    if set(given) - set(defs):
        raise Bad("沒有這個變數：" + "、".join(set(given) - set(defs)))
    out = {}
    for k, d in defs.items():
        out[k] = str(given.get(k, d.get("default", "")))
        if not re.fullmatch(d.get("pattern", r"[\w .-]{1,60}"), out[k]):
            raise Bad(f"變數 {k} 的內容不符合格式")
    return out


def allowed(conf, method, url, body):
    u, base = urllib.parse.urlsplit(url), urllib.parse.urlsplit(conf["url"])
    if (u.scheme, u.netloc) != (base.scheme, base.netloc):
        return url.startswith(("data:", "blob:"))
    q = urllib.parse.parse_qs(u.query, keep_blank_values=True)
    if method == "GET":
        return not any(q.get(k, [""]) != [""] for k in ("action", "confirm", "massaction"))
    rule = conf.get("post", {}).get(u.path)
    if method != "POST" or rule is None:
        return False
    m = re.match(r"-+\S+", body or "")
    f = dict(re.findall(r'name="([^"]+)"\r\n\r\n([^\r]*)', body)) if m else {k: v[-1] for k, v in urllib.parse.parse_qs(body or "", keep_blank_values=True).items()}
    return "confirm" not in f and "confirm" not in q and all(f.get(k, "") in ok and q.get(k, [""])[-1] in ok for k, ok in rule.items())


def run(s, state, given):
    check(s)
    var, t0 = values(s, given), time.time()
    with open(os.path.join(HERE, "systems", s["system"] + ".json"), encoding="utf-8") as f:
        conf = json.load(f)
    put = lambda x: re.sub(r"\{([^{}]+)\}", lambda m: var[m[1]] if m[1] in var else m[0], x)
    blocked, out = [], {}

    def gate(route):
        r = route.request
        if allowed(conf, r.method, r.url, r.post_data):
            route.continue_()
        else:
            if r.method != "GET" or r.is_navigation_request():  # 外部的大頭照、統計等圖檔擋下就好，不算錯誤
                blocked.append(f"{r.method} {urllib.parse.urlsplit(r.url).path}")
            route.abort()
    with sync_playwright() as p:
        b = p.chromium.launch()
        try:
            c = b.new_context(locale=conf.get("locale", "zh-TW"), storage_state=state, service_workers="block", accept_downloads=False)
            c.route("**/*", gate)
            g = c.new_page(); g.set_default_timeout(10000)
            for i, x in enumerate(s["steps"], 1):
                x = {k: put(v) for k, v in x.items()}
                try:
                    if x["do"] == "open":
                        g.goto(conf["url"] + x["path"])
                    else:
                        if x.get("row"):
                            at = g.locator("tr", has=g.locator("td:first-child", has_text=re.compile(rf"^\s*{re.escape(x['row'])}\s*$"))).locator("td").last
                        else:
                            at = g.locator(x["css"]) if x.get("css") else g.get_by_role(x["role"], name=re.compile(rf"(^|\s){re.escape(x['name'])}\s*$"))
                            if x["do"] != "read":
                                at = at.filter(visible=True)
                            at = at.first
                        if x["do"] == "click": at.click()
                        elif x["do"] == "fill": at.fill(x["value"])
                        elif x["do"] == "press": at.press(x["key"])
                        else: out[x["as"]] = " ".join(at.inner_text().split())
                    g.wait_for_load_state()
                except (Timeout, Error) as e:
                    raise Bad(f"第 {i} 步（{x['do']} {x.get('name') or x.get('row') or x.get('css') or x.get('path')}）" + (f"被擋下：{blocked[-1]} 會修改資料或離開這個系統" if blocked else "頁面上找不到，可能沒有這筆資料，或這個帳號沒有權限" if isinstance(e, Timeout) else "失敗"))
                if blocked:
                    raise Bad(f"第 {i} 步被擋下：{blocked[-1]}")
                if g.locator(conf["loginField"]).count():
                    raise Expired("登入已失效，請在這台重新登入")
        finally:
            b.close()
    return {"ok": True, "script": s.get("name"), "variables": var, "result": out, "seconds": round(time.time() - t0, 1)}


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        with open(sys.argv[1], encoding="utf-8") as f:
            r = run(json.load(f), sys.argv[2], dict(a.split("=", 1) for a in sys.argv[3:]))
    except (Bad, OSError, ValueError) as e:
        r = {"ok": False, "error": str(e)}
    print(json.dumps(r, ensure_ascii=False, indent=1)); sys.exit(not r["ok"])
