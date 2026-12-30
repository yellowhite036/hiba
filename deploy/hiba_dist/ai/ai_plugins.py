#!/usr/bin/env python3
"""管理 AI 的插件：一個插件是 plugins/<名稱>/ 一個資料夾，開關後下一個問題就生效，不用重新啟動。
  ai_plugins.py list
  ai_plugins.py on|off 名稱
  ai_plugins.py add 資料夾       加入別的插件（先關著，確認後再 on）
  ai_plugins.py remove 名稱      移除自己加入的插件
  ai_plugins.py build            依目前的開關重寫 AI 的設定（安裝程式用）
資料夾裡要有：plugin.json（name、title、description、version、main，選用 args、show）、main 寫的 MCP 程式（stdio，Python），選用 rules.md（告訴 AI 何時用）。
插件和 AI 用同一個帳號執行，只加入信任的程式。環境變數 AI_ORIGIN 是 local 才是這台網頁問的，能不能給別台看由插件自己檢查。"""
import json, os, re, shutil, subprocess, sys

WIN = os.name == "nt"
APP = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(APP) if WIN else APP
PLUGINS = os.path.join(ROOT, "plugins")
STATE = os.path.join(os.environ["AI_DIR"], "plugins.json") if WIN and os.environ.get("AI_DIR") else os.path.expanduser("~/.config/local_catalog/plugins.json")
BUILTIN = ("system",)  # 安裝程式附的，預設開
RESERVED = ("files", "data", "hiba")
BASE = {"agent": {"files": []}, "agent_local": {"files": ["--auto"], "data": []}}  # agent 只能讀固定資料夾


class Bad(Exception):
    pass


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with os.fdopen(os.open(path + ".tmp", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    os.replace(path + ".tmp", path)


def load(folder):
    """→ 插件的說明；格式不對就丟 Bad"""
    try:
        with open(os.path.join(folder, "plugin.json"), encoding="utf-8-sig") as f:
            d = json.load(f)
    except (OSError, ValueError):
        raise Bad("沒有 plugin.json 或格式不對")
    if not isinstance(d, dict) or not re.fullmatch(r"[a-z][a-z0-9]{1,30}", str(d.get("name"))) or d["name"] in RESERVED:
        raise Bad("name 只能用小寫英文和數字，也不能是 " + "、".join(RESERVED))
    if not re.fullmatch(r"\w[\w-]*\.py", str(d.get("main"))) or not os.path.isfile(os.path.join(folder, d["main"])):
        raise Bad("main 要是資料夾裡的 .py 檔")
    for k in ("args", "show"):
        if not isinstance(d.get(k, []), list) or not all(isinstance(x, str) for x in d.get(k, [])):
            raise Bad(f"{k} 要是文字清單")
    for top, dirs, files in os.walk(folder):
        if any(os.path.realpath(os.path.join(top, x)) != os.path.join(os.path.realpath(top), x) for x in dirs + files):
            raise Bad("裡面不能有捷徑或連結")
    return d


def installed():
    """→ {名稱: 說明 或 錯誤文字}"""
    out = {}
    for n in sorted(os.listdir(PLUGINS)) if os.path.isdir(PLUGINS) else []:
        p = os.path.join(PLUGINS, n)
        if os.path.isdir(p) and not n.startswith("."):
            try:
                out[n] = load(p)
                if out[n]["name"] != n:
                    raise Bad("資料夾名稱和 name 不同")
            except Bad as e:
                out[n] = str(e)
    return out


def enabled():
    try:
        with open(STATE, encoding="utf-8-sig") as f:
            on = json.load(f)["on"]
        return [str(x) for x in on]
    except FileNotFoundError:
        return list(BUILTIN)
    except (OSError, ValueError, KeyError, TypeError):
        return []  # 設定壞掉時全部當成關


def text(*path):
    try:
        with open(os.path.join(*path), encoding="utf-8-sig") as f:
            return f.read().strip() + "\n"
    except FileNotFoundError:
        return ""


def build():
    on = {n: d for n, d in installed().items() if n in enabled() and isinstance(d, dict)}
    python = [sys.executable, "-X", "utf8"] if WIN else ["python3"]
    for name, base in BASE.items():
        cmd = {n: [*python, os.path.join(APP, f"{n}_mcp.py"), *a] for n, a in base.items()}
        cmd.update({n: [*python, os.path.join(PLUGINS, n, d["main"]), *d.get("args", [])] for n, d in on.items()})
        rules = [{"action": a, "resource": "*", "effect": e} for a, e in (("*", "deny"), *((n + "_*", "allow") for n in cmd))]
        write(os.path.join(ROOT, name, "opencode.json"), json.dumps({"$schema": "https://opencode.ai/config.json", "automations": False,
              "mcp": {"servers": {n: {"type": "local", "codemode": False, "command": c} for n, c in cmd.items()}}, "permissions": rules}, ensure_ascii=False, indent=2))
        parts = [text(APP, "AGENTS_files.md"), *(text(PLUGINS, n, "rules.md") for n in on), text(APP, "AGENTS_local.md") if "data" in base else ""]
        write(os.path.join(ROOT, name, "AGENTS.md"), "\n".join(x for x in parts if x))


def switch(name, want):
    have = installed()
    if name not in have:
        raise Bad(f"沒有這個插件：{name}。目前有：{'、'.join(have) or '（沒有）'}")
    if want and not isinstance(have[name], dict):
        raise Bad(f"{name} 不能開：{have[name]}")
    on = [n for n in enabled() if n != name] + ([name] if want else [])
    write(STATE, json.dumps({"on": on}, ensure_ascii=False))
    build()
    print(f"{name} 已{'開啟' if want else '關閉'}，下一個問題開始生效")


def add(folder):
    folder = os.path.abspath(folder)
    d = load(folder)
    to = os.path.join(PLUGINS, d["name"])
    if d["name"] in BUILTIN or os.path.exists(to):
        raise Bad(f"已經有 {d['name']}，要更新請先 remove")
    old = enabled()
    if d["name"] in old:  # 以前開過同名的，也要重新確認
        write(STATE, json.dumps({"on": [n for n in old if n != d["name"]]}))
    shutil.copytree(folder, to, ignore=shutil.ignore_patterns("__pycache__", ".git"))
    print(f"已加入 {d['name']}（{d.get('title', '')}），目前是關的；確認程式可信後再執行 on {d['name']}")


def remove(name):
    if name in BUILTIN:
        raise Bad(f"{name} 是內建的，不能移除，可以用 off 關閉")
    if name not in installed():
        raise Bad(f"沒有這個插件：{name}")
    write(STATE, json.dumps({"on": [n for n in enabled() if n != name]}))
    build()
    shutil.rmtree(os.path.join(PLUGINS, name))
    print(f"已移除 {name}")


def show():
    on = enabled()
    for n, d in installed().items():
        if not isinstance(d, dict):
            print(f"[壞] {n}：{d}")
            continue
        print(f"[{'開' if n in on else '關'}] {n}  {d.get('title', '')} {d.get('version', '')}  {d.get('description', '')}")
        if d.get("show") and n in on:
            r = subprocess.run([sys.executable, "-X", "utf8", os.path.join(PLUGINS, n, d["main"]), *d["show"]], stdin=subprocess.DEVNULL, capture_output=True, encoding="utf-8", errors="replace", timeout=15)
            print("     " + (r.stdout.strip().replace("\n", "\n     ") or "（讀不到設定）"))


def main(a):
    os.umask(0o077)
    if a in ([], ["list"]):
        show()
    elif a == ["build"]:
        build()
    elif len(a) == 2 and a[0] in ("on", "off"):
        switch(a[1], a[0] == "on")
    elif len(a) == 2 and a[0] in ("add", "remove"):
        (add if a[0] == "add" else remove)(a[1])
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8"); sys.stderr.reconfigure(encoding="utf-8")
    try:
        main(sys.argv[1:])
    except (Bad, OSError, subprocess.TimeoutExpired) as e:
        raise SystemExit(f"沒有完成：{e}")
