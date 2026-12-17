package org.gslab.datasource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import org.gslab.datasource.DataSourceConfig.Source;

/**
 * 用 HTTP GET 讀本機系統的 API（getData 的連接器）。只讀、不跟隨轉址、有逾時與大小上限，
 * 路徑必須在該來源的 allow 前綴底下，且不能用 ..、編碼過的 / . \ 等方式跳出。
 */
public final class HttpDataConnector {

    static final int MAX_PATH_LENGTH = 1024;

    /** 讀取結果；body 是原始位元組，sha256 是 body 的雜湊（十六進位） */
    public record Fetch(int status, String contentType, byte[] body, String sha256, long elapsedMs) {}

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
     * 檢查要讀的路徑（可含 ?query）。
     *
     * @return null 表示可以讀；否則是不行的原因
     */
    public static String checkPath(Source s, String path) {
        if (path == null || path.isEmpty()) {
            return "path is required";
        }
        if (path.length() > MAX_PATH_LENGTH) {
            return "path is too long";
        }
        if (!path.startsWith("/") || path.startsWith("//")) {
            return "path must start with a single /";
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\' || c == '#') {
                return "path contains a space, control character, \\ or #";
            }
            if (c > 0x7e) {
                return "path must be ASCII (percent-encode non-ASCII characters, e.g. %E5%8F%B0)";
            }
        }
        int q = path.indexOf('?');
        String p = q < 0 ? path : path.substring(0, q);
        String lower = p.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")) {
            return "path must not contain encoded '.', '/', '\\' or NUL";
        }
        for (String seg : p.split("/", -1)) {
            if (seg.equals("..") || seg.equals(".")) {
                return "path must not contain . or .. segments";
            }
        }
        boolean allowed = false;
        for (String prefix : s.allow()) {
            if (p.startsWith(prefix)) {
                allowed = true;
                break;
            }
        }
        if (!allowed) {
            return "path " + p + " is not allowed for data source " + s.name() + " (allowed: " + s.allow() + ")";
        }
        try {
            URI u = target(s, path);
            if (!s.baseUrl().getHost().equalsIgnoreCase(u.getHost()) || s.baseUrl().getPort() != u.getPort()) {
                return "path changes the target host";
            }
        } catch (IllegalArgumentException e) {
            return "path is not a valid URL path (percent-encode non-ASCII characters): " + e.getMessage();
        }
        return null;
    }

    static URI target(Source s, String path) {
        return URI.create(s.baseUrl().toString() + path);
    }

    /** 讀取；呼叫前要先用 {@link #checkPath} 檢查 */
    public Fetch fetch(Source s, String path, String nodeName) throws IOException, InterruptedException {
        String bad = checkPath(s, path);
        if (bad != null) {
            throw new IllegalArgumentException(bad);
        }
        HttpRequest req = HttpRequest.newBuilder(target(s, path))
                .timeout(Duration.ofMillis(s.timeoutMs()))
                .header("Accept", "application/json, text/csv;q=0.9, */*;q=0.5")
                .header("X-HiBA-Node", nodeName == null ? "unknown" : nodeName)
                .GET()
                .build();
        long t0 = System.nanoTime();
        HttpResponse<InputStream> resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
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
