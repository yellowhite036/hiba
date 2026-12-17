package org.gslab.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class HttpDataConnectorTest {

    static final String ORDERS = "[{\"id\":\"SO-202612-001\",\"customer\":\"台灣精密\"}]";
    static HttpServer server;
    static int port;
    static volatile String lastQuery;
    static volatile String lastNodeHeader;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/orders", ex -> {
            lastQuery = ex.getRequestURI().getRawQuery();
            lastNodeHeader = ex.getRequestHeaders().getFirst("X-HiBA-Node");
            send(ex, 200, "application/json; charset=utf-8", ORDERS.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/api/big", ex -> send(ex, 200, "text/plain", new byte[5000]));
        server.createContext("/api/noise", ex -> {
            byte[] b = new byte[40_000];
            new Random(1).nextBytes(b);
            send(ex, 200, "application/octet-stream", b);
        });
        server.createContext("/api/moved", ex -> {
            ex.getResponseHeaders().add("Location", "http://example.com/");
            send(ex, 302, "text/plain", new byte[0]);
        });
        server.start();
        port = server.getAddress().getPort();
    }

    static void send(com.sun.net.httpserver.HttpExchange ex, int status, String ct, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().add("Content-Type", ct);
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(body);
        }
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    static DataSourceConfig.Source source(int maxBytes) {
        return DataSourceConfig.parse(new JSONObject("{\"DataSources\":{\"erp\":{\"url\":\"http://127.0.0.1:" + port
                        + "\",\"allow\":[\"/api/\"],\"maxBytes\":" + maxBytes + "}}}"))
                .source("erp")
                .orElseThrow();
    }

    @Test
    @DisplayName("路徑檢查：只能在 allow 前綴底下，擋 ..、編碼字元、雙斜線、反斜線、空白")
    void pathChecks() {
        DataSourceConfig.Source s = source(1 << 20);
        assertThat(HttpDataConnector.checkPath(s, "/api/orders")).isNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/view/orders?q=SO-2026&status=pending")).isNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/view/orders?q=%E5%8F%B0")).isNull();
        assertThat(HttpDataConnector.checkPath(s, null)).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "api/orders")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/admin")).contains("not allowed");
        assertThat(HttpDataConnector.checkPath(s, "/api/../admin")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/./x")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/%2e%2e/admin")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/x%2Fy")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "//evil.com/api/")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/x\\y")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/x y")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/x#y")).isNotNull();
        assertThat(HttpDataConnector.checkPath(s, "/api/orders?q=台")).contains("percent-encode");
        assertThat(HttpDataConnector.checkPath(s, "/api" + "x".repeat(2000))).contains("too long");
    }

    @Test
    @DisplayName("讀取：內容、雜湊、查詢字串與節點名稱都送到")
    void fetch() throws Exception {
        HttpDataConnector.Fetch f = new HttpDataConnector().fetch(source(1 << 20), "/api/orders?status=pending", "NewNode-141");
        assertThat(f.status()).isEqualTo(200);
        assertThat(new String(f.body(), StandardCharsets.UTF_8)).isEqualTo(ORDERS);
        assertThat(f.sha256()).isEqualTo(DataRecord.sha256Hex(ORDERS.getBytes(StandardCharsets.UTF_8)));
        assertThat(f.contentType()).startsWith("application/json");
        assertThat(lastQuery).isEqualTo("status=pending");
        assertThat(lastNodeHeader).isEqualTo("NewNode-141");
    }

    @Test
    @DisplayName("超過 maxBytes 丟 TooLarge；不跟隨轉址；不合法路徑不送出")
    void limits() throws Exception {
        HttpDataConnector c = new HttpDataConnector();
        assertThatThrownBy(() -> c.fetch(source(1024), "/api/big", "n"))
                .isInstanceOf(HttpDataConnector.TooLargeException.class);
        assertThat(c.fetch(source(1 << 20), "/api/moved", "n").status()).isEqualTo(302);
        assertThatThrownBy(() -> c.fetch(source(1 << 20), "/api/../x", "n"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("讀取紀錄：壓縮傳送、解壓後雜湊吻合、JSON 另外解析；內容被改過時 verified=false")
    void recordRoundTrip() throws Exception {
        HttpDataConnector.Fetch f = new HttpDataConnector().fetch(source(1 << 20), "/api/orders", "NewNode-141");
        Map<String, Object> rec = DataRecord.of("erp", "/api/orders", "NewNode-141", f);
        assertThat(rec.get("bodyGzip")).isInstanceOf(byte[].class);
        assertThat(rec).doesNotContainKey("body");

        Map<String, Object> out = DataRecord.toResponse(rec);
        assertThat(out.get("body")).isEqualTo(ORDERS);
        assertThat(out.get("verified")).isEqualTo(true);
        assertThat(out.get("json").toString()).contains("台灣精密");
        assertThat(out).containsEntry("node", "NewNode-141").containsEntry("source", "erp");

        Map<String, Object> tampered = new HashMap<>(rec);
        tampered.put("bodyGzip", DataRecord.gzip("[]".getBytes(StandardCharsets.UTF_8)));
        assertThat(DataRecord.toResponse(tampered).get("verified")).isEqualTo(false);
    }

    @Test
    @DisplayName("壓縮後仍超過傳送上限：丟例外，提示改用篩選")
    void tooLargeToTransfer() throws Exception {
        HttpDataConnector.Fetch f = new HttpDataConnector().fetch(source(1 << 20), "/api/noise", "n");
        assertThatThrownBy(() -> DataRecord.of("erp", "/api/noise", "n", f))
                .isInstanceOf(DataRecord.TooLargeToTransferException.class)
                .hasMessageContaining("filter");
    }

    @Test
    @DisplayName("find／findError 能從執行節點與 broker 的結果形狀找出紀錄或錯誤")
    void findShapes() throws Exception {
        Map<String, Object> rec = new HashMap<>();
        rec.put("bodyGzip", DataRecord.gzip(new byte[] {1}));
        Map<String, Object> worker = new HashMap<>(Map.of("success", true, "data", rec));
        Map<String, Object> broker = new HashMap<>(Map.of("result", new HashMap<>(Map.of("data", rec))));
        Map<String, Object> outer = new HashMap<>(Map.of("result", broker));
        assertThat(DataRecord.find(worker)).isSameAs(rec);
        assertThat(DataRecord.find(broker)).isSameAs(rec);
        assertThat(DataRecord.find(outer)).isSameAs(rec);
        assertThat(DataRecord.find(Map.of("data", Map.of("x", 1)))).isNull();

        assertThat(DataRecord.findError(Map.of("result", Map.of("errorMessage", "boom")))).isEqualTo("boom");
        assertThat(DataRecord.findError(Map.of("error", true))).isNull();
    }
}
