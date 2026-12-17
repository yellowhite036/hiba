package org.gslab.datasource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 一個具名查詢（getData 第二版）：資料擁有者在 env.json 寫好「這個名稱實際讀什麼」，發起者只能指定名稱與參數。
 * 程式裡沒有任何系統的名稱或格式：路徑、參數、欄位對應全部來自設定。
 *
 * <pre>
 * "&lt;查詢名稱&gt;": {
 *   "method": "GET",                                   // GET（預設）或 POST
 *   "path": "/api/items/{id}",                         // {參數} 會逐段做 URL 編碼
 *   "query": { "kind": "a", "since": "{since}" },      // 查詢字串（依名稱排序）；用到沒填的選填參數時整項拿掉
 *   "body": { "ids": "{ids}" },                        // POST 的 JSON 範本，參數只能填在值的位置
 *   "params": { ... },                                 // 見 ParamSpec
 *   "rows": "$.data.items",                            // 資料列在回應的哪裡（點號路徑，$ 是整個回應）
 *   "returns": "&lt;型別名稱&gt;",                       // 型別目錄的名稱（給使用端；G1 只原樣帶回）
 *   "fields": { "itemId": "ITEM_NO",                   // 輸出欄位 ← 來源欄位；寫了就只回列出的欄位
 *               "state": { "from": "STAT", "map": { "10": "open" } } },
 *   "disabled": false
 * }
 * </pre>
 */
public record QueryDef(
        String name,
        String method,
        String path,
        Map<String, String> query,
        Object body,
        Map<String, ParamSpec> params,
        String rows,
        String returns,
        Map<String, FieldMap> fields,
        boolean disabled) {

    /** 一個輸出欄位：從來源的哪個欄位（可用點號往下找），以及值的對應表（對不上的值原樣保留） */
    public record FieldMap(String from, Map<String, String> map) {}

    static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]{0,31})}");
    static final Pattern ROWS = Pattern.compile("\\$(\\.[A-Za-z0-9_-]+)*");
    static final Pattern FIELD = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_ -]{0,63}(\\.[A-Za-z0-9_][A-Za-z0-9_ -]{0,63})*");

    public static QueryDef parse(String name, JSONObject o) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("query name '" + name + "' must be 1-64 letters, digits, '_', '.', '-'");
        }
        if (o == null) {
            throw new IllegalArgumentException("query " + name + " must be an object");
        }
        String method = o.optString("method", "GET").trim().toUpperCase();
        if (!method.equals("GET") && !method.equals("POST")) {
            throw new IllegalArgumentException("query " + name + ": method must be GET or POST");
        }

        Map<String, ParamSpec> params = new LinkedHashMap<>();
        JSONObject ps = o.optJSONObject("params");
        if (ps != null) {
            for (String p : ps.keySet()) {
                params.put(p, ParamSpec.parse(p, ps.optJSONObject(p)));
            }
        }

        String path = o.optString("path", "");
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("?") || path.contains("#")
                || path.contains("\\") || path.length() > HttpDataConnector.MAX_PATH_LENGTH) {
            throw new IllegalArgumentException("query " + name + ": path must start with a single / and have no ?, # or \\");
        }
        for (String seg : PLACEHOLDER.matcher(path).replaceAll("x").split("/", -1)) {
            if (seg.equals(".") || seg.equals("..")) {
                throw new IllegalArgumentException("query " + name + ": path must not contain . or .. segments");
            }
        }
        for (String p : placeholders(path)) {
            ParamSpec s = params.get(p);
            if (s == null) {
                throw new IllegalArgumentException("query " + name + ": path uses undeclared parameter {" + p + "}");
            }
            if (!s.required()) {
                throw new IllegalArgumentException("query " + name + ": path parameter {" + p + "} must be required");
            }
        }

        Map<String, String> query = new TreeMap<>(); // 依名稱排序：JSON 物件沒有順序，排序才每次都一樣
        JSONObject q = o.optJSONObject("query");
        if (q != null) {
            for (String k : q.keySet()) {
                String v = String.valueOf(q.get(k));
                checkDeclared(name, "query." + k, v, params);
                if (!placeholders(k).isEmpty()) {
                    throw new IllegalArgumentException("query " + name + ": parameters are not allowed in query keys");
                }
                query.put(k, v);
            }
        }

        Object body = null;
        if (o.has("body")) {
            if (!method.equals("POST")) {
                throw new IllegalArgumentException("query " + name + ": body is only for POST");
            }
            body = o.get("body");
            if (!(body instanceof JSONObject) && !(body instanceof JSONArray)) {
                throw new IllegalArgumentException("query " + name + ": body must be a JSON object or array");
            }
            checkBody(name, body, params);
            body = body.toString(); // 存成文字：每次使用都重新解析，範本不會被改到
        }

        String rows = o.has("rows") ? o.getString("rows").trim() : null;
        if (rows != null && !ROWS.matcher(rows).matches()) {
            throw new IllegalArgumentException("query " + name + ": rows must look like $ or $.a.b");
        }

        Map<String, FieldMap> fields = new LinkedHashMap<>();
        JSONObject fs = o.optJSONObject("fields");
        if (fs != null) {
            for (String out : fs.keySet()) {
                Object f = fs.get(out);
                String from;
                Map<String, String> map = new LinkedHashMap<>();
                if (f instanceof String s) {
                    from = s;
                } else if (f instanceof JSONObject fo) {
                    from = fo.optString("from", out);
                    JSONObject m = fo.optJSONObject("map");
                    if (m != null) {
                        for (String k : m.keySet()) {
                            map.put(k, String.valueOf(m.get(k)));
                        }
                    }
                } else {
                    throw new IllegalArgumentException("query " + name + ": fields." + out + " must be a string or object");
                }
                if (!FIELD.matcher(from).matches()) {
                    throw new IllegalArgumentException("query " + name + ": fields." + out + " has a bad source field '" + from + "'");
                }
                fields.put(out, new FieldMap(from, Collections.unmodifiableMap(map)));
            }
        }

        String returns = o.has("returns") ? o.getString("returns").trim() : null;
        if (returns != null && !NAME.matcher(returns).matches()) {
            throw new IllegalArgumentException("query " + name + ": bad returns '" + returns + "'");
        }
        return new QueryDef(name, method, path, Collections.unmodifiableMap(query), body,
                Collections.unmodifiableMap(params), rows, returns, Collections.unmodifiableMap(fields),
                o.optBoolean("disabled", false));
    }

    private static void checkDeclared(String name, String where, String template, Map<String, ParamSpec> params) {
        for (String p : placeholders(template)) {
            if (!params.containsKey(p)) {
                throw new IllegalArgumentException("query " + name + ": " + where + " uses undeclared parameter {" + p + "}");
            }
        }
    }

    private static void checkBody(String name, Object node, Map<String, ParamSpec> params) {
        if (node instanceof JSONObject jo) {
            for (String k : jo.keySet()) {
                if (!placeholders(k).isEmpty()) {
                    throw new IllegalArgumentException("query " + name + ": parameters are not allowed in body keys");
                }
                checkBody(name, jo.get(k), params);
            }
        } else if (node instanceof JSONArray ja) {
            for (int i = 0; i < ja.length(); i++) {
                checkBody(name, ja.get(i), params);
            }
        } else if (node instanceof String s) {
            checkDeclared(name, "body", s, params);
        }
    }

    static Set<String> placeholders(String template) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /**
     * 檢查請求帶來的參數：沒宣告的拒絕、必填的不能少、每個值照宣告檢查。
     *
     * @return 參數名稱 → 檢查過的值（int 是 Long，其他是 String）；沒填的選填參數不在裡面
     * @throws IllegalArgumentException 有任何一個不合
     */
    public Map<String, Object> checkParams(Map<String, Object> given) {
        Map<String, Object> in = given == null ? Map.of() : given;
        List<String> unknown = new ArrayList<>();
        for (String k : in.keySet()) {
            if (!params.containsKey(k)) {
                unknown.add(k);
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("query " + name + " has no parameter(s) " + unknown
                    + (params.isEmpty() ? " (it takes none)" : " (it takes " + params.keySet() + ")"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (ParamSpec s : params.values()) {
            Object v = in.get(s.name());
            if (v == null || v == JSONObject.NULL) {
                if (s.required()) {
                    throw new IllegalArgumentException("query " + name + " needs parameter " + s.name());
                }
                continue;
            }
            out.put(s.name(), s.check(v));
        }
        return out;
    }
}
