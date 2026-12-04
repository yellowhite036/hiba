package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 下層節點找目前的 accounting server（設定的位址離線時）。
 * 用 127.0.0.x 上的小型 HTTP 伺服器模擬各台的 /api/acct（Linux 的 loopback 涵蓋整個 127.0.0.0/8）。
 */
class AcctRoleTest {

    private static final String SEED = "127.0.0.9"; // 沒有伺服器＝設定的 accounting server 離線
    private static final String ACTING = "127.0.0.2";
    private static final String BROKER = "127.0.0.3";

    @TempDir
    Path work;

    private final List<HttpServer> servers = new ArrayList<>();
    private int savedPort;

    @BeforeEach
    void setUp() throws Exception {
        AcctRole.reset();
        savedPort = HiBAInitial.HTTP_REQUEST_PORT;
        try (ServerSocket s = new ServerSocket(0)) {
            HiBAInitial.HTTP_REQUEST_PORT = s.getLocalPort();
        }
        HiBAInitial.accountingServer = SEED;
        HiBANetwork.LOCAL_IP = "127.0.0.12";
        HiBANetwork.BROKER_IP = null;
    }

    @AfterEach
    void tearDown() {
        servers.forEach(s -> s.stop(0));
        AcctRole.reset();
        CrossSite.set(null);
        HiBAInitial.accountingServer = null;
        HiBAInitial.HTTP_REQUEST_PORT = savedPort;
        HiBANetwork.LOCAL_IP = null;
        HiBANetwork.BROKER_IP = null;
    }

    /** 在 host 上回答 /api/acct */
    private void serve(String host, String json) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(host, HiBAInitial.HTTP_REQUEST_PORT), 0);
            server.createContext("/api/acct", ex -> {
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
            });
            server.start();
            servers.add(server);
        } catch (Exception e) {
            Assumptions.abort("cannot listen on " + host + ": " + e.getMessage()); // 非 Linux（127.0.0.x 不能用）
        }
    }

    /** 跨網路站點：設定上層 broker（不掃描根網段） */
    private void crossSite(String upper) throws Exception {
        Path env = Files.writeString(work.resolve("env.json"),
                "{\"CrossSite\":{\"upperBrokers\":[\"" + upper + "\"]}}");
        CrossSite.set(CrossSite.load(env.toString()));
    }

    @Test
    @DisplayName("acct 連線連著 → knownAcct／currentAcct 直接回答連著的那台（不靠會過期的快取）")
    void connectedAcctWins() throws Exception {
        crossSite("127.0.0.250");
        assertThat(AcctRole.knownAcct()).isNull();
        AcctRole.setConnectedAcctSupplier(() -> "192.168.1.173");
        assertThat(AcctRole.knownAcct()).isEqualTo("192.168.1.173");
        assertThat(AcctRole.currentAcct()).isEqualTo("192.168.1.173");
        AcctRole.setConnectedAcctSupplier(() -> "127.0.0.12"); // 自己 → 不算
        assertThat(AcctRole.knownAcct()).isNull();
        AcctRole.setConnectedAcctSupplier(() -> {
            throw new IllegalStateException("not ready");
        });
        assertThat(AcctRole.knownAcct()).isNull();
    }

    @Test
    @DisplayName("設定的位址離線、自己的 broker 不知道 → 問 CrossSite.upperBrokers 找到")
    void asksConfiguredUpper() throws Exception {
        crossSite(ACTING);
        serve(ACTING, "{\"mode\":\"acting\",\"acct\":\"" + ACTING + "\"}");
        serve(BROKER, "{\"mode\":\"node\",\"rootTier\":false,\"acct\":null}");
        HiBANetwork.BROKER_IP = BROKER;
        assertThat(AcctRole.currentAcct()).isEqualTo(ACTING);
    }

    @Test
    @DisplayName("自己的 broker 轉述 → 用轉述的位址")
    void brokerRelays() throws Exception {
        crossSite("127.0.0.250");
        serve(BROKER, "{\"mode\":\"node\",\"rootTier\":false,\"acct\":\"192.168.1.173\"}");
        HiBANetwork.BROKER_IP = BROKER;
        assertThat(AcctRole.currentAcct()).isEqualTo("192.168.1.173");
    }

    @Test
    @DisplayName("上次找到的那台還在 → 其他都問不到時仍找得到")
    void remembersLastFound() throws Exception {
        crossSite(ACTING);
        serve(ACTING, "{\"mode\":\"acting\",\"acct\":\"" + ACTING + "\"}");
        assertThat(AcctRole.currentAcct()).isEqualTo(ACTING);

        crossSite("127.0.0.250"); // 設定的上層換成不存在的位址
        AcctRole.invalidate();
        forceRetry();
        assertThat(AcctRole.currentAcct()).isEqualTo(ACTING);
    }

    @Test
    @DisplayName("都問不到 → null（BesuStatus 改送設定的位址並記錄送不出去）")
    void nothingFound() throws Exception {
        crossSite("127.0.0.250");
        assertThat(AcctRole.currentAcct()).isNull();
    }

    /** 讓下一次 currentAcct 重新查詢（不等 RETRY_MS） */
    private static void forceRetry() throws Exception {
        var f = AcctRole.class.getDeclaredField("lastAttempt");
        f.setAccessible(true);
        f.setLong(null, 0L);
    }
}
