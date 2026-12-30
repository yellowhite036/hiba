#!/usr/bin/env python3
"""把問題經本機 HiBA 節點送到別台（getData 任務，要 Validator 簽章才會執行），以及查出送來的問題是誰發起的。"""
import json, os, re, urllib.error, urllib.request

HIBA = os.environ.get("HIBA_URL", "http://localhost:8092").rstrip("/")
LOG = os.path.expanduser(os.environ.get("HIBA_LOG", "~/HiBA/logs/hiba.log"))


class LinkError(Exception):
    def __init__(self, msg, retry=False):
        super().__init__(msg)
        self.retry = retry


def http(path, body=None, timeout=90):
    req = urllib.request.Request(HIBA + path, None if body is None else json.dumps(body).encode(), {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.load(r)
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read())
        except ValueError:
            raise LinkError(f"HiBA 回覆錯誤 {e.code}", True)
    except (OSError, ValueError):
        raise LinkError("連不上這台的 HiBA", True)


def ask_log(body):
    """問 AI 的鏈上紀錄（HiBA 只把雜湊寫上鏈）。None：這台的 HiBA 沒有這個功能或還沒啟用"""
    r = http("/ask-log", body, timeout=30)
    if r.get("state") == "off" or "state" not in r and "error" not in r:
        return None
    if "state" not in r:  # 舊版 HiBA 會當成任務，回「缺少 serviceName」
        if "serviceName" in str(r["error"]):
            return None
        raise LinkError("寫入紀錄失敗：" + str(r["error"])[:200])
    return r


def targets():
    """在線節點裡，有 AI 問答的來源 → 節點名稱"""
    out = {}
    for n in http("/api/nodes", timeout=8).get("nodes", []):
        if n.get("status") == "online":
            for q in str((n.get("resources") or {}).get("dataSource", "")).strip("[]").split(","):
                m = re.fullmatch(r"\s*(ai\d{1,3})/ask\s*", q)
                if m:
                    out[m[1]] = n.get("name")
    return out


def local_sources():
    """這台自己登記、指到本機 AI 問答服務的來源名稱"""
    if os.environ.get("AI_SOURCE"):  # Windows：AI 的帳號讀不到 env.json，由安裝程式告訴它
        return {os.environ["AI_SOURCE"]}
    try:
        conf = json.load(open(os.path.expanduser("~/HiBA/env.json"), encoding="utf-8")).get("DataSources") or {}
        return {n for n, d in conf.items() if isinstance(d, dict) and str(d.get("url", "")).endswith(":8312")}
    except (OSError, ValueError, AttributeError):
        return set()


def call(source, query, params):
    r = http("/", {"serviceName": "getData", "requestName": "getData", "source": source, "query": query, "params": params})
    d = r.get("data") or {}
    if not r.get("success"):
        msg = str((r.get("error") or {}).get("message") or r.get("message") or "沒有說明")
        m = re.search(r'returned HTTP (\d+).*?"error": "([^"]+)"', msg)
        if m:  # 對方的 AI 服務明確拒絕
            raise LinkError(m[2])
        if "cannot connect" in msg:
            raise LinkError("對方的 AI 服務沒有在執行", True)
        if "Timeout" in msg:
            raise LinkError("HiBA 等不到回覆（對方離線，或在線的 Validator 不夠）", True)
        raise LinkError("HiBA 沒有完成：" + msg[:200], True)
    if d.get("verified") is not True:
        raise LinkError("雜湊驗證沒有通過，回答不予顯示")
    return d.get("json") or {}, d.get("node")


def open_log():
    if os.name == "nt":  # 不擋住 HiBA 換紀錄檔
        import win_file
        return win_file.open_shared(LOG)
    return open(LOG, "rb")


def initiator(sha12):
    """用回覆的雜湊在 HiBA 紀錄找出同一個任務 → (發起節點, 有效簽章數)；分不清就回 None。"""
    try:
        with open_log() as f:
            f.seek(max(0, os.path.getsize(LOG) - 400_000))
            lines = f.read().decode("utf-8", "replace").splitlines()
    except OSError:
        return None
    auth, running = {}, {}
    for l in lines:
        try:
            d = json.loads(l)
        except ValueError:
            continue
        msg, rid, logger = str(d.get("message")), (d.get("contextMap") or {}).get("requestId"), str(d.get("loggerName"))
        m = re.match(r"\[Auth\] Task authorized: (\d+) valid validator signatures .*?, initiator (\S+)", msg)
        if m and rid and logger.endswith("ClientChannelHandlers"):
            auth[rid] = (m[2], int(m[1]))
        elif msg.startswith("[Auth] Local task ") and logger.endswith("AuthorizationService"):  # 主要 broker 自己執行的任務，寫法不同
            m = re.match(r"\[Auth\] Local task (\S+) getData authorized: (\d+) valid validator signatures .*?, initiator (\S+)", msg)
            if m:
                auth[m[1]] = (m[3], int(m[2]))
        elif msg == "Local task distributed" and rid in auth and logger.endswith("DistributionThreadExecutor"):
            running[rid] = (d.get("instant") or {}).get("epochSecond", 0)
        elif msg == "Merge node execution results" and rid:
            running.pop(rid, None)
        elif msg == "start task" and rid and (d.get("contextMap") or {}).get("service") == "getData":
            running[rid] = (d.get("instant") or {}).get("epochSecond", 0)
        elif msg == "end task" and rid:
            running.pop(rid, None)
        elif msg.startswith("[getData] ai") and "/ask -> HTTP 200" in msg and f"sha256 {sha12}" in msg and logger.endswith("getDataExecutor"):
            now = (d.get("instant") or {}).get("epochSecond", 0)
            live = [k for k, t in running.items() if now - t <= 60]  # 沒正常結束的舊任務不算
            return auth.get(live[0]) if len(live) == 1 else None
    return None
