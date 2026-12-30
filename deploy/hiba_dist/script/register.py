#!/usr/bin/env python3
"""把這台的腳本執行服務登記到 HiBA 的 DataSources（script＋IP 末碼），先備份 env.json"""
import json, os, shutil, socket, time
path = os.path.expanduser(os.environ.get("HIBA_ENV", "~/HiBA/env.json"))
obj = r"(?s)\{.*\}"
want = {"type": "http", "url": "http://127.0.0.1:8313", "timeoutMs": 50000, "queries": {"run": {"method": "POST", "path": "/run", "body": {"script": "{script}", "variables": "{variables}"}, "params": {
    "script": {"type": "string", "pattern": obj, "maxLength": 3900}, "variables": {"type": "string", "pattern": obj, "maxLength": 1000, "required": False}}}}}
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as k:  # 只查路由，不會送出封包
    k.connect(("192.0.2.1", 9)); name = "script" + k.getsockname()[0].rsplit(".", 1)[1]
with open(path, encoding="utf-8") as f:
    env = json.load(f)
have = env.setdefault("DataSources", {})
if have.get(name) == want:
    print("已經登記過，沒有變更"); raise SystemExit
have[name] = want
bak = path + ".bak." + time.strftime("%Y%m%d-%H%M%S"); shutil.copy2(path, bak)
with open(path + ".tmp", "w", encoding="utf-8") as f:
    json.dump(env, f, ensure_ascii=False, indent=4); f.write("\n")
os.chmod(path + ".tmp", 0o600); os.replace(path + ".tmp", path)
print("已登記", name, "備份", bak, "，HiBA 重啟後生效")
