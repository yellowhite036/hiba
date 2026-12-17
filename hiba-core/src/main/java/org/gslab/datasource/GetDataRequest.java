package org.gslab.datasource;

import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * getData 請求的形狀：{@code {"source": "...", "query": "...", "params": {...}}}。
 *
 * <p>{@code params} 在節點之間以 JSON 文字傳送（任務內容要能序列化、能算雜湊給 Validator 簽），
 * 所以發起端先用 {@link #normalize} 轉成文字，執行端再用 {@link #params} 解開。
 * 第一版的 {@code path} 請求已停用，一律拒絕。
 */
public final class GetDataRequest {

    public static final String PATH_REMOVED = "getData path requests were removed in v2: ask for a named query, "
            + "e.g. {\"serviceName\":\"getData\",\"source\":\"<source>\",\"query\":\"<query>\",\"params\":{...}}";
    static final int MAX_PARAMS_LENGTH = 4096;

    private GetDataRequest() {}

    /** params 是物件就轉成 JSON 文字（放回同一個 Map）；其他形狀不動，留給 {@link #problem} 判斷 */
    public static void normalize(Map<String, Object> req) {
        Object p = req.get("params");
        if (p instanceof JSONObject jo) {
            req.put("params", jo.toString());
        } else if (p instanceof Map<?, ?> m) {
            req.put("params", new JSONObject(m).toString());
        } else if (p == JSONObject.NULL) {
            req.remove("params");
        }
    }

    /** @return null 表示形狀正確；否則是錯在哪 */
    public static String problem(Map<String, Object> req) {
        if (req.containsKey("path")) {
            return PATH_REMOVED;
        }
        if (!(req.get("source") instanceof String s) || s.isBlank()) {
            return "getData needs \"source\"";
        }
        if (!(req.get("query") instanceof String q) || q.isBlank()) {
            return "getData needs \"query\" (the name of a query the data source offers)";
        }
        Object p = req.get("params");
        if (p != null) {
            if (!(p instanceof String text)) {
                return "getData \"params\" must be an object";
            }
            if (text.length() > MAX_PARAMS_LENGTH) {
                return "getData \"params\" is longer than " + MAX_PARAMS_LENGTH + " characters";
            }
            try {
                params(text);
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
        }
        return null;
    }

    /** 解開 params 文字；null 或空字串是沒有參數 */
    public static Map<String, Object> params(Object text) {
        if (text == null || text instanceof String s && s.isBlank()) {
            return Map.of();
        }
        if (!(text instanceof String s)) {
            throw new IllegalArgumentException("getData \"params\" must be an object");
        }
        try {
            JSONObject o = new JSONObject(s);
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            for (String k : o.keySet()) {
                Object v = o.get(k);
                if (v instanceof JSONObject || v instanceof org.json.JSONArray) {
                    throw new IllegalArgumentException("getData parameter " + k + " must be a single value");
                }
                out.put(k, v);
            }
            return out;
        } catch (JSONException e) {
            throw new IllegalArgumentException("getData \"params\" must be an object");
        }
    }
}
