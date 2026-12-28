#!/usr/bin/env python3
"""HiBA 唯讀 MCP 工具（stdio，只用標準函式庫）。資料一律經本機 HiBA 節點的 getData 讀取。"""
import concurrent.futures, json, os, sys, time, urllib.request

HIBA = os.environ.get("HIBA_URL", "http://localhost:8092").rstrip("/")
LOG = os.path.expanduser(os.environ.get("HIBA_MCP_LOG", "~/.local/state/hiba_mcp.log"))
ENV = os.path.expanduser("~/HiBA/env.json")
MAX_CHARS = 12000  # 模型上下文只有 32K，單次回傳要有上限

# 只是說明文字；能查什麼以 HiBA 節點回報的清單為準
HINTS = {
    "erp/summary": "ERP 摘要", "erp/orders": "訂單清單；params 可給 status", "erp/order": "單一訂單；params 必填 orderId",
    "mes/workorders": "工單", "mes/lots": "批號", "mes/stations": "工站", "wms/picks": "揀貨單",
    "qms/inspections": "檢驗紀錄", "qms/ncrs": "不合格品報告（NCR）", "scada/machines": "機台狀態",
}
AUTO = "/catalog"  # 有本機盤點程式的節點會提供 <名稱>/catalog 和 <名稱>/read
TOOLS = [
    {"name": "find_systems",
     "description": "找出目前可以讀的所有系統（ERP、MES、WMS…），不需要知道裝在哪。使用者問到任何公司系統的資料時，先用這個。",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "read_system",
     "description": "讀 find_systems 裡 readWith 是 read_system 的系統。回傳已算好的 matched 筆數、statusCounts、sumTotal，直接引用，不要自己加總。",
     "inputSchema": {"type": "object", "required": ["location", "system", "object"], "properties": {
         "location": {"type": "string"}, "system": {"type": "string"}, "object": {"type": "string"},
         "status": {"type": "string", "description": "只留這個狀態，用 find_systems 列出的文字"},
         "customer": {"type": "string", "description": "客戶名稱包含的文字"},
         "ref": {"type": "string", "description": "單號，會附上明細"},
         "limit": {"type": "integer", "minimum": 1, "maximum": 60}, "offset": {"type": "integer", "minimum": 0}}}},
    {"name": "hiba_read_data",
     "description": "讀 find_systems 裡 readWith 是 hiba_read_data 的系統，query 用它列出的名稱，例如 erp/orders。要計數時看回傳的 matched，不要自己數。",
     "inputSchema": {"type": "object", "required": ["query"], "properties": {
         "query": {"type": "string"},
         "params": {"type": "object", "description": "查詢本身的條件", "additionalProperties": {"type": "string"}},
         "filter": {"type": "object", "description": "讀到後再篩選，欄位值要完全相同，例如 {\"status\":\"open\"}",
                    "additionalProperties": {"type": "string"}},
         "offset": {"type": "integer", "minimum": 0}, "limit": {"type": "integer", "minimum": 1, "maximum": 100}}}},
    {"name": "hiba_status", "description": "列出 HiBA 節點在線或離線。讀取失敗時用來找原因。",
     "inputSchema": {"type": "object", "properties": {}}},
]


class ToolError(Exception):
    pass


def http(path, body=None):
    req = urllib.request.Request(HIBA + path, None if body is None else json.dumps(body).encode(),
                                 {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            return json.load(r)
    except (OSError, ValueError) as e:
        raise ToolError(f"連不上本機 HiBA：{e}")


def nodes():
    return http("/api/nodes").get("nodes", [])


def hiba_status(_):
    return {"nodes": [{"name": n.get("name"), "status": n.get("status")} for n in nodes()]}


def local_sources():
    """這台自己登記的查詢。讀自己的資料不需要其他節點，總機切換時也能用。"""
    try:
        conf = json.load(open(ENV, encoding="utf-8")).get("DataSources") or {}
        return {f"{n}/{q}" for n, d in conf.items() for q in d.get("queries") or {}}
    except (OSError, ValueError, AttributeError):
        return set()


def announced():
    """回傳 ({查詢: 節點}, 有沒有看到任何在線節點)"""
    out, online = {q: "本機" for q in local_sources()}, False
    try:
        ns = nodes()
    except ToolError:
        ns = []
    for n in ns:
        if n.get("status") == "online":
            online = True
            for q in str((n.get("resources") or {}).get("dataSource", "")).strip("[]").split(","):
                if "/" in q:
                    out[q.strip()] = n.get("name")
    return out, online


def fetch(query, params=None):
    source, name = query.split("/", 1)
    body = {"serviceName": "getData", "requestName": "getData", "source": source, "query": name}
    if params:
        body["params"] = params
    r = http("/", body)
    d = r.get("data") or {}
    if not r.get("success"):
        raise ToolError(f"讀取失敗，沒有任何資料：{(r.get('error') or {}).get('message')}")
    if d.get("verified") is not True:
        raise ToolError("雜湊驗證沒有通過，資料不予提供")
    if int(d.get("status") or 200) >= 400:
        raise ToolError(f"來源系統拒絕：{(d.get('json') or {}).get('error') if isinstance(d.get('json'), dict) else d.get('status')}")
    return r, d


def with_hint(source, names):
    return [{"query": f"{source}/{n}", **({"內容": HINTS[f"{source}/{n}"]} if f"{source}/{n}" in HINTS else {})} for n in names]


def check_source(source, names):
    """沒有盤點程式的節點：實際讀一次，確認系統有開。"""
    n = next((x for x in ("summary", "stations", "machines") if x in names), names[0])
    try:
        fetch(f"{source}/{n}")
    except ToolError as e:
        if "Invalid parameter" not in str(e) and "Missing" not in str(e):
            return str(e)[:200]
    return None


def find_systems(_):
    have, online = announced()
    ok, bad, seen, group = [], [], set(), {}
    for q, node in sorted(have.items()):
        if not q.endswith(AUTO):
            continue
        loc = q[:-len(AUTO)]
        seen.add(loc)
        try:
            d = fetch(q)[1]
        except ToolError as e:
            bad.append({"name": f"{loc} 的盤點程式", "node": node, "reason": str(e)[:200]})
            continue
        node, cat = d.get("node") or node, d.get("json") or {}
        for s in cat.get("systems", []):
            if s.pop("readable", False):
                ok.append({"name": s["name"], "category": s["category"], "node": node, "readWith": "read_system",
                           "location": loc, "system": s["system"], "objects": s["objects"]})
            elif s.get("category") != "未知":
                bad.append({"name": s["name"], "category": s["category"], "node": node, "reason": s.get("reason")})
        for r in cat.get("sources", []):
            seen.add(r["source"])
            e = {"name": r.get("name") or r["source"], "category": r.get("category") or r["source"].upper(), "node": node}
            if r["running"]:
                ok.append({**e, "readWith": "hiba_read_data", "queries": with_hint(r["source"], r["queries"])})
            else:
                bad.append({**e, "reason": "有登記，但系統現在沒有開"})
    for q, node in sorted(have.items()):
        src, name = q.split("/", 1)
        if src not in seen and name not in ("ask", "result"):
            group.setdefault((src, node), []).append(name)
    with concurrent.futures.ThreadPoolExecutor(4) as ex:
        for (src, node), err in zip(group, ex.map(lambda k: check_source(k[0], group[k]), group)):
            e = {"name": src, "category": src.upper(), "node": node}
            if err:
                bad.append({**e, "reason": err})
            else:
                ok.append({**e, "readWith": "hiba_read_data", "queries": with_hint(src, group[(src, node)])})
    out = {"systems": ok, "notReadable": bad}
    if not online:
        out["note"] = "HiBA 正在切換或剛啟動，目前只列出這台自己的系統；其他節點不是沒有系統，請使用者約半分鐘後再問。"
    return out


def read_system(a):
    p = {k: str(a[k]) for k in ("system", "object", "status", "customer", "ref", "limit", "offset") if a.get(k) not in (None, "")}
    q = f"{a.get('location')}/read"
    if q not in announced()[0]:
        raise ToolError(f"沒有這個 location：{a.get('location')}。先用 find_systems 查")
    r, d = fetch(q, p)
    return {"node": d.get("node"), "verified": True, "sha256": d.get("sha256"), "requestId": r.get("requestId"),
            "fetchedAt": d.get("fetchedAt"), **(d.get("json") or {})}


def hiba_read_data(a):
    q = a.get("query")
    have = announced()[0]
    if q not in have:
        raise ToolError(f"沒有在線節點提供 {q}。目前可用：{', '.join(sorted(have))}")
    r, d = fetch(q, a.get("params"))
    out = {"node": d.get("node"), "query": q, "verified": True, "sha256": d.get("sha256"),
           "fetchedAt": d.get("fetchedAt"), "requestId": r.get("requestId")}
    data = d.get("json")
    if not isinstance(data, list):
        text = json.dumps(data if data is not None else d.get("body"), ensure_ascii=False)
        if len(text) > MAX_CHARS:
            raise ToolError("資料太大，請改用條件較小的查詢")
        out["data"] = data if data is not None else d.get("body")
        return out
    rows = data
    flt = a.get("filter") or {}
    if flt and rows:
        unknown = [k for k in flt if not any(k in x for x in rows)]
        if unknown:
            raise ToolError(f"沒有欄位 {unknown}。欄位有：{[k for k in rows[0] if not k.startswith('_')]}")
        rows = [x for x in rows if all(str(x.get(k)) == str(v) for k, v in flt.items())]
    start = int(a.get("offset") or 0)
    page, size = [], 0
    for x in rows[start:start + int(a.get("limit") or 50)]:
        x = {k: v for k, v in x.items() if not k.startswith("_") and v not in (None, "")}
        size += len(json.dumps(x, ensure_ascii=False))
        if page and size > MAX_CHARS:
            break
        page.append(x)
    out.update(total=len(data), matched=len(rows), offset=start, returned=len(page), rows=page)
    if start + len(page) < len(rows):
        out["nextOffset"] = start + len(page)
    return out


def log(name, args, result, err, t0):
    try:
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        rec = {"at": time.strftime("%Y-%m-%d %H:%M:%S"), "tool": name, "args": args, "ok": err is None,
               "ms": int((time.time() - t0) * 1000)}
        rec.update({"error": err} if err else {k: result[k] for k in ("requestId", "sha256", "matched") if k in result})
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
    except OSError as e:
        print(f"寫不進紀錄：{e}", file=sys.stderr)


def call(p):
    name, args, t0 = p.get("name"), p.get("arguments") or {}, time.time()
    fn = {"find_systems": find_systems, "read_system": read_system, "hiba_status": hiba_status,
          "hiba_read_data": hiba_read_data}.get(name)
    result = err = None
    try:
        if not fn:
            raise ToolError(f"沒有這個工具：{name}")
        result = fn(args)
    except ToolError as e:
        err = str(e)
    except Exception as e:
        err = f"工具內部錯誤：{e!r}"
    log(name, args, result, err, t0)
    text = err if err else json.dumps(result, ensure_ascii=False)
    return {"content": [{"type": "text", "text": text}], "isError": err is not None}


def main():
    for line in sys.stdin:
        try:
            m = json.loads(line)
        except ValueError:
            continue
        if "id" not in m or "method" not in m:
            continue
        method, p = m["method"], m.get("params") or {}
        rep = {"jsonrpc": "2.0", "id": m["id"]}
        if method == "initialize":
            rep["result"] = {"protocolVersion": p.get("protocolVersion", "2025-06-18"),
                             "capabilities": {"tools": {}}, "serverInfo": {"name": "hiba", "version": "0.1.0"}}
        elif method == "tools/list":
            rep["result"] = {"tools": TOOLS}
        elif method == "tools/call":
            rep["result"] = call(p)
        elif method == "ping":
            rep["result"] = {}
        else:
            rep["error"] = {"code": -32601, "message": f"unknown method {method}"}
        sys.stdout.buffer.write((json.dumps(rep, ensure_ascii=False) + "\n").encode())
        sys.stdout.buffer.flush()


if __name__ == "__main__":
    main()
