package org.gslab.datasource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import org.gslab.datasource.DataSourceConfig.Source;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * 用 HTTP 執行具名查詢（getData 的 http 連接器）：依查詢設定組出網址與 body，參數只能填在宣告的位置並經過編碼。
 * 只讀設定裡寫好的路徑、不跟隨轉址、有逾時與大小上限，組出來的網址不能換主機或跳出路徑。
 */
public final class HttpDataConnector {

    static final int MAX_PATH_LENGTH = 1024;

    /** 讀取結果；body 是原始位元組，sha256 是 body 的雜湊（十六進位） */
    public record Fetch(int status, String contentType, byte[] body, String sha256, long elapsedMs) {}

    /** 組好的請求（測試與 log 用） */
    public record Target(String method, URI uri, String body) {}

    /** 回應超過來源的 maxBytes */
    public static final class TooLargeException extends IOException {
        public TooLargeException(String message) {
            super(message);
        }
    }

    private final HttpClient client;

    public HttpDataConnector() {
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * 依查詢與檢查過的參數組出請求。
     *
     * @param params {@link QueryDef#checkParams} 的結果
     * @throws IllegalArgumentException 組出來的網址不安全
     */
    public static Target target(Source s, QueryDef q, Map<String, Object> params) {
        // 路徑：{參數} 整段 URL 編碼（/ 會變成 %2F，跳不出這一段）
        StringBuilder path = new StringBuilder();
        Matcher m = QueryDef.PLACEHOLDER.matcher(q.path());
        int last = 0;
        while (m.find()) {
            path.append(q.path(), last, m.start());
            String v = String.valueOf(params.get(m.group(1)));
            if (v.equals(".") || v.equals("..")) {
                throw new IllegalArgumentException("parameter " + m.group(1) + " must not be . or ..");
            }
            path.append(encode(v));
            last = m.end();
        }
        path.append(q.path().substring(last));

        // 查詢字串：用到沒填的選填參數時整項拿掉
        StringBuilder qs = new StringBuilder();
        for (Map.Entry<String, String> e : q.query().entrySet()) {
            String v = fill(e.getValue(), params);
            if (v == null) {
                continue;
            }
            qs.append(qs.length() == 0 ? '?' : '&').append(encode(e.getKey())).append('=').append(encode(v));
        }

        URI u;
        try {
            u = URI.create(s.baseUrl().toString() + path + qs);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("cannot build a URL for query " + q.name() + ": " + e.getMessage());
        }
        if (!s.baseUrl().getHost().equalsIgnoreCase(u.getHost()) || s.baseUrl().getPort() != u.getPort()) {
            throw new IllegalArgumentException("query " + q.name() + " changes the target host");
        }
        String body = q.body() == null ? null : fillBody(new JSONTokener((String) q.body()).nextValue(), params).toString();
        return new Target(q.method(), u, body);
    }

    static String encode(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 文字範本填參數；用到沒填的參數就回 null */
    static String fill(String template, Map<String, Object> params) {
        Matcher m = QueryDef.PLACEHOLDER.matcher(template);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            Object v = params.get(m.group(1));
            if (v == null) {
                return null;
            }
            m.appendReplacement(b, Matcher.quoteReplacement(String.valueOf(v)));
        }
        m.appendTail(b);
        return b.toString();
    }

    /** body 範本：值剛好是 "{參數}" 時換成參數本身（int 保持數字，沒填是 null）；夾在文字裡的照文字替換 */
    static Object fillBody(Object node, Map<String, Object> params) {
        if (node instanceof JSONObject jo) {
            JSONObject out = new JSONObject();
            for (String k : jo.keySet()) {
                out.put(k, fillBody(jo.get(k), params));
            }
            return out;
        }
        if (node instanceof JSONArray ja) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < ja.length(); i++) {
                out.put(fillBody(ja.get(i), params));
            }
            return out;
        }
        if (node instanceof String s) {
            Matcher whole = QueryDef.PLACEHOLDER.matcher(s);
            if (whole.matches()) {
                Object v = params.get(whole.group(1));
                return v == null ? JSONObject.NULL : v;
            }
            String v = fill(s, params);
            return v == null ? JSONObject.NULL : v;
        }
        return node;
    }

    /** 執行查詢；params 要先經過 {@link QueryDef#checkParams} */
    public Fetch fetch(Source s, QueryDef q, Map<String, Object> params, String nodeName)
            throws IOException, InterruptedException {
        Target t = target(s, q, params);
        HttpRequest.Builder rb = HttpRequest.newBuilder(t.uri())
                .timeout(Duration.ofMillis(s.timeoutMs()))
                .header("Accept", "application/json, text/csv;q=0.9, */*;q=0.5")
                .header("X-HiBA-Node", nodeName == null ? "unknown" : nodeName);
        if (t.body() != null) {
            rb.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(t.body(), StandardCharsets.UTF_8));
        } else if (t.method().equals("POST")) {
            rb.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            rb.GET();
        }
        long t0 = System.nanoTime();
        HttpResponse<InputStream> resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        try (InputStream in = resp.body()) {
            body = in.readNBytes(s.maxBytes() + 1);
        }
        if (body.length > s.maxBytes()) {
            throw new TooLargeException("response from " + s.name() + " is larger than " + s.maxBytes() + " bytes");
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        String ct = resp.headers().firstValue("Content-Type").orElse("");
        return new Fetch(resp.statusCode(), ct, body, DataRecord.sha256Hex(body), ms);
    }
}
