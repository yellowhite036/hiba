package org.gslab.datasource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * 把來源系統的原始回應整理成查詢宣告的樣子：用 {@code rows} 找到資料列、用 {@code fields} 改欄位名稱與值。
 * 兩者都沒寫就原樣回傳。這裡不認識任何系統：怎麼對應全看查詢設定。
 */
public final class ResultShaper {

    private ResultShaper() {}

    /**
     * @param body 整理後的內容
     * @param rows 資料列筆數（結果是陣列時），否則 null
     * @param unmappedValues 有值對應表、但值不在表裡的次數（原值照回）
     */
    public record Shaped(byte[] body, String contentType, Integer rows, int unmappedValues) {}

    public static Shaped shape(QueryDef q, HttpDataConnector.Fetch f) throws IOException {
        boolean json = f.contentType().toLowerCase().contains("json");
        if (q.rows() == null && q.fields().isEmpty()) {
            return new Shaped(f.body(), f.contentType(), json ? countRows(f.body()) : null, 0);
        }
        Object root = null;
        try {
            root = new JSONTokener(new String(f.body(), StandardCharsets.UTF_8)).nextValue();
        } catch (JSONException e) {
            // 下面一起處理
        }
        if (!(root instanceof JSONObject) && !(root instanceof JSONArray)) {
            throw new IOException("query " + q.name() + " uses rows/fields but the response is not a JSON object or array");
        }
        Object node = q.rows() == null ? root : at(root, q.rows());
        if (node == null) {
            throw new IOException("query " + q.name() + ": rows " + q.rows() + " is not in the response");
        }
        int[] unmapped = {0};
        Object out;
        Integer count = null;
        if (node instanceof JSONArray arr) {
            JSONArray a = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                a.put(mapRow(q, arr.get(i), unmapped));
            }
            out = a;
            count = a.length();
        } else {
            out = mapRow(q, node, unmapped);
        }
        return new Shaped(out.toString().getBytes(StandardCharsets.UTF_8), "application/json; charset=utf-8", count,
                unmapped[0]);
    }

    private static Integer countRows(byte[] body) {
        try {
            return new JSONTokener(new String(body, StandardCharsets.UTF_8)).nextValue() instanceof JSONArray a
                    ? a.length()
                    : null;
        } catch (JSONException e) {
            return null;
        }
    }

    /** 點號路徑：$ 是整個；$.a.b 往下找，找不到回 null */
    static Object at(Object root, String path) {
        Object cur = root;
        if (path.equals("$")) {
            return cur;
        }
        for (String k : path.substring(2).split("\\.")) {
            if (!(cur instanceof JSONObject o) || !o.has(k)) {
                return null;
            }
            cur = o.get(k);
        }
        return cur;
    }

    private static Object mapRow(QueryDef q, Object row, int[] unmapped) {
        if (q.fields().isEmpty() || !(row instanceof JSONObject src)) {
            return row;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, QueryDef.FieldMap> e : q.fields().entrySet()) {
            Object v = fieldAt(src, e.getValue().from());
            if (v == null) {
                continue; // 對不上的欄位不填
            }
            Map<String, String> map = e.getValue().map();
            if (!map.isEmpty() && v != JSONObject.NULL) {
                String mapped = map.get(String.valueOf(v));
                if (mapped != null) {
                    v = mapped;
                } else {
                    unmapped[0]++;
                }
            }
            out.put(e.getKey(), v);
        }
        return new JSONObject(out);
    }

    private static Object fieldAt(JSONObject row, String from) {
        if (row.has(from)) {
            return row.get(from);
        }
        Object cur = row;
        List<String> parts = new ArrayList<>(List.of(from.split("\\.")));
        for (String k : parts) {
            if (!(cur instanceof JSONObject o) || !o.has(k)) {
                return null;
            }
            cur = o.get(k);
        }
        return cur;
    }
}
