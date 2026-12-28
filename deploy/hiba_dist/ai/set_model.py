#!/usr/bin/env python3
"""設定 AI 模型的位址和金鑰（存在 ~/.config/opencode/opencode.json，只有本人能讀）。
  set_model.py          詢問並儲存；直接按 Enter 跳過就不設定（結束代碼 3）
  set_model.py --check  檢查現在的設定連不連得上"""
import getpass, ipaddress, json, os, sys, urllib.error, urllib.parse, urllib.request

CONF = os.path.expanduser("~/.config/opencode/opencode.json")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a):  # 不跟隨轉址，金鑰才不會被帶到別的網站
        return None


def models(url, key):
    req = urllib.request.Request(url.rstrip("/") + "/models", headers={"Authorization": f"Bearer {key}", "User-Agent": "hiba-ai/1"})
    with urllib.request.build_opener(NoRedirect).open(req, timeout=20) as r:
        return [m["id"] for m in json.loads(r.read(1 << 20))["data"]]


def reason(e):
    if isinstance(e, urllib.error.HTTPError):
        return "金鑰不正確或沒有權限" if e.code in (401, 403) else f"伺服器回 HTTP {e.code}"
    return "連不到模型伺服器，請確認網址，以及模型那台電腦有開" if isinstance(e, (OSError, ValueError)) else "伺服器的回應格式不正確"


def bad_url(url):
    u = urllib.parse.urlparse(url)
    if u.scheme == "https" and u.hostname:
        return None
    try:
        if u.scheme == "http" and (u.hostname == "localhost" or ipaddress.ip_address(u.hostname).is_private):
            return None
    except ValueError:
        pass
    return "網址要用 https:// 開頭（公司內部 IP 才可以用 http://），否則金鑰會沒有加密就送出去"


def current():
    try:
        c = json.load(open(CONF, encoding="utf-8"))
        p = next(iter(c["provider"].values()))
        return p["options"]["baseURL"], p["options"]["apiKey"], next(iter(p["models"]))
    except (OSError, ValueError, KeyError, StopIteration, AttributeError, TypeError):
        return None


def main():
    if sys.argv[1:] == ["--check"]:
        c = current()
        if not c:
            print("還沒設定模型"); return 3
        try:
            ids = models(c[0], c[1])
        except Exception as e:
            print(reason(e)); return 1
        print("連得上模型伺服器" + ("" if c[2] in ids else f"（注意：清單裡沒有設定的模型 {c[2]}）")); return 0
    print("  設定 AI 模型。沒有的話直接按 Enter 跳過，這台就只能提問，之後可以再補。")
    while True:
        url = input("  模型網址（例如 https://主機/v1）：").strip()
        if not url:
            return 3
        if bad_url(url):
            print("  ✘ " + bad_url(url)); continue
        key = getpass.getpass("  API 金鑰（貼上後不會顯示）：").strip()
        if not key:
            return 3
        try:
            ids = models(url, key)
            if not ids:
                raise KeyError
            break
        except Exception as e:
            print("  ✘ " + reason(e) + "。請重新輸入，或按 Enter 跳過")
    mid = ids[0]
    if len(ids) > 1:
        for i, m in enumerate(ids[:30], 1):
            print(f"    {i}. {m}")
        n = input("  用哪一個？[1]：").strip()
        mid = ids[int(n) - 1] if n.isdigit() and 1 <= int(n) <= min(len(ids), 30) else ids[0]
    conf = {"$schema": "https://opencode.ai/config.json",
            "provider": {"myapi": {"npm": "@ai-sdk/openai-compatible", "name": "My API", "options": {"baseURL": url, "apiKey": key}, "models": {mid: {"name": "My Model"}}}},
            "automations": False,
            "permissions": [{"action": a, "resource": "*", "effect": e} for a, e in (("*", "deny"), ("execute", "allow"), ("hiba_*", "allow"))]}
    os.makedirs(os.path.dirname(CONF), mode=0o700, exist_ok=True)
    fd = os.open(CONF + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(conf, f, ensure_ascii=False, indent=2)
    os.replace(CONF + ".tmp", CONF)
    print(f"  ✔ 已儲存，模型：{mid}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (KeyboardInterrupt, EOFError):
        print(); sys.exit(3)
