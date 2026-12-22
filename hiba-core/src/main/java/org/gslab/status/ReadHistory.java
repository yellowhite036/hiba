package org.gslab.status;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 讀檔紀錄（/api/reads）：這台發起過的 getFile 結果。
 *
 * <p>每次讀檔完成時，App.outputResponse 會把完整結果存成 {@code ./response/getFile_<時間>.json}。
 * 這裡依檔名（時間）取最近幾筆，整理成網頁要的欄位：時間、檔名、成功與否、每個檔案的來源節點、雜湊、
 * 鏈上資訊和驗證結果（verification，舊紀錄沒有）。</p>
 */
public final class ReadHistory {

    static final String PREFIX = "getFile_";
    static final int MAX_LIMIT = 200;

    private ReadHistory() {}

    /** @param dir 結果目錄（節點上是 ./response） */
    public static JSONObject list(File dir, int limit) {
        int n = Math.max(1, Math.min(limit, MAX_LIMIT));
        String[] names = dir.list((d, name) -> name.startsWith(PREFIX) && name.endsWith(".json"));
        JSONObject out = new JSONObject();
        JSONArray reads = new JSONArray();
        if (names == null) {
            out.put("total", 0);
            out.put("reads", reads);
            return out;
        }
        List<String> sorted = new ArrayList<>(Arrays.asList(names));
        sorted.sort(Comparator.comparing(ReadHistory::sortKey).reversed());
        for (String name : sorted.subList(0, Math.min(n, sorted.size()))) {
            try {
                String text = Files.readString(new File(dir, name).toPath(), StandardCharsets.UTF_8);
                reads.put(summarize(name, new JSONObject(text)));
            } catch (IOException | JSONException e) {
                reads.put(new JSONObject().put("record", name).put("error", "讀不到這筆紀錄：" + e.getMessage()));
            }
        }
        out.put("total", sorted.size());
        out.put("reads", reads);
        return out;
    }

    /**
     * 檔名是 getFile_yyyy-MM-dd_HH-mm-ss_S.json，毫秒沒有補零（_5 和 _368），補成三位數才能照時間排。
     */
    static String sortKey(String name) {
        String core = name.substring(PREFIX.length(), name.length() - ".json".length());
        int us = core.lastIndexOf('_');
        if (us < 0) {
            return core;
        }
        String ms = core.substring(us + 1);
        return core.substring(0, us) + "_" + "000".substring(Math.min(3, ms.length())) + ms;
    }

    /** 一筆結果 → 網頁用的摘要 */
    static JSONObject summarize(String record, JSONObject r) {
        // 新格式的欄位在最外層；有些舊格式包在 result 裡
        JSONObject body = r;
        JSONObject nested = r.optJSONObject("result");
        if (!r.has("transfers") && nested != null) {
            body = nested;
        }
        JSONObject s = new JSONObject();
        s.put("record", record);
        long time = r.optLong("taskCompletionTime", r.optLong("timestamp", 0));
        if (time > 0) {
            s.put("time", time);
        }
        // 沒有 requestTimeStamp 時，taskExecutionTime 是用「假設花了 30 秒」估的，不是真的耗時
        if (r.has("requestTimeStamp") && r.has("taskExecutionTime")) {
            s.put("seconds", r.optDouble("taskExecutionTime"));
        } else if (r.has("exeTime")) {
            s.put("seconds", r.optDouble("exeTime"));
        }
        s.put("fileName", body.optString("fileName", r.optString("fileName", "")));
        s.put("success", body.optBoolean("transferred", r.optBoolean("transferred", false)));
        String error = firstText(body, r, "errorMessage", "error");
        if (error != null) {
            s.put("error", error);
        }

        JSONArray files = new JSONArray();
        int verified = 0;
        boolean anyVerification = false;
        JSONArray transfers = body.optJSONArray("transfers");
        if (transfers != null) {
            for (int i = 0; i < transfers.length(); i++) {
                JSONObject t = transfers.optJSONObject(i);
                if (t == null) {
                    continue;
                }
                JSONObject f = new JSONObject();
                f.put("sourceNode", t.optString("sourceNode", ""));
                f.put("transferred", t.optBoolean("transferred", false));
                f.put("fileHash", t.optString("fileHash", ""));
                String target = t.optString("targetPath", "");
                String name = t.optString("fileName", s.optString("fileName"));
                if (!target.isEmpty()) {
                    f.put("localPath", target.endsWith("/") ? target + name : target + "/" + name);
                }
                JSONObject meta = t.optJSONObject("fileMetadata");
                if (meta != null) {
                    f.put("fileSize", meta.optLong("fileSize", 0));
                    f.put("uploader", meta.optString("uploader", ""));
                    f.put("uploadTime", meta.optString("uploadTime", ""));
                }
                if (t.has("error")) {
                    f.put("error", t.optString("error"));
                }
                JSONObject v = t.optJSONObject("verification");
                if (v != null) {
                    anyVerification = true;
                    f.put("verification", v);
                    if (v.optBoolean("verified", false)) {
                        verified++;
                    }
                }
                files.put(f);
            }
        }
        // 檔案就在這台：沒有傳輸，結果直接寫在最外層
        if (transfers == null && body.optBoolean("localFile", false)) {
            s.put("local", true);
            JSONObject f = new JSONObject();
            f.put("sourceNode", "本機");
            f.put("transferred", s.optBoolean("success"));
            f.put("fileHash", body.optString("fileHash", ""));
            f.put("localPath", body.optString("filePath", ""));
            f.put("fileSize", body.optLong("fileSize", 0));
            files.put(f);
        }
        s.put("files", files);
        if (anyVerification) {
            s.put("verifiedCount", verified);
        }
        return s;
    }

    private static String firstText(JSONObject a, JSONObject b, String... keys) {
        for (JSONObject o : new JSONObject[] {a, b}) {
            for (String k : keys) {
                Object v = o.opt(k);
                if (v instanceof String str && !str.isBlank()) {
                    return str;
                }
                if (v instanceof JSONObject obj && obj.optString("message", "").length() > 0) {
                    return obj.optString("message");
                }
            }
        }
        return null;
    }
}
