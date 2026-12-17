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

    static final String ITEMS = "[{\"id\":\"A-001\",\"name\":\"台灣精密\"}]";
    static HttpServer server;
    static int port;
    static volatile String lastPath;
    static volatile String lastQuery;
    static volatile String lastMethod;
    static volatile String lastBody;
    static volatile String lastNodeHeader;

    @BeforeAll
    static void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/items", ex -> {
            lastPath = ex.getRequestURI().getRawPath();
            lastQuery = ex.getRequestURI().getRawQuery();
            lastMethod = ex.getRequestMethod();
            lastBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastNodeHeader = ex.getRequestHeaders().getFirst("X-HiBA-Node");
            send(ex, 200, "application/json; charset=utf-8", ITEMS.getBytes(StandardCharsets.UTF_8));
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

    static final String QUERIES = "{"
            + "\"all\":{\"path\":\"/api/items\",\"query\":{\"since\":\"{since}\",\"kind\":\"x y\"},"
            + "  \"params\":{\"since\":{\"type\":\"date\",\"required\":false}}},"
            + "\"one\":{\"path\":\"/api/items/{id}\",\"params\":{\"id\":{\"type\":\"string\",\"pattern\":\"^.{1,40}$\"}}},"
            + "\"search\":{\"method\":\"POST\",\"path\":\"/api/items\","
            + "  \"body\":{\"q\":\"{q}\",\"limit\":\"{n}\",\"tag\":\"t-{q}\",\"opt\":\"{since}\"},"
            + "  \"params\":{\"q\":{\"type\":\"string\",\"pattern\":\"^[a-z]+$\"},\"n\":{\"type\":\"int\"},"
            + "            \"since\":{\"type\":\"date\",\"required\":false}}},"
            + "\"big\":{\"path\":\"/api/big\"},\"noise\":{\"path\":\"/api/noise\"},\"moved\":{\"path\":\"/api/moved\"}}";

    static DataSourceConfig.Source source(int maxBytes) {
        return DataSourceConfig.parse(new JSONObject("{\"DataSources\":{\"src\":{\"url\":\"http://127.0.0.1:" + port
                        + "\",\"maxBytes\":" + maxBytes + ",\"queries\":" + QUERIES + "}}}"))
                .source("src")
                .orElseThrow();
    }

    static QueryDef query(String name) {
        return source(1 << 20).query(name).orElseThrow();
    }

    @Test
    @DisplayName("組網址：路徑參數整段編碼（/ 和 .. 跳不出去）、查詢字串編碼、沒填的選填參數拿掉")
    void targets() {
        DataSourceConfig.Source s = source(1 << 20);
        String base = "http://127.0.0.1:" + port;
        assertThat(HttpDataConnector.target(s, query("all"), Map.of()).uri().toString())
                .isEqualTo(base + "/api/items?kind=x%20y");
        assertThat(HttpDataConnector.target(s, query("all"), Map.of("since", "2026-12-01")).uri().toString())
                .isEqualTo(base + "/api/items?kind=x%20y&since=2026-12-01"); // 依名稱排序
        assertThat(HttpDataConnector.target(s, query("one"), Map.of("id", "../../admin")).uri().getRawPath())
                .isEqualTo("/api/items/..%2F..%2Fadmin");
        assertThat(HttpDataConnector.target(s, query("one"), Map.of("id", "台 1?x#y")).uri().getRawPath())
                .isEqualTo("/api/items/%E5%8F%B0%201%3Fx%23y");
        assertThatThrownBy(() -> HttpDataConnector.target(s, query("one"), Map.of("id", "..")))
                .hasMessageContaining(". or ..");
    }

    @Test
    @DisplayName("POST body：整個值是參數時保留型別，夾在文字裡照文字換，沒填的是 null")
    void postBody() throws Exception {
        QueryDef q = query("search");
        Map<String, Object> p = q.checkParams(Map.of("q", "bolt", "n", 5));
        HttpDataConnector.Target t = HttpDataConnector.target(source(1 << 20), q, p);
        JSONObject body = new JSONObject(t.body());
        assertThat(body.get("q")).isEqualTo("bolt");
        assertThat(body.getLong("limit")).isEqualTo(5L);
        assertThat(body.get("tag")).isEqualTo("t-bolt");
        assertThat(body.isNull("opt")).isTrue();

        new HttpDataConnector().fetch(source(1 << 20), q, p, "n");
        assertThat(lastMethod).isEqualTo("POST");
        assertThat(new JSONObject(lastBody).getLong("limit")).isEqualTo(5L);
    }

    @Test
    @DisplayName("讀取：內容、雜湊、查詢字串與節點名稱都送到")
    void fetch() throws Exception {
        HttpDataConnector.Fetch f = new HttpDataConnector()
                .fetch(source(1 << 20), query("all"), Map.of("since", "2026-12-01"), "NewNode-141");
        assertThat(f.status()).isEqualTo(200);
        assertThat(new String(f.body(), StandardCharsets.UTF_8)).isEqualTo(ITEMS);
        assertThat(f.sha256()).isEqualTo(DataRecord.sha256Hex(ITEMS.getBytes(StandardCharsets.UTF_8)));
        assertThat(f.contentType()).startsWith("application/json");
        assertThat(lastMethod).isEqualTo("GET");
        assertThat(lastPath).isEqualTo("/api/items");
        assertThat(lastQuery).isEqualTo("kind=x%20y&since=2026-12-01");
        assertThat(lastNodeHeader).isEqualTo("NewNode-141");
    }

    @Test
    @DisplayName("超過 maxBytes 丟 TooLarge；不跟隨轉址")
    void limits() throws Exception {
        HttpDataConnector c = new HttpDataConnector();
        DataSourceConfig.Source small = source(1024);
        assertThatThrownBy(() -> c.fetch(small, small.query("big").orElseThrow(), Map.of(), "n"))
                .isInstanceOf(HttpDataConnector.TooLargeException.class);
        assertThat(c.fetch(source(1 << 20), query("moved"), Map.of(), "n").status()).isEqualTo(302);
    }

    @Test
    @DisplayName("讀取紀錄：壓縮傳送、解壓後雜湊吻合、帶查詢名稱與參數；內容被改過時 verified=false")
    void recordRoundTrip() throws Exception {
        QueryDef q = query("all");
        HttpDataConnector.Fetch f = new HttpDataConnector().fetch(source(1 << 20), q, Map.of(), "NewNode-141");
        Map<String, Object> rec = DataRecord.of("src", q, "{\"since\":null}", "NewNode-141", f, ResultShaper.shape(q, f));
        assertThat(rec.get("bodyGzip")).isInstanceOf(byte[].class);
        assertThat(rec).doesNotContainKey("body");

        Map<String, Object> out = DataRecord.toResponse(rec);
        assertThat(out.get("body")).isEqualTo(ITEMS);
        assertThat(out.get("verified")).isEqualTo(true);
        assertThat(out.get("json").toString()).contains("台灣精密");
        assertThat(out).containsEntry("node", "NewNode-141").containsEntry("source", "src")
                .containsEntry("query", "all").containsEntry("rows", 1).containsEntry("sourceSha256", f.sha256());

        Map<String, Object> tampered = new HashMap<>(rec);
        tampered.put("bodyGzip", DataRecord.gzip("[]".getBytes(StandardCharsets.UTF_8)));
        assertThat(DataRecord.toResponse(tampered).get("verified")).isEqualTo(false);
    }

    @Test
    @DisplayName("壓縮後仍超過傳送上限：丟例外，提示用參數縮小")
    void tooLargeToTransfer() throws Exception {
        QueryDef q = query("noise");
        HttpDataConnector.Fetch f = new HttpDataConnector().fetch(source(1 << 20), q, Map.of(), "n");
        assertThatThrownBy(() -> DataRecord.of("src", q, null, "n", f, ResultShaper.shape(q, f)))
                .isInstanceOf(DataRecord.TooLargeToTransferException.class)
                .hasMessageContaining("parameters");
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
