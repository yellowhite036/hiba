package org.gslab.datasource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONTokener;

/**
 * getData 一次讀取的紀錄：在資料來源節點產生，沿 HiBA 連線送回請求節點。
 *
 * <p>內容是依具名查詢整理過的結果，用 gzip 壓縮成 {@code bodyGzip}（byte[]）傳送：節點間每則訊息上限 30 KB（HiBAFrameDecoder），
 * 壓縮後超過 {@link #MAX_TRANSFER_BYTES} 就不傳，請求端應改用篩選／分頁。{@code sha256} 是送回內容的雜湊，
 * 請求節點解壓後會重算比對（{@code verified}）；{@code sourceSha256} 是來源系統原始回應的雜湊（稽核用）。
 */
public final class DataRecord {

    /** 壓縮後的內容上限；要留空間給訊息其他欄位、TPM 簽章與授權憑證 */
    public static final int MAX_TRANSFER_BYTES = 20 * 1024;

    private DataRecord() {}

    /** 壓縮後仍超過 {@link #MAX_TRANSFER_BYTES} */
    public static final class TooLargeToTransferException extends IOException {
        public TooLargeToTransferException(String message) {
            super(message);
        }
    }

    /**
     * @param params 請求帶來的參數（JSON 文字，稽核用；可為 null）
     * @param raw 來源系統的原始回應
     * @param shaped 依查詢整理後的內容（送回去的就是這個）
     */
    public static Map<String, Object> of(String source, QueryDef q, String params, String node,
            HttpDataConnector.Fetch raw, ResultShaper.Shaped shaped) throws IOException {
        byte[] gz = gzip(shaped.body());
        if (gz.length > MAX_TRANSFER_BYTES) {
            throw new TooLargeToTransferException("result of " + source + "/" + q.name() + " is " + shaped.body().length
                    + " bytes (" + gz.length + " compressed), over the " + MAX_TRANSFER_BYTES
                    + "-byte transfer limit; narrow it with parameters");
        }
        Map<String, Object> r = new HashMap<>();
        r.put("source", source);
        r.put("query", q.name());
        if (params != null) {
            r.put("params", params);
        }
        if (q.returns() != null) {
            r.put("returns", q.returns());
        }
        if (shaped.rows() != null) {
            r.put("rows", shaped.rows());
        }
        r.put("node", node);
        r.put("status", raw.status());
        r.put("contentType", shaped.contentType());
        r.put("bytes", shaped.body().length);
        r.put("sha256", sha256Hex(shaped.body()));
        r.put("sourceSha256", raw.sha256());
        r.put("fetchedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX").format(new Date()));
        r.put("elapsedMs", raw.elapsedMs());
        r.put("bodyGzip", gz);
        return r;
    }

    /** 從各種形狀的結果找出讀取紀錄：執行節點的 {data}、broker 的 {result:{data}}（最多往下找 3 層） */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> find(Map<String, Object> result) {
        Map<String, Object> m = result;
        for (int depth = 0; m != null && depth < 3; depth++) {
            if (m.get("data") instanceof Map<?, ?> d && ((Map<String, Object>) d).get("bodyGzip") instanceof byte[]) {
                return (Map<String, Object>) d;
            }
            m = m.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : null;
        }
        return null;
    }

    /** 找出結果裡的失敗原因（同 {@link #find} 的形狀） */
    @SuppressWarnings("unchecked")
    public static String findError(Map<String, Object> result) {
        Map<String, Object> m = result;
        for (int depth = 0; m != null && depth < 3; depth++) {
            for (String k : new String[] {"errorMessage", "error"}) {
                if (m.get(k) instanceof String s && !s.isEmpty()) {
                    return s;
                }
            }
            m = m.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : null;
        }
        return null;
    }

    /**
     * 給 HTTP 呼叫者的資料：解壓成 body（UTF-8 文字），重算雜湊放在 verified；內容是 JSON 時另外放解析後的 json。
     */
    public static Map<String, Object> toResponse(Map<String, Object> record) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : new String[] {"source", "query", "params", "returns", "rows", "node", "status", "contentType",
                "bytes", "sha256", "sourceSha256", "fetchedAt", "elapsedMs"}) {
            if (record.containsKey(k)) {
                out.put(k, record.get(k));
            }
        }
        byte[] raw = gunzip((byte[]) record.get("bodyGzip"), 64 * 1024 * 1024);
        out.put("verified", sha256Hex(raw).equals(record.get("sha256")));
        String body = new String(raw, StandardCharsets.UTF_8);
        String ct = String.valueOf(record.getOrDefault("contentType", "")).toLowerCase();
        if (ct.contains("json")) {
            try {
                out.put("json", new JSONTokener(body).nextValue());
            } catch (RuntimeException e) {
                // 不是合法 JSON 就只給 body
            }
        }
        out.put("body", body);
        return out;
    }

    public static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(64, data.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(data);
        }
        return bos.toByteArray();
    }

    public static byte[] gunzip(byte[] data, int maxBytes) throws IOException {
        if (data == null) {
            throw new IOException("no content");
        }
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] out = in.readNBytes(maxBytes + 1);
            if (out.length > maxBytes) {
                throw new IOException("content is larger than " + maxBytes + " bytes");
            }
            return out;
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder b = new StringBuilder(h.length * 2);
            for (byte x : h) {
                b.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
            }
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
