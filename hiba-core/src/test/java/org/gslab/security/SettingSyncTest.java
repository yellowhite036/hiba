package org.gslab.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;

class SettingSyncTest {

    @TempDir
    Path tmp;

    private final Map<String, PublicKey> chain = new HashMap<>();
    private Credentials admin;
    private long clock = System.currentTimeMillis() - 100_000;

    @BeforeEach
    void setUp() throws Exception {
        admin = Credentials.create(Keys.createEcKeyPair());
    }

    private static final Map<Character, KeyPair> TPMS = new HashMap<>(); // 產生 RSA 很慢，測試之間共用

    private static KeyPair newRsa(char id) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private class Node {
        final Path home;
        final String ek;
        final SettingSync sync;

        Node(String name, char id, String group, boolean ai) throws Exception {
            home = tmp.resolve(name);
            Files.createDirectories(ai ? home.resolve(".local/lib/ai_erp/agent") : home);
            ek = String.valueOf(id).repeat(64);
            KeyPair tpm = TPMS.computeIfAbsent(id, SettingSyncTest::newRsa);
            chain.put(ek, tpm.getPublic());
            sync = new SettingSync(home, home, ek, name, group, data -> {
                Signature s = Signature.getInstance("SHA256withRSA");
                s.initSign(tpm.getPrivate());
                s.update(data);
                return s.sign();
            }, e -> Optional.ofNullable(chain.get(e)), List.of(admin.getAddress()));
            sync.announce();
        }

        void local(String text) throws Exception {
            Files.createDirectories(home.resolve(".config/opencode"));
            Files.writeString(home.resolve(".config/opencode/opencode.json"), text);
        }

        String conf() throws Exception {
            Path f = home.resolve(".config/opencode/opencode.json");
            return Files.exists(f) ? Files.readString(f) : null;
        }

        JSONObject announcement() throws Exception {
            sync.announce();
            for (Object o : sync.toJson().getJSONArray("nodes")) {
                if (((JSONObject) o).getString("ek").equals(ek)) {
                    return new JSONObject(o.toString());
                }
            }
            throw new AssertionError();
        }
    }

    private JSONObject setting(String key, Credentials by, Node... to) throws Exception {
        List<JSONObject> list = new java.util.ArrayList<>();
        for (Node n : to) {
            list.add(n.announcement());
        }
        return SharedSetting.create(SharedSetting.AI_MODEL, "default",
                new JSONObject().put("url", "https://example.com/v1").put("key", key).put("model", "m"), 0, list, by, ++clock);
    }

    private JSONObject undo(JSONObject s) throws Exception {
        return SharedSetting.create(SharedSetting.AI_MODEL, "default", new JSONObject(), s.getLong("signedAt"),
                List.of(), admin, ++clock);
    }

    private static JSONObject wrap(JSONObject s) {
        return new JSONObject().put("settings", new JSONArray().put(new JSONObject(s.toString())));
    }

    private static JSONObject copy(JSONObject o) {
        return new JSONObject(o.toString());
    }

    @Test
    @DisplayName("經過中間節點傳到其他台；傳送的內容看不到金鑰；沒列入的節點拿不到")
    void relay() throws Exception {
        Node a = new Node("A", 'A', "default", true);
        Node relay = new Node("R", 'B', "default", false);
        Node c = new Node("C", 'C', "default", true);
        Node left = new Node("D", 'D', "default", true);
        JSONObject s = setting("sk-secret-1", admin, a, c);

        assertThat(relay.sync.merge(wrap(s))).isTrue();
        assertThat(relay.conf()).isNull();
        assertThat(relay.sync.toJson().toString()).doesNotContain("sk-secret-1").doesNotContain("example.com");
        assertThat(relay.sync.hasNewerThan(new JSONObject())).isTrue();
        assertThat(relay.sync.hasNewerThan(copy(relay.sync.toJson()))).isFalse();

        for (Node n : List.of(a, c, left)) {
            assertThat(n.sync.merge(copy(relay.sync.toJson()))).isTrue();
        }
        assertThat(a.conf()).contains("sk-secret-1").contains("https://example.com/v1").contains("deny");
        assertThat(c.conf()).contains("sk-secret-1");
        assertThat(left.conf()).isNull();
        assertThat(a.announcement().getString("state")).isEqualTo("active");
        assertThat(a.announcement().getLong("active")).isEqualTo(s.getLong("signedAt"));
        assertThat(left.announcement().getString("state")).isEqualTo("not-included");
        assertThat(relay.announcement().getString("state")).isEqualTo("no-ai");
        assertThat(Files.readString(a.home.resolve(SettingSync.STORE_FILE))).doesNotContain("sk-secret-1");
        assertThat(a.sync.merge(copy(relay.sync.toJson()))).isFalse(); // 沒有新的
    }

    @Test
    @DisplayName("拒絕別人簽的、被改過的、較舊的、未來時間的")
    void refuse() throws Exception {
        Node a = new Node("A", 'A', "default", true);
        a.local("{\"mine\":1}");
        assertThat(a.sync.merge(wrap(setting("k", Credentials.create(Keys.createEcKeyPair()), a)))).isFalse();

        JSONObject good = setting("k-old", admin, a);
        for (String field : List.of("data", "nonce", "epk", "ek")) {
            JSONObject bad = copy(good);
            JSONObject r = bad.getJSONArray("recipients").getJSONObject(0);
            String v = r.getString(field);
            r.put(field, (v.charAt(0) == 'B' ? "C" : "B") + v.substring(1));
            assertThat(a.sync.merge(wrap(bad))).as(field).isFalse();
        }
        assertThat(a.sync.merge(wrap(copy(good).put("group", "other")))).isFalse();
        assertThat(a.sync.merge(wrap(copy(good).put("signedAt", good.getLong("signedAt") + 1)))).isFalse();
        JSONObject future = SharedSetting.create(SharedSetting.AI_MODEL, "default", new JSONObject(), 0, List.of(), admin,
                System.currentTimeMillis() + 3_600_000);
        assertThat(a.sync.merge(wrap(future))).isFalse();
        assertThat(a.conf()).isEqualTo("{\"mine\":1}");

        JSONObject newer = setting("k-new", admin, a);
        assertThat(a.sync.merge(wrap(newer))).isTrue();
        assertThat(a.sync.merge(wrap(good))).isFalse();
        assertThat(a.conf()).contains("k-new");
    }

    @Test
    @DisplayName("取消：換回之前的設定；沒套用過或自己改過的不動")
    void undoSetting() throws Exception {
        Node a = new Node("A", 'A', "default", true);
        Node offline = new Node("B", 'B', "default", true);
        Node changed = new Node("C", 'C', "default", true);
        for (Node n : List.of(a, offline, changed)) {
            n.local("{\"mine\":1}");
        }
        JSONObject s1 = setting("k1", admin, a, offline, changed);
        a.sync.merge(wrap(s1));
        changed.sync.merge(wrap(s1));
        assertThat(a.conf()).contains("k1");
        changed.local("{\"changed\":2}");
        assertThat(changed.announcement().getString("state")).isEqualTo("local");

        JSONObject u = undo(s1);
        for (Node n : List.of(a, offline, changed)) {
            assertThat(n.sync.merge(wrap(u))).isTrue();
        }
        assertThat(a.conf()).isEqualTo("{\"mine\":1}");
        assertThat(a.announcement().getString("state")).isEqualTo("local");
        assertThat(offline.conf()).isEqualTo("{\"mine\":1}");
        assertThat(changed.conf()).isEqualTo("{\"changed\":2}");

        JSONObject s2 = setting("k2", admin, a);
        JSONObject s3 = setting("k3", admin, a);
        a.sync.merge(wrap(s2));
        a.sync.merge(wrap(s3));
        assertThat(a.conf()).contains("k3");
        a.sync.merge(wrap(undo(s3)));
        assertThat(a.conf()).contains("k2");
        assertThat(a.announcement().getLong("active")).isEqualTo(s2.getLong("signedAt"));
    }

    @Test
    @DisplayName("只接受鏈上節點用 TPM 簽的聲明，不能冒充別台換掉加密金鑰")
    void announcements() throws Exception {
        Node a = new Node("A", 'A', "default", true);
        Node b = new Node("B", 'B', "default", true);
        JSONObject real = b.announcement();
        JSONObject fake = copy(real).put("pub", a.announcement().getString("pub"))
                .put("timestamp", real.getLong("timestamp") + 1);
        assertThat(a.sync.merge(new JSONObject().put("nodes", new JSONArray().put(fake)))).isFalse();
        PublicKey key = chain.remove(b.ek);
        assertThat(a.sync.merge(copy(b.sync.toJson()))).isFalse(); // 沒註冊或已撤銷
        chain.put(b.ek, key);
        assertThat(a.sync.merge(copy(b.sync.toJson()))).isTrue();
        assertThat(SharedSetting.checkAnnouncement(copy(real).put("name", "x\ngroup=other"), key, Long.MAX_VALUE / 2))
                .contains("invalid name");
    }

    private final List<HttpServer> servers = new java.util.ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(s -> s.stop(0));
    }

    private String serve(HttpHandler h) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", h);
        s.start();
        servers.add(s);
        return "127.0.0.1:" + s.getAddress().getPort();
    }

    private static void reply(HttpExchange x, int code, String body) throws java.io.IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
        x.close();
    }

    /** 和 NodeStatusHttp 的 /api/settings 相同的行為 */
    private String serve(Node n) throws Exception {
        return serve(x -> {
            if (x.getRequestMethod().equals("POST")) {
                n.sync.merge(new JSONObject(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                try {
                    n.sync.announce();
                } catch (Exception e) {
                    throw new java.io.IOException(e);
                }
            }
            reply(x, 200, n.sync.toJson().toString());
        });
    }

    private int tool(String input, String... args) throws Exception {
        return new SettingTool(List.of(admin.getAddress()), e -> Optional.ofNullable(chain.get(e)),
                new BufferedReader(new StringReader(input))).run(args);
    }

    @Test
    @DisplayName("從發布工具到套用：真的走 HTTP，錯的金鑰不發布，取消後換回")
    void publishOverHttp() throws Exception {
        Node upper = new Node("U", 'A', "default", true);
        Node lower = new Node("L", 'B', "default", true);
        Node noAi = new Node("N", 'C', "default", false);
        upper.local("{\"mine\":1}");
        String at = serve(upper);
        lower.sync.exchange(at); // 只有下層連得到上層
        noAi.sync.exchange(at);
        assertThat(upper.sync.toJson().getJSONArray("nodes").length()).isEqualTo(3);

        String model = "http://" + serve(x -> {
            if (!"Bearer sk-fake-good".equals(x.getRequestHeaders().getFirst("Authorization"))) {
                reply(x, 401, "{}");
            } else if (x.getRequestURI().getPath().equals("/v1/models")) {
                reply(x, 200, "{\"data\":[{\"id\":\"big\"},{\"id\":\"small\"}]}");
            } else {
                reply(x, 200, "{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}");
            }
        }) + "/v1";
        Path key = tmp.resolve("admin.key");
        Files.writeString(key, org.web3j.utils.Numeric.toHexStringNoPrefixZeroPadded(
                admin.getEcKeyPair().getPrivateKey(), 64));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> tool(model + "\nsk-wrong\nbig\n", "publish", "--peer", at, "--key", key.toString()))
                .isInstanceOf(SettingTool.Stop.class);
        assertThat(upper.conf()).isEqualTo("{\"mine\":1}");

        Thread puller = new Thread(() -> {
            try {
                for (int i = 0; i < 40 && lower.conf() == null; i++) {
                    Thread.sleep(200);
                    lower.sync.exchange(at);
                }
                lower.sync.announce();
                lower.sync.exchange(at);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        puller.start();
        assertThat(tool(model + "\nsk-fake-good\nsmall\n", "publish", "--peer", at, "--key", key.toString())).isZero();
        puller.join();
        for (Node n : List.of(upper, lower)) {
            assertThat(n.conf()).contains("sk-fake-good").contains("small");
        }
        JSONArray to = upper.sync.toJson().getJSONArray("settings").getJSONObject(0).getJSONArray("recipients");
        assertThat(to.length()).isEqualTo(2); // 沒裝 AI 的不給金鑰
        assertThat(to.toString()).doesNotContain(noAi.ek);
        assertThat(upper.sync.toJson().toString()).doesNotContain("sk-fake-good");

        assertThat(tool("", "undo", "--peer", at, "--key", key.toString())).isZero();
        assertThat(upper.conf()).isEqualTo("{\"mine\":1}");
        assertThat(tool("", "status", "--peer", at)).isZero();
    }

    @Test
    @DisplayName("別的群組不套用；重新啟動後沿用金鑰和設定；網址檢查")
    void groupsAndRestart() throws Exception {
        Node a = new Node("A", 'A', "default", true);
        Node other = new Node("O", 'E', "customer", true);
        JSONObject s = setting("k1", admin, a, other);
        a.sync.merge(wrap(s));
        other.sync.merge(wrap(s));
        assertThat(other.conf()).isNull();

        String pub = a.announcement().getString("pub");
        PublicKey tpm = chain.get(a.ek);
        SettingSync again = new SettingSync(a.home, a.home, a.ek, "A", "default", d -> new byte[1],
                e -> Optional.of(tpm), List.of(admin.getAddress()));
        assertThat(again.toJson().getJSONArray("settings").length()).isEqualTo(1);
        assertThat(again.toJson().getJSONArray("nodes").getJSONObject(0).getString("pub")).isEqualTo(pub);
        Files.delete(a.home.resolve(".config/opencode/opencode.json"));
        again.apply();
        assertThat(a.conf()).isNull(); // 處理過的不會重複套用

        assertThat(SettingTool.badUrl("https://api.example.com/v1")).isNull();
        assertThat(SettingTool.badUrl("http://192.168.1.5:8000/v1")).isNull();
        for (String u : List.of("http://example.com/v1", "http://8.8.8.8/v1", "ftp://x/v1", "https://a@b/v1", "x")) {
            assertThat(SettingTool.badUrl(u)).as(u).isNotNull();
        }
    }

    @Test
    @DisplayName("Windows 版：設定寫到 aiDir/config；沒有那個資料夾就當成沒裝 AI；可以取消")
    void separateAiFolder() throws Exception {
        Node a = new Node("W", 'E', "default", false);
        Path ai = tmp.resolve("HiBA-AI");
        PublicKey tpm = chain.get(a.ek);
        SettingSync win = new SettingSync(a.home, a.home, ai, a.ek, "W", "default", d -> new byte[1],
                e -> Optional.of(tpm), List.of(admin.getAddress()));
        JSONObject s1 = setting("sk-1", admin, a);
        win.merge(wrap(s1));
        assertThat(ai).doesNotExist();

        Files.createDirectories(ai.resolve("config"));
        win.apply();
        Path conf = ai.resolve("config/opencode.json");
        assertThat(Files.readString(conf)).contains("sk-1");
        assertThat(a.conf()).isNull();

        JSONObject s2 = setting("sk-2", admin, a);
        win.merge(wrap(s2));
        assertThat(Files.readString(conf)).contains("sk-2");
        win.merge(wrap(undo(s2)));
        assertThat(Files.readString(conf)).contains("sk-1");
    }
}
