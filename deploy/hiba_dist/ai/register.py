#!/usr/bin/env python3
"""在節點上跑一次：把盤點程式（pc＋IP 末碼）和 AI 問答（ai＋IP 末碼）登記到 HiBA 的 DataSources，先備份 env.json"""
import json, os, shutil, socket, sys, time
WIN = os.name == "nt"
path = os.path.expanduser(os.environ.get("HIBA_ENV", "~/HiBA/env.json"))
def p(pat): return {"type": "string", "pattern": pat, "required": False}
text = "^[^\\x00-\\x1f]{1,40}$"
params = {"system": {"type": "string", "pattern": "^[a-z0-9-]{1,32}$"}, "object": {"type": "string", "pattern": "^[a-z]{1,20}$"},
          "status": p(text), "customer": p(text), "ref": p(text), "limit": p("^[0-9]{1,2}$"), "offset": p("^[0-9]{1,4}$")}
src = {"type": "http", "url": "http://127.0.0.1:8311", "queries": {
    "catalog": {"path": "/catalog"},
    "read": {"path": "/read", "query": {k: "{" + k + "}" for k in params}, "params": params}}}
env = json.load(open(path, encoding="utf-8-sig"))


def my_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as k:  # 只查路由，不會送出封包
        k.connect(("192.0.2.1", 9))
        return k.getsockname()[0]


ask = {"type": "http", "url": "http://127.0.0.1:8312", "timeoutMs": 40000, "queries": {
    "ask": {"path": "/ask", "query": {"q": "{q}"}, "params": {"q": {"type": "string", "pattern": "^[^\\x00-\\x1f]{1,100}$"}}},
    "result": {"path": "/result", "query": {"id": "{id}"}, "params": {"id": {"type": "string", "pattern": "^[0-9a-f]{16}$"}}}}}
have, changed = env.setdefault("DataSources", {}), []
num = my_ip().rsplit(".", 1)[1]
for want, conf in (("ai", ask),) if WIN else (("pc", src), ("ai", ask)):
    name = next((n for n, d in have.items() if isinstance(d, dict) and d.get("url") == conf["url"]), want + num)
    if have.get(name) != conf:
        have[name] = conf
        changed.append(name)
if WIN:  # Windows：告訴 HiBA 同步來的模型設定要放哪裡
    share = env.setdefault("SharedSettings", {})
    if share.get("aiDir") != os.environ["AI_DIR"]:
        share["aiDir"] = os.environ["AI_DIR"]
        changed.append("aiDir")
if not changed:
    print("已經登記過，沒有變更")
    sys.exit()
bak = path + ".bak." + time.strftime("%Y%m%d-%H%M%S")
shutil.copy2(path, bak)
if WIN:  # 直接改寫內容，保留安裝程式設好的權限
    with open(path, "r+", encoding="utf-8", newline="\n") as f:
        f.write(json.dumps(env, ensure_ascii=False, indent=4) + "\n")
        f.truncate()
    print("已登記", "、".join(changed))
    sys.exit()
with open(path + ".tmp", "w", encoding="utf-8") as f:
    json.dump(env, f, ensure_ascii=False, indent=4); f.write("\n")
os.chmod(path + ".tmp", 0o600); os.replace(path + ".tmp", path)
print("已登記", "、".join(changed), "備份", bak)
