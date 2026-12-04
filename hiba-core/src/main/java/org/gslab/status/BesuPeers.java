package org.gslab.status;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Besu 節點目錄：由 HiBA 告訴每台 Besu 該連哪些節點，與網路架構（網段、NAT、站點）無關。
 * <p>規則只有一條：<b>每台 Besu 都去連其他所有已知的 Besu</b>。連得上的方向自然會成功：NAT 後面的節點往外連，
 * 上層連不到下層就只是失敗，連線由下層建立。新節點的 Besu 先接上 accounting server，HiBA 回報後約 30 秒，
 * 其他節點就會加入它。</p>
 * <ul>
 * <li>accounting server：{@link #directory} 從節點回報整理 enode 名單，放在 POST /api/besu 的回覆裡。
 * Validator 以 enode 公鑰<b>重新算出</b>位址、比對鏈上的 Validator 名單；只同步的節點只收已知 HiBA 節點回報的。
 * 假的 enode 沒有用：Besu 建立連線時會驗證公鑰，對方沒有私鑰就連不起來。</li>
 * <li>每台節點：{@link #apply} 依公鑰合併進本機狀態檔 {@code ./besu_peers.json}（新位址取代舊位址，
 * 7 天沒在名單裡出現才移除，accounting server 剛重開、名單不完整時不會把節點刪掉），然後
 * <ol>
 * <li>(A) 寫 Besu 的 {@code static-nodes.json}（env.json {@code Blockchain.staticNodesFile}，預設 {@code ~/besu/static-nodes.json}）：
 * Besu 重開時直接照名單連線，不用等 HiBA；HiBA 壞掉或 accounting server 離線時鏈照樣連得起來。</li>
 * <li>(B) 經本機 WebSocket 的 ADMIN API（env.json {@code Blockchain.adminWsUrl}，預設 {@code ws://127.0.0.1:8546}）
 * 用 admin_peers 比對，admin_addPeer 補上還沒連的、admin_removePeer 移除換了位址的舊連線，不用重開 Besu。
 * Besu 沒開 ADMIN 時只做 A。</li>
 * </ol>
 * rpcURL 不是本機時兩者都不做（不能替別台的 Besu 決定連線）。</li>
 * </ul>
 */
final class BesuPeers {

    private static final Logger logger = LoggerFactory.getLogger(BesuPeers.class);

    static final long FORGET_AFTER_MS = 7L * 24 * 3600 * 1000;
    static final int MAX_PEERS = 64;
    private static final Pattern ENODE =
            Pattern.compile("enode://([0-9a-fA-F]{128})@([0-9A-Za-z.\\-]{1,253}|\\[[0-9a-fA-F:]{2,45}\\]):(\\d{1,5})(\\?.*)?");
    private static final Pattern PUBKEY = Pattern.compile("(?:enode://|0x)?([0-9a-fA-F]{128})");
    private static final Path STATE_FILE = Path.of("./besu_peers.json");
    private static final Duration WS_TIMEOUT = Duration.ofSeconds(5);

    /** 最近一次套用的結果（下一次回報帶給 accounting server 顯示） */
    private static volatile JSONObject lastResult = null;

    private BesuPeers() {}

    // ============ 共用 ============

    /** 正規化：小寫公鑰、去掉 ?discport=…；格式不對、或位址是 0.0.0.0／loopback（別台連不到）就回 null */
    static String normalize(String enode) {
        if (enode == null) {
            return null;
        }
        Matcher m = ENODE.matcher(enode.trim());
        if (!m.matches()) {
            return null;
        }
        String host = m.group(2).toLowerCase(Locale.ROOT);
        int port = Integer.parseInt(m.group(3));
        if (port < 1 || port > 65535 || host.equals("0.0.0.0") || host.startsWith("127.") || host.equals("localhost")
                || host.equals("[::]") || host.equals("[::1]")) {
            return null;
        }
        return "enode://" + m.group(1).toLowerCase(Locale.ROOT) + "@" + host + ":" + port;
    }

    /** enode 或 admin_peers 的 id → 128 hex 公鑰（小寫）；認不出來回 null */
    static String pubkey(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        int at = t.indexOf('@');
        Matcher m = PUBKEY.matcher(at > 0 ? t.substring(0, at) : t);
        return m.matches() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    static JSONObject lastResult() {
        return lastResult;
    }

    // ============ accounting server：整理名單 ============

    /**
     * 給 {@code forName} 這台的 enode 名單（不含它自己）。
     *
     * @param reports 各節點的回報（BesuStatus 保存的，含 enode、local）
     * @param validators 鏈上的 Validator 位址（小寫 0x…）
     * @param knownNode 是否為已知的 HiBA 節點名稱（只同步的節點只收這些）
     */
    static JSONArray directory(Collection<JSONObject> reports, Collection<String> validators,
                               Predicate<String> knownNode, String forName) {
        List<JSONObject> sorted = new ArrayList<>(reports);
        sorted.sort(Comparator.comparing(o -> o.optString("name")));
        Map<String, String> byPub = new LinkedHashMap<>();
        String selfPub = null;
        for (JSONObject r : sorted) {
            String enode = normalize(r.optString("enode", ""));
            if (enode == null || !r.optBoolean("local")) {
                continue; // rpcURL 不是本機的回報不代表那台的 Besu
            }
            String pub = pubkey(enode);
            String name = r.optString("name");
            if (name.equals(forName)) {
                selfPub = pub;
                continue;
            }
            boolean validator = validators.contains(BesuStatus.enodeAddress(enode));
            if (!validator && !knownNode.test(name)) {
                continue;
            }
            byPub.putIfAbsent(pub, enode);
        }
        JSONArray out = new JSONArray();
        for (Map.Entry<String, String> e : byPub.entrySet()) {
            if (!e.getKey().equals(selfPub) && out.length() < MAX_PEERS) {
                out.put(e.getValue());
            }
        }
        return out;
    }

    // ============ 節點：合併、寫檔、即時連線 ============

    /**
     * 把名單合併進狀態（依公鑰）：位址變了的舊 enode、超過 7 天沒出現的放進 {@code removed}。
     *
     * @param state 公鑰 → {enode, lastSeen}（會被修改）
     */
    static void merge(Map<String, JSONObject> state, Collection<String> enodes, String selfPub, long now,
                      List<String> removed) {
        for (String raw : enodes) {
            String enode = normalize(raw);
            if (enode == null) {
                continue;
            }
            String pub = pubkey(enode);
            if (pub.equals(selfPub)) {
                continue;
            }
            JSONObject old = state.get(pub);
            if (old != null && !old.optString("enode").equals(enode)) {
                removed.add(old.optString("enode"));
            }
            state.put(pub, new JSONObject().put("enode", enode).put("lastSeen", now));
        }
        state.entrySet().removeIf(e -> {
            boolean stale = now - e.getValue().optLong("lastSeen") > FORGET_AFTER_MS || e.getKey().equals(selfPub);
            if (stale) {
                removed.add(e.getValue().optString("enode"));
            }
            return stale;
        });
        while (state.size() > MAX_PEERS) { // 留最近看到的
            String oldest = state.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().optLong("lastSeen")))
                    .map(Map.Entry::getKey).orElseThrow();
            removed.add(state.remove(oldest).optString("enode"));
        }
    }

    /** static-nodes.json 的內容：enode 陣列，依字母排序（內容不變就不改檔案） */
    static String staticFileContent(Map<String, JSONObject> state) {
        List<String> enodes = new ArrayList<>();
        for (JSONObject e : state.values()) {
            enodes.add(e.optString("enode"));
        }
        enodes.sort(null);
        StringBuilder sb = new StringBuilder("[\n");
        for (int i = 0; i < enodes.size(); i++) {
            sb.append("  \"").append(enodes.get(i)).append('"').append(i + 1 < enodes.size() ? ",\n" : "\n");
        }
        return sb.append("]\n").toString();
    }

    /**
     * 寫 static-nodes.json；內容相同就不寫。直接改寫原檔（不換檔），因為 Besu 容器通常是把這一個檔案 bind mount 進去。
     *
     * @return ok／unchanged／原因
     */
    static String writeStaticFile(Path file, String content) {
        try {
            if (Files.exists(file) && Files.readString(file, StandardCharsets.UTF_8).equals(content)) {
                return "ok";
            }
            if (file.getParent() != null && !Files.isDirectory(file.getParent())) {
                return "off（沒有 " + file.getParent() + "）";
            }
            Files.writeString(file, content, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            logger.atInfo().log("Besu static nodes updated: {} ({} peers)", file, content.split("enode://").length - 1);
            return "ok";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    /** env.json Blockchain.staticNodesFile；沒設定時 ~/besu/static-nodes.json（~/besu 存在才用）；設成空字串＝不寫 */
    static Path staticFilePath(JSONObject chain) {
        if (chain.has("staticNodesFile")) {
            String p = chain.optString("staticNodesFile", "").trim();
            return p.isEmpty() ? null : Path.of(p.startsWith("~/") ? System.getProperty("user.home") + p.substring(1) : p);
        }
        Path dir = Path.of(System.getProperty("user.home"), "besu");
        return Files.isDirectory(dir) ? dir.resolve("static-nodes.json") : null;
    }

    /**
     * 套用 accounting server 給的名單。
     *
     * @param peers 名單（null＝accounting server 沒給，例如還是舊版：什麼都不做）
     * @param selfEnode 本機 Besu 的 enode（排除自己）
     * @param localBesu rpcURL 是否指向本機
     */
    static synchronized void apply(JSONArray peers, String selfEnode, boolean localBesu, JSONObject chain) {
        if (peers == null) {
            return;
        }
        if (!localBesu) {
            lastResult = new JSONObject().put("file", "off（rpcURL 不是本機）").put("admin", "off（rpcURL 不是本機）");
            return;
        }
        String selfPub = pubkey(selfEnode);
        Map<String, JSONObject> state = loadState();
        List<String> enodes = new ArrayList<>();
        for (int i = 0; i < peers.length(); i++) {
            enodes.add(peers.optString(i, ""));
        }
        List<String> removed = new ArrayList<>();
        merge(state, enodes, selfPub, System.currentTimeMillis(), removed);
        saveState(state);

        JSONObject result = new JSONObject().put("entries", state.size()).put("at", System.currentTimeMillis());
        Path file = staticFilePath(chain);
        result.put("file", file == null ? "off" : writeStaticFile(file, staticFileContent(state)));
        String ws = chain.optString("adminWsUrl", "ws://127.0.0.1:8546").trim();
        if (ws.isEmpty()) {
            result.put("admin", "off");
        } else {
            try {
                JSONObject live = syncLive(ws, state, removed);
                result.put("admin", "ok").put("connected", live.optInt("connected")).put("added", live.optInt("added"));
            } catch (RpcError e) {
                result.put("admin", "off（" + e.getMessage() + "）");
            } catch (Exception e) {
                Throwable t = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
                result.put("admin", (t instanceof java.net.ConnectException ? "off（連不到 " + ws + "）" : "error: "
                        + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage())));
            }
        }
        JSONObject prev = lastResult;
        if (prev == null || !prev.optString("admin").equals(result.optString("admin"))
                || !prev.optString("file").equals(result.optString("file"))) {
            logger.atInfo().log("Besu peer directory: {} peers, static file {}, live {}",
                    state.size(), result.optString("file"), result.optString("admin"));
        }
        lastResult = result;
    }

    /** admin_peers 比對；先移除舊位址，再補上還沒連上的（Besu 會自己持續重試、斷線重連） */
    static JSONObject syncLive(String wsUrl, Map<String, JSONObject> state, List<String> removed) throws Exception {
        try (WsRpc ws = WsRpc.open(wsUrl)) {
            Object res = ws.call("admin_peers", new JSONArray());
            Set<String> connected = new HashSet<>();
            if (res instanceof JSONArray list) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject p = list.optJSONObject(i);
                    if (p != null) {
                        String pub = pubkey(p.optString("enode", ""));
                        if (pub == null) {
                            pub = pubkey(p.optString("id", ""));
                        }
                        if (pub != null) {
                            connected.add(pub);
                        }
                    }
                }
            }
            for (String old : removed) {
                try {
                    ws.call("admin_removePeer", new JSONArray().put(old));
                } catch (RpcError e) {
                    // 本來就不在 Besu 的名單裡
                }
            }
            int added = 0;
            int failed = 0;
            for (Map.Entry<String, JSONObject> e : state.entrySet()) {
                if (!connected.contains(e.getKey())) {
                    try {
                        ws.call("admin_addPeer", new JSONArray().put(e.getValue().optString("enode")));
                        added++;
                    } catch (RpcError err) {
                        failed++;
                        logger.atDebug().log("admin_addPeer {} failed: {}", e.getValue().optString("enode"), err.getMessage());
                    }
                }
            }
            return new JSONObject().put("connected", connected.size()).put("added", added).put("failed", failed);
        }
    }

    private static Map<String, JSONObject> loadState() {
        Map<String, JSONObject> state = new TreeMap<>();
        try {
            if (Files.exists(STATE_FILE)) {
                JSONObject json = new JSONObject(Files.readString(STATE_FILE, StandardCharsets.UTF_8));
                for (String k : json.keySet()) {
                    if (json.optJSONObject(k) != null && pubkey(k) != null) {
                        state.put(k, json.getJSONObject(k));
                    }
                }
            }
        } catch (Exception e) {
            logger.atWarn().log("Cannot read {}: {}", STATE_FILE, e.getMessage());
        }
        return state;
    }

    private static void saveState(Map<String, JSONObject> state) {
        try {
            Path tmp = STATE_FILE.resolveSibling(STATE_FILE.getFileName() + ".tmp");
            Files.writeString(tmp, new JSONObject(state).toString(2), StandardCharsets.UTF_8);
            Files.move(tmp, STATE_FILE, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            logger.atWarn().log("Cannot write {}: {}", STATE_FILE, e.getMessage());
        }
    }

    // ============ 本機 WebSocket JSON-RPC（一次一個請求） ============

    /** Besu 回傳的 JSON-RPC 錯誤（例如沒開 ADMIN：Method not enabled） */
    static final class RpcError extends Exception {
        RpcError(String message) {
            super(message);
        }
    }

    static final class WsRpc implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();
        private WebSocket socket;
        private int nextId = 1;

        static WsRpc open(String url) throws Exception {
            WsRpc rpc = new WsRpc();
            rpc.socket = HttpClient.newBuilder().connectTimeout(WS_TIMEOUT).build()
                    .newWebSocketBuilder().connectTimeout(WS_TIMEOUT)
                    .buildAsync(URI.create(url), rpc)
                    .get(WS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return rpc;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                messages.offer(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        Object call(String method, JSONArray params) throws Exception {
            int id = nextId++;
            socket.sendText(new JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method)
                    .put("params", params).toString(), true).get(WS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            long deadline = System.currentTimeMillis() + WS_TIMEOUT.toMillis();
            while (true) {
                long left = deadline - System.currentTimeMillis();
                String msg = left > 0 ? messages.poll(left, TimeUnit.MILLISECONDS) : null;
                if (msg == null) {
                    throw new IOException(method + " 逾時");
                }
                JSONObject r = new JSONObject(msg);
                if (r.optInt("id", -1) != id) {
                    continue; // 不是這個請求的回覆
                }
                if (r.has("error")) {
                    throw new RpcError(r.getJSONObject("error").optString("message", "error"));
                }
                return r.opt("result");
            }
        }

        @Override
        public void close() {
            try {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
            } catch (Exception e) {
                socket.abort();
            }
        }
    }
}
