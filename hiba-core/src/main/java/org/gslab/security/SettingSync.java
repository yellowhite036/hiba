package org.gslab.security;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.gslab.sdns.AcctRole;
import org.gslab.sdns.HiBAInitial;
import org.gslab.sdns.HiBANetwork;
import org.gslab.status.NodeStatusRegistry;
import org.gslab.tpm.TPMService;
import org.gslab.util.PrivateFile;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 共用設定（AI 模型網址與 API key）在節點之間互傳。沒有中心：每台每分鐘和幾台交換「節點聲明」與「已簽章的設定」，
 * 兩邊都留較新的；離線的節點回來後向任何一台補拿。收到的每一筆都自己驗證（聲明看鏈上的 TPM 公鑰，設定看管理員簽章），
 * 所以從哪一台拿到都一樣，中間的節點只看得到密文。
 * <p>
 * 這台裝了 AI（{@code ~/.local/lib/ai_erp/agent}）才會套用：寫到 {@code ~/.config/opencode/opencode.json}（只有本人能讀），
 * 之前的設定留在 {@code opencode.json.previous}，管理員可以簽一份「取消」讓節點換回去。
 * Windows 版 AI 用另一個帳號執行，位置由 env.json 的 {@code SharedSettings.aiDir} 指定（底下的 {@code config}）。
 * 用 {@code ai-erp model} 自己改過的設定會保留到管理員下次發布。
 * env.json 可以設定 {@code "SharedSettings": {"enabled": true, "group": "default"}}；不同客戶用不同 group。
 * </p>
 */
public final class SettingSync {

    private static final Logger log = LoggerFactory.getLogger(SettingSync.class);
    public static final int MAX_BODY = 512 * 1024;
    static final String KEY_FILE = "setting_key.json";
    static final String STORE_FILE = "shared_settings.json";
    private static final int MAX_NODES = 500;
    private static final int MAX_SETTINGS = 50;
    private static final int PEERS_PER_ROUND = 3;
    private static final long EVERY_SEC = 60;

    private static volatile SettingSync instance;
    private static ScheduledExecutorService executor;
    private static final AtomicBoolean roundQueued = new AtomicBoolean();
    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    /** 用 TPM 簽一段資料 */
    interface Signer {
        byte[] sign(byte[] data) throws Exception;
    }

    private final Path dir;
    private final Path aiMarker;
    private final Path conf;
    /** 設定檔放在安裝程式鎖好權限的資料夾：沿用資料夾的權限，另一個帳號執行的 AI 才讀得到 */
    private final boolean sharedDir;
    private final String ek;
    private final String name;
    private final String group;
    private final Signer tpm;
    private final Function<String, Optional<PublicKey>> tpmKeys;
    private final List<String> trusted;
    private final KeyPair keyPair;

    private final Map<String, JSONObject> nodes = new TreeMap<>(); // EK → 聲明
    private final Map<String, JSONObject> settings = new TreeMap<>(); // name|group → 最新的設定
    private final Set<String> peers = new LinkedHashSet<>();
    /** handled：處理過的最新設定；active：目前生效的（0＝這台自己的設定）；previousActive、confSha256：換回時用 */
    private JSONObject local = new JSONObject();

    private String state = "starting";

    SettingSync(Path dir, Path home, String ek, String name, String group, Signer tpm,
            Function<String, Optional<PublicKey>> tpmKeys, List<String> trusted)
            throws IOException, GeneralSecurityException {
        this(dir, home, null, ek, name, group, tpm, tpmKeys, trusted);
    }

    /** @param aiDir env.json 的 {@code SharedSettings.aiDir}（Windows 安裝程式寫入）；null 時用 home 底下的位置 */
    SettingSync(Path dir, Path home, Path aiDir, String ek, String name, String group, Signer tpm,
            Function<String, Optional<PublicKey>> tpmKeys, List<String> trusted)
            throws IOException, GeneralSecurityException {
        this.dir = dir;
        this.sharedDir = aiDir != null;
        this.aiMarker = sharedDir ? aiDir.resolve("config") : home.resolve(".local/lib/ai_erp/agent");
        this.conf = sharedDir ? aiMarker.resolve("opencode.json") : home.resolve(".config/opencode/opencode.json");
        this.ek = ek;
        this.name = name;
        this.group = group;
        this.tpm = tpm;
        this.tpmKeys = tpmKeys;
        this.trusted = trusted;
        this.keyPair = loadKey(dir.resolve(KEY_FILE));
        load();
    }

    private static KeyPair loadKey(Path f) throws IOException, GeneralSecurityException {
        if (!Files.exists(f)) {
            KeyPair k = SharedSetting.newKeyPair();
            PrivateFile.create(f, new JSONObject()
                    .put("publicKey", SharedSetting.b64(k.getPublic().getEncoded()))
                    .put("privateKey", SharedSetting.b64(k.getPrivate().getEncoded())).toString());
            return k;
        }
        JSONObject o = new JSONObject(Files.readString(f));
        return new KeyPair(SharedSetting.publicKey(o.getString("publicKey")),
                SharedSetting.privateKey(o.getString("privateKey")));
    }

    private void load() {
        Path f = dir.resolve(STORE_FILE);
        if (!Files.exists(f)) {
            return;
        }
        try {
            JSONObject o = new JSONObject(Files.readString(f));
            local = o.getJSONObject("local");
            for (Object p : o.getJSONArray("peers")) {
                peers.add(p.toString());
            }
            for (Object a : o.getJSONArray("nodes")) { // 發布工具會再對照鏈驗證一次
                nodes.put(((JSONObject) a).getString("ek"), (JSONObject) a);
            }
            mergeSettings(o.getJSONArray("settings"));
        } catch (IOException | JSONException | ClassCastException e) {
            log.warn("[Settings] Cannot read {} ({}), starting empty", f, e.getMessage());
        }
    }

    private void save() {
        JSONObject o = toJson().put("local", local).put("peers", new JSONArray(peers));
        try {
            writeAtomic(dir.resolve(STORE_FILE), o.toString());
        } catch (IOException e) {
            log.warn("[Settings] Cannot save {}: {}", STORE_FILE, e.getMessage());
        }
    }

    /** 先寫好只有本人能讀的暫存檔再換上 */
    private static void writeAtomic(Path f, String content) throws IOException {
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        PrivateFile.create(tmp, content);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
    }

    private void writeConf(Path f, String content) throws IOException {
        if (!sharedDir) {
            writeAtomic(f, content);
            return;
        }
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.writeString(tmp, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
    }

    /** GET /api/settings：節點聲明與密文；不含 peers 和本機狀態 */
    synchronized JSONObject toJson() {
        return new JSONObject().put("nodes", new JSONArray(nodes.values()))
                .put("settings", new JSONArray(settings.values()));
    }

    /**
     * 合併別台給的內容，只留驗證通過而且較新的。
     *
     * @return 有沒有收到新的東西
     */
    synchronized boolean merge(JSONObject other) {
        boolean changed = mergeSettings(other.optJSONArray("settings"));
        long now = System.currentTimeMillis();
        JSONArray list = other.optJSONArray("nodes");
        for (int i = 0; list != null && i < Math.min(list.length(), MAX_NODES); i++) {
            JSONObject a = list.optJSONObject(i);
            String id = a == null ? "" : a.optString("ek");
            JSONObject have = nodes.get(id);
            if (!id.matches("[0-9A-F]{64}") || id.equals(ek)
                    || (have == null ? nodes.size() >= MAX_NODES : have.optLong("timestamp") >= a.optLong("timestamp"))) {
                continue;
            }
            Optional<PublicKey> key = tpmKeys.apply(id);
            String bad = key.isEmpty() ? "not registered on chain (or chain unreachable)"
                    : SharedSetting.checkAnnouncement(a, key.get(), now);
            if (bad != null) {
                log.debug("[Settings] Ignored announcement of {}: {}", id.substring(0, 12), bad);
                continue;
            }
            nodes.put(id, a);
            changed = true;
        }
        if (changed) {
            apply();
            save();
        }
        return changed;
    }

    private boolean mergeSettings(JSONArray list) {
        boolean changed = false;
        for (int i = 0; list != null && i < Math.min(list.length(), MAX_SETTINGS); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) {
                continue;
            }
            String id = s.optString("name") + "|" + s.optString("group");
            JSONObject have = settings.get(id);
            if (have == null ? settings.size() >= MAX_SETTINGS : have.optLong("signedAt") >= s.optLong("signedAt")) {
                continue;
            }
            String bad = SharedSetting.checkSetting(s, trusted, System.currentTimeMillis());
            if (bad != null) {
                log.warn("[Settings] Refused setting {}: {}", id.replaceAll("\\p{Cntrl}", "?"), bad);
                continue;
            }
            settings.put(id, s);
            changed = true;
        }
        return changed;
    }

    /** 套用最新的 AI 模型設定；沒裝 AI 時不處理，之後裝了會再試 */
    synchronized void apply() {
        String before = state;
        try {
            state = applyAiModel();
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            state = "error";
            if (!state.equals(before)) {
                log.warn("[Settings] Cannot apply the AI model setting: {}", e.getClass().getSimpleName()); // 不印內容
            }
        }
        if (!state.equals(before)) {
            log.info("[Settings] AI model setting: {} (active {})", state, local.optLong("active"));
        }
    }

    private String applyAiModel() throws IOException, GeneralSecurityException {
        if (!Files.exists(aiMarker)) {
            return "no-ai";
        }
        JSONObject s = settings.get(SharedSetting.AI_MODEL + "|" + group);
        if (s == null || s.getLong("signedAt") <= local.optLong("handled")) {
            return currentState();
        }
        long signedAt = s.getLong("signedAt");
        Path previous = conf.resolveSibling(conf.getFileName() + ".previous");
        long undo = s.getLong("undo");
        if (undo > 0) {
            // 只有正在用「被取消的那一份」而且沒有自己改過，才換回
            if (local.optLong("active") == undo && "active".equals(currentState()) && Files.exists(previous)) {
                writeConf(conf, Files.readString(previous));
                local.put("active", local.optLong("previousActive")).put("confSha256", fileSha256());
            }
        } else {
            JSONObject v = SharedSetting.open(s, ek, keyPair);
            if (v == null) {
                return "not-included"; // 這份沒有加密給這台（例如發布之後才裝的），保留原本的設定
            }
            String content = openCodeConfig(v);
            long previousActive = "active".equals(currentState()) ? local.optLong("active") : 0;
            if (Files.exists(conf)) {
                writeConf(previous, Files.readString(conf));
            } else {
                Files.createDirectories(conf.getParent());
                Files.deleteIfExists(previous);
            }
            writeConf(conf, content);
            local.put("active", signedAt).put("previousActive", previousActive).put("confSha256", fileSha256());
        }
        local.put("handled", signedAt);
        return currentState();
    }

    /** active：使用管理員發布的設定；local：使用這台自己的設定；none：還沒設定模型 */
    private String currentState() throws IOException {
        if (!Files.exists(conf)) {
            return "none";
        }
        return local.optLong("active") > 0 && fileSha256().equals(local.optString("confSha256")) ? "active" : "local";
    }

    private String fileSha256() throws IOException {
        return HexFormat.of().formatHex(SharedSetting.sha256(Files.readString(conf)));
    }

    /** 和 deploy/hiba_dist/ai/set_model.py 寫的格式相同（AI 只能用 hiba_* 工具） */
    static String openCodeConfig(JSONObject v) {
        JSONArray permissions = new JSONArray();
        for (String[] p : new String[][] {{"*", "deny"}, {"execute", "allow"}, {"hiba_*", "allow"}}) {
            permissions.put(new JSONObject().put("action", p[0]).put("resource", "*").put("effect", p[1]));
        }
        JSONObject provider = new JSONObject()
                .put("npm", "@ai-sdk/openai-compatible")
                .put("name", "My API")
                .put("options", new JSONObject().put("baseURL", v.getString("url")).put("apiKey", v.getString("key")))
                .put("models", new JSONObject().put(v.getString("model"), new JSONObject().put("name", "My Model")));
        return new JSONObject()
                .put("$schema", "https://opencode.ai/config.json")
                .put("provider", new JSONObject().put("myapi", provider))
                .put("automations", false)
                .put("permissions", permissions)
                .toString(2);
    }

    /** 更新自己的聲明（內容有變才重新簽） */
    synchronized void announce() throws Exception {
        apply();
        long active = "active".equals(state) ? local.optLong("active") : 0;
        String pub = SharedSetting.b64(keyPair.getPublic().getEncoded());
        JSONObject have = nodes.get(ek);
        if (have != null && have.optString("pub").equals(pub) && have.optString("state").equals(state)
                && have.optLong("active") == active && have.optString("name").equals(name)
                && have.optString("group").equals(group)) {
            return;
        }
        long now = System.currentTimeMillis();
        JSONObject a = new JSONObject().put("ek", ek).put("name", name).put("group", group).put("pub", pub)
                .put("state", state).put("active", active)
                .put("timestamp", have == null ? now : Math.max(now, have.optLong("timestamp") + 1));
        a.put("signature", SharedSetting.b64(
                tpm.sign(SharedSetting.announcementText(a).getBytes(StandardCharsets.UTF_8))));
        nodes.put(ek, a);
        save();
    }

    /** 這台有、而 other 沒有（或較舊）的東西嗎 */
    synchronized boolean hasNewerThan(JSONObject other) {
        return newer(nodes.values(), other.optJSONArray("nodes"), "ek", null, "timestamp")
                || newer(settings.values(), other.optJSONArray("settings"), "name", "group", "signedAt");
    }

    private static boolean newer(Iterable<JSONObject> mine, JSONArray theirs, String k1, String k2, String time) {
        Map<String, Long> t = new TreeMap<>();
        for (int i = 0; theirs != null && i < theirs.length(); i++) {
            JSONObject o = theirs.optJSONObject(i);
            if (o != null) {
                t.put(o.optString(k1) + "|" + (k2 == null ? "" : o.optString(k2)), o.optLong(time));
            }
        }
        for (JSONObject o : mine) {
            if (o.optLong(time) > t.getOrDefault(o.optString(k1) + "|" + (k2 == null ? "" : o.optString(k2)), -1L)) {
                return true;
            }
        }
        return false;
    }

    // ============ 執行 ============

    /** App 啟動時呼叫；沒有 TPM 或 env.json 關閉時不啟動 */
    public static synchronized void start() {
        if (executor != null) {
            return;
        }
        JSONObject cfg = new JSONObject();
        try {
            cfg = new JSONObject(Files.readString(Path.of("env.json"))).optJSONObject("SharedSettings", cfg);
        } catch (IOException | JSONException e) {
            log.warn("[Settings] Cannot read env.json: {}", e.getMessage());
        }
        if (!cfg.optBoolean("enabled", true) || HiBAInitial.tpmService == null) {
            log.info("[Settings] Shared settings are off");
            return;
        }
        String group = cfg.optString("group", "default");
        String ai = cfg.optString("aiDir", "");
        Path aiDir = ai.isBlank() ? null : Path.of(ai);
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "setting-sync");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(() -> round(group, aiDir), 40, EVERY_SEC, TimeUnit.SECONDS);
    }

    private static void round(String group, Path aiDir) {
        try {
            SettingSync s = instance;
            if (s == null) {
                TPMService t = HiBAInitial.tpmService;
                s = new SettingSync(Path.of("."), Path.of(System.getProperty("user.home")), aiDir, t.getEKFingerprint(),
                        String.valueOf(HiBAInitial.nodeName), group, t::sign, ChannelTls::publicKeyOf,
                        JarSignature.TRUSTED_SIGNERS);
                instance = s;
            }
            s.announce();
            for (String peer : s.pickPeers()) {
                s.exchange(peer + ":" + HiBAInitial.HTTP_REQUEST_PORT);
            }
            s.announce(); // 剛套用新設定就更新聲明，下一輪送出
        } catch (Exception e) {
            log.warn("[Settings] Sync round failed: {}", e.toString());
        }
    }

    /** 和一台交換：先拿它的，再把它沒有的送過去（下層連得到上層就能雙向同步） */
    void exchange(String peer) {
        try {
            URI uri = URI.create("http://" + peer + "/api/settings");
            HttpResponse<byte[]> r = CLIENT.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200 || r.body().length > MAX_BODY) {
                return; // 舊版沒有這個網址
            }
            JSONObject theirs = new JSONObject(new String(r.body(), StandardCharsets.UTF_8));
            merge(theirs);
            if (hasNewerThan(theirs)) {
                CLIENT.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(toJson().toString())).build(),
                        HttpResponse.BodyHandlers.discarding());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log.debug("[Settings] {} not reachable: {}", peer, e.toString());
        }
    }

    /** 上層 broker 一定問（下層只連得到上層），再隨機挑幾台知道的節點 */
    private List<String> pickPeers() {
        Set<String> found = new LinkedHashSet<>();
        String acct = AcctRole.currentAcct();
        addIp(found, HiBAInitial.accountingServer);
        addIp(found, acct);
        try {
            JSONObject all = NodeStatusRegistry.get().isEnabled() ? NodeStatusRegistry.get().toJson() : null;
            if (all == null && acct != null) {
                all = new JSONObject(CLIENT.send(
                        HttpRequest.newBuilder(URI.create(
                                        "http://" + acct + ":" + HiBAInitial.HTTP_REQUEST_PORT + "/api/nodes"))
                                .timeout(Duration.ofSeconds(8)).build(),
                        HttpResponse.BodyHandlers.ofString()).body());
            }
            for (Object n : all == null ? new JSONArray() : all.getJSONArray("nodes")) {
                addIp(found, ((JSONObject) n).optString("ip"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log.debug("[Settings] Node list not available, using remembered peers: {}", e.toString());
        }
        List<String> pick = new ArrayList<>();
        synchronized (this) {
            if (peers.addAll(found)) {
                while (peers.size() > MAX_NODES) {
                    peers.remove(peers.iterator().next());
                }
                save();
            }
            pick.addAll(peers);
        }
        String broker = HiBANetwork.BROKER_IP;
        pick.remove(HiBANetwork.LOCAL_IP);
        pick.remove(broker);
        Collections.shuffle(pick);
        List<String> out = new ArrayList<>(pick.subList(0, Math.min(PEERS_PER_ROUND, pick.size())));
        if (isIp(broker) && !broker.equals(HiBANetwork.LOCAL_IP)) {
            out.add(0, broker);
        }
        return out;
    }

    private static boolean isIp(String ip) {
        return ip != null && ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") && !ip.startsWith("127.") && !ip.startsWith("0.");
    }

    private static void addIp(Set<String> to, String ip) {
        if (isIp(ip)) {
            to.add(ip);
        }
    }

    /** HTTP GET；還沒啟動時回傳 null */
    public static JSONObject current() {
        SettingSync s = instance;
        return s == null ? null : s.toJson();
    }

    /**
     * HTTP POST：在自己的執行緒處理，不佔用 Netty。
     *
     * @return false 表示還沒啟動或正在忙，請對方下次再送
     */
    public static boolean receive(String body, Runnable done) {
        SettingSync s = instance;
        ScheduledExecutorService ex = executor;
        if (s == null || ex == null || !roundQueued.compareAndSet(false, true)) {
            return false;
        }
        ex.execute(() -> {
            try {
                if (s.merge(new JSONObject(body))) {
                    ex.schedule(() -> round(s.group, null), 1, TimeUnit.SECONDS); // 有新的就馬上往下傳
                }
            } catch (RuntimeException e) {
                log.debug("[Settings] Ignored a malformed update: {}", e.toString());
            } finally {
                roundQueued.set(false);
                done.run();
            }
        });
        return true;
    }
}
