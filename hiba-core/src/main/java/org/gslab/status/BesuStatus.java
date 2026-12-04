package org.gslab.status;

import java.io.File;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.gslab.sdns.AcctRole;
import org.gslab.sdns.HiBAInitial;
import org.gslab.sdns.HiBANetwork;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.rlp.RlpDecoder;
import org.web3j.rlp.RlpEncoder;
import org.web3j.rlp.RlpList;
import org.web3j.rlp.RlpString;
import org.web3j.rlp.RlpType;
import org.web3j.utils.Numeric;

/**
 * Besu／QBFT 區塊鏈狀態（網頁 /besu、API /api/besu）。
 * <ul>
 * <li>每台節點：{@link #startReporting()} 每 30 秒查本機 Besu（env.json {@code Blockchain.rpcURL}）的高度、peers、
 * 是否同步中、版本、節點金鑰位址（net_enode 公鑰的 keccak，也就是 QBFT Validator 位址），送給 accounting server
 * （POST /api/besu）。</li>
 * <li>accounting server：{@link #startChainView()} 每 10 秒從自己的 RPC 讀最近的區塊：出塊者（miner）、時間間隔、
 * 交易數，並從最新區塊的 extraData（RLP）解出 Validator 名單、簽章數與輪次，不需要 QBFT API。</li>
 * <li>P2P 連線：Besu 只有 ADMIN API（admin_peers）會列出 peer，這裡不開；改讀作業系統的 TCP 連線表
 * （/proc/net/tcp、tcp6）中連到本機 P2P 埠（net_enode 的埠，預設 30303）或從本機連出去的已建立連線，
 * accounting server 依 IP 對應回節點，畫成拓撲。Besu 用 bridge 網路（如 Pi）或經過 NAT 的那一側看不到真實位址，
 * 由另一側的紀錄補上。</li>
 * <li>Besu 節點目錄：節點回報時帶上 enode，accounting server 在回覆裡附上「其他 Besu 的 enode 名單」，
 * 節點寫進 static-nodes.json 並經本機 ADMIN API 即時補連線，與網路架構無關（見 {@link BesuPeers}）。</li>
 * </ul>
 * 節點回報沒有簽章，只用來顯示與交換 enode（enode 由 Besu 建立連線時的公鑰驗證把關），不影響任何授權。
 * Validator 名單與出塊者來自鏈本身。
 */
public final class BesuStatus {

    private static final Logger logger = LoggerFactory.getLogger(BesuStatus.class);

    private static final long REPORT_EVERY_SEC = 30;
    private static final long SCAN_EVERY_SEC = 10;
    private static final long STALE_MS = 120_000L;
    private static final int RECENT_BLOCKS = 60;
    private static final int MAX_NODES = 64;
    private static final int MAX_LINKS = 64;
    /** 落後超過這麼多個區塊就標示「落後」 */
    private static final long BEHIND_BLOCKS = 5;
    /** genesis 的 emptyblockperiodseconds；沒有交易時每隔這麼久出一個空區塊（可用 env.json Blockchain.emptyBlockPeriodSeconds 覆寫） */
    private static final int DEFAULT_EMPTY_BLOCK_PERIOD_SEC = 600;

    private static final HttpClient CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private static final Map<String, JSONObject> REPORTS = new ConcurrentHashMap<>();
    private static volatile boolean reporting = false;
    private static volatile boolean viewing = false;

    // accounting server 的鏈資料（scan 執行緒寫、HTTP 執行緒讀）
    private static final TreeMap<Long, JSONObject> BLOCKS = new TreeMap<>();
    private static volatile String viewRpcUrl = "";
    private static volatile String viewError = "尚未讀取";
    private static volatile long chainId = -1;
    private static volatile String genesisHash = "";
    private static volatile List<String> validators = List.of();
    private static volatile long lastScanAt = 0;
    private static volatile int emptyBlockPeriodSec = DEFAULT_EMPTY_BLOCK_PERIOD_SEC;

    private BesuStatus() {}

    // ============ 共用：讀設定、JSON-RPC ============

    private static JSONObject chainConfig() {
        try {
            JSONObject env = new JSONObject(Files.readString(new File("./env.json").toPath()));
            JSONObject chain = env.optJSONObject("Blockchain");
            return chain == null ? new JSONObject() : chain;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String rpcUrl(JSONObject chain) {
        String env = System.getenv("BLOCKCHAIN_RPC_URL");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return chain.optString("rpcURL", "").trim();
    }

    /**
     * 送一批 JSON-RPC 呼叫（Besu 支援 batch），回傳 id → result。
     *
     * @param calls 每個元素為 {method, params(JSONArray)}；id 為索引
     */
    private static Map<Integer, Object> batch(String url, List<Object[]> calls, int timeoutSec) throws Exception {
        JSONArray body = new JSONArray();
        for (int i = 0; i < calls.size(); i++) {
            body.put(new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", i)
                    .put("method", calls.get(i)[0])
                    .put("params", calls.get(i)[1]));
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("RPC HTTP " + response.statusCode());
        }
        JSONArray results = new JSONArray(response.body());
        Map<Integer, Object> map = new HashMap<>();
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.getJSONObject(i);
            int id = r.optInt("id", -1);
            if (r.has("error")) {
                map.put(id, new IllegalStateException(r.getJSONObject("error").optString("message", "error")));
            } else {
                map.put(id, r.opt("result"));
            }
        }
        return map;
    }

    private static Object[] call(String method, Object... params) {
        JSONArray array = new JSONArray();
        for (Object p : params) {
            array.put(p);
        }
        return new Object[] {method, array};
    }

    private static long quantity(Object hex) {
        if (!(hex instanceof String s) || !s.startsWith("0x") || s.length() < 3) {
            return -1;
        }
        return new BigInteger(s.substring(2), 16).longValue();
    }

    /** enode 公鑰（128 hex）→ 位址（keccak256 後 20 bytes），QBFT 用這個位址當 Validator */
    static String enodeAddress(String enode) {
        if (enode == null || !enode.startsWith("enode://")) {
            return "";
        }
        int at = enode.indexOf('@');
        String pub = enode.substring("enode://".length(), at < 0 ? enode.length() : at);
        if (!pub.matches("[0-9a-fA-F]{128}")) {
            return "";
        }
        byte[] hash = Hash.sha3(Numeric.hexStringToByteArray(pub));
        return Numeric.toHexString(Arrays.copyOfRange(hash, 12, 32)).toLowerCase(Locale.ROOT);
    }

    /** QBFT extraData = RLP[vanity, [validators], vote, round, [seals]] */
    static JSONObject decodeExtraData(String extraData) {
        JSONObject out = new JSONObject();
        try {
            RlpList outer = RlpDecoder.decode(Numeric.hexStringToByteArray(extraData));
            List<RlpType> fields = ((RlpList) outer.getValues().get(0)).getValues();
            JSONArray vals = new JSONArray();
            for (RlpType v : ((RlpList) fields.get(1)).getValues()) {
                vals.put(Numeric.toHexString(((RlpString) v).getBytes()).toLowerCase(Locale.ROOT));
            }
            out.put("validators", vals);
            if (fields.size() > 3 && fields.get(3) instanceof RlpString round) {
                byte[] bytes = round.getBytes();
                out.put("round", bytes.length == 0 ? 0 : new BigInteger(1, bytes).longValue());
            }
            if (fields.size() > 4 && fields.get(4) instanceof RlpList seals) {
                out.put("seals", seals.getValues().size());
            }
        } catch (RuntimeException e) {
            out.put("decodeError", String.valueOf(e.getMessage()));
        }
        return out;
    }

    /** 區塊標頭欄位（RLP 順序）：n = 數值、b = bytes、x = extraData；? = 之後的分叉才有的欄位，區塊有才放 */
    private static final String[][] HEADER_FIELDS = {
            {"parentHash", "b"}, {"sha3Uncles", "b"}, {"miner", "b"}, {"stateRoot", "b"},
            {"transactionsRoot", "b"}, {"receiptsRoot", "b"}, {"logsBloom", "b"}, {"difficulty", "n"},
            {"number", "n"}, {"gasLimit", "n"}, {"gasUsed", "n"}, {"timestamp", "n"}, {"extraData", "x"},
            {"mixHash", "b"}, {"nonce", "b"}, {"baseFeePerGas", "n?"}, {"withdrawalsRoot", "b?"},
            {"blobGasUsed", "n?"}, {"excessBlobGas", "n?"}, {"parentBeaconBlockRoot", "b?"}, {"requestsHash", "b?"}};

    /**
     * 還原區塊 committed seals 的簽章者（Validator 位址）。
     * QBFT 的 seal 是對「extraData 的 seals 清空、保留實際輪次」的區塊標頭 keccak 簽章；
     * 區塊 hash 則是輪次也歸 0 的版本，用它確認標頭序列化正確，不對就回傳 null（不猜）。
     */
    static JSONArray sealSigners(JSONObject b) {
        try {
            RlpList outer = RlpDecoder.decode(Numeric.hexStringToByteArray(b.getString("extraData")));
            List<RlpType> f = ((RlpList) outer.getValues().get(0)).getValues();
            if (f.size() < 5 || !(f.get(4) instanceof RlpList seals)) {
                return null;
            }
            byte[] sealExtra = RlpEncoder.encode(new RlpList(f.get(0), f.get(1), f.get(2), f.get(3), new RlpList()));
            byte[] hashExtra = RlpEncoder.encode(
                    new RlpList(f.get(0), f.get(1), f.get(2), RlpString.create(BigInteger.ZERO), new RlpList()));
            String blockHash = Numeric.toHexString(Hash.sha3(headerRlp(b, hashExtra)));
            if (!blockHash.equalsIgnoreCase(b.optString("hash"))) {
                return null;
            }
            byte[] sealHash = Hash.sha3(headerRlp(b, sealExtra));
            JSONArray out = new JSONArray();
            for (RlpType s : seals.getValues()) {
                byte[] sig = ((RlpString) s).getBytes();
                if (sig.length != 65) {
                    return null;
                }
                byte v = sig[64] < 27 ? (byte) (sig[64] + 27) : sig[64];
                Sign.SignatureData sd = new Sign.SignatureData(v,
                        Arrays.copyOfRange(sig, 0, 32), Arrays.copyOfRange(sig, 32, 64));
                out.put("0x" + Keys.getAddress(Sign.signedMessageHashToKey(sealHash, sd)).toLowerCase(Locale.ROOT));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] headerRlp(JSONObject b, byte[] extraData) {
        List<RlpType> list = new ArrayList<>();
        for (String[] field : HEADER_FIELDS) {
            String type = field[1];
            if (type.endsWith("?") && !b.has(field[0])) {
                continue;
            }
            if (type.equals("x")) {
                list.add(RlpString.create(extraData));
            } else if (type.startsWith("n")) {
                list.add(RlpString.create(Numeric.toBigInt(b.getString(field[0]))));
            } else {
                list.add(RlpString.create(Numeric.hexStringToByteArray(b.getString(field[0]))));
            }
        }
        return RlpEncoder.encode(new RlpList(list));
    }

    // ============ 節點：查本機 Besu、送給 accounting server ============

    public static synchronized void startReporting() {
        if (reporting) {
            return;
        }
        reporting = true;
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "besu-status-report");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(BesuStatus::reportOnce, 20, REPORT_EVERY_SEC, TimeUnit.SECONDS);
    }

    /** 本機 Besu 的狀態（不論成功與否都會回傳，失敗時 ok=false 並附原因） */
    static JSONObject probeLocal() {
        JSONObject chain = chainConfig();
        String url = rpcUrl(chain);
        JSONObject r = new JSONObject()
                .put("name", HiBAInitial.nodeName == null ? "" : HiBAInitial.nodeName)
                .put("ip", selfIp(url))
                .put("rpcUrl", url)
                .put("local", isLocal(url))
                .put("reportedAt", System.currentTimeMillis());
        JSONObject peerSync = BesuPeers.lastResult();
        if (peerSync != null) {
            r.put("peerSync", peerSync);
        }
        if (url.isBlank()) {
            return r.put("ok", false).put("error", "env.json 沒有設定 Blockchain.rpcURL");
        }
        try {
            Map<Integer, Object> res = batch(url, List.of(
                    call("eth_blockNumber"),
                    call("net_peerCount"),
                    call("eth_syncing"),
                    call("web3_clientVersion"),
                    call("net_enode"),
                    call("eth_getBlockByNumber", "latest", false),
                    call("eth_getBlockByNumber", "0x0", false)), 5);
            r.put("ok", true);
            r.put("blockNumber", quantity(res.get(0)));
            r.put("peers", quantity(res.get(1)));
            Object syncing = res.get(2);
            if (syncing instanceof JSONObject s) {
                r.put("syncing", true)
                        .put("syncCurrent", quantity(s.opt("currentBlock")))
                        .put("syncHighest", quantity(s.opt("highestBlock")));
            } else {
                r.put("syncing", false);
            }
            if (res.get(3) instanceof String v) {
                r.put("clientVersion", v);
            }
            if (res.get(4) instanceof String enode) {
                r.put("enode", enode);
                r.put("address", enodeAddress(enode));
                r.put("peerLinks", peerLinks(enodePort(enode)));
            }
            if (res.get(5) instanceof JSONObject latest) {
                r.put("latestTimestamp", quantity(latest.opt("timestamp")));
                r.put("latestHash", latest.optString("hash", ""));
            }
            if (res.get(6) instanceof JSONObject genesis) {
                r.put("genesisHash", genesis.optString("hash", ""));
            }
        } catch (Exception e) {
            r.put("ok", false).put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return r;
    }

    /** enode://pub@host:port?discport=… 的 P2P 埠 */
    static int enodePort(String enode) {
        int at = enode.lastIndexOf('@');
        int colon = enode.lastIndexOf(':');
        if (at < 0 || colon < at) {
            return 30303;
        }
        String port = enode.substring(colon + 1).replaceAll("[^0-9].*$", "");
        try {
            return Integer.parseInt(port);
        } catch (NumberFormatException e) {
            return 30303;
        }
    }

    /** 本機與其他 Besu 之間已建立的 TCP 連線（遠端 IP、是否由對方連進來） */
    static JSONArray peerLinks(int p2pPort) {
        JSONArray out = new JSONArray();
        for (String file : new String[] {"/proc/net/tcp", "/proc/net/tcp6"}) {
            List<String> lines;
            try {
                lines = Files.readAllLines(Path.of(file));
            } catch (Exception e) {
                continue; // 非 Linux 或沒有 IPv6
            }
            for (int i = 1; i < lines.size() && out.length() < MAX_LINKS; i++) {
                JSONObject link = parseTcpLine(lines.get(i), p2pPort);
                if (link != null) {
                    out.put(link);
                }
            }
        }
        return out;
    }

    /** /proc/net/tcp 的一行：sl local_address rem_address st …；只取 ESTABLISHED（01）且一端是 P2P 埠的連線 */
    static JSONObject parseTcpLine(String line, int p2pPort) {
        String[] f = line.trim().split("\\s+");
        if (f.length < 4 || !"01".equals(f[3])) {
            return null;
        }
        String[] local = f[1].split(":");
        String[] remote = f[2].split(":");
        if (local.length != 2 || remote.length != 2) {
            return null;
        }
        try {
            int localPort = Integer.parseInt(local[1], 16);
            int remotePort = Integer.parseInt(remote[1], 16);
            boolean inbound = localPort == p2pPort;
            if (!inbound && remotePort != p2pPort) {
                return null;
            }
            String ip = procIp(remote[0]);
            if (ip == null || ip.startsWith("127.") || ip.equals("0:0:0:0:0:0:0:1")) {
                return null;
            }
            return new JSONObject().put("remote", ip).put("inbound", inbound);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** /proc/net/tcp 的位址：IPv4 為 8 hex（小端序），IPv6 為 4 組 8 hex（每組小端序）；IPv4-mapped 轉回 IPv4 */
    static String procIp(String hex) {
        int words = hex.length() / 8;
        if (hex.length() % 8 != 0 || (words != 1 && words != 4)) {
            return null;
        }
        byte[] b = new byte[words * 4];
        for (int w = 0; w < words; w++) {
            for (int i = 0; i < 4; i++) {
                int at = w * 8 + 6 - 2 * i;
                b[w * 4 + i] = (byte) Integer.parseInt(hex.substring(at, at + 2), 16);
            }
        }
        try {
            return InetAddress.getByAddress(b).getHostAddress();
        } catch (Exception e) {
            return null;
        }
    }

    /** rpcURL 是否指向本機（不是本機的 Besu 不能代表這台節點，不拿來對應 Validator） */
    static boolean isLocal(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) {
                return false;
            }
            if (host.equalsIgnoreCase("localhost") || host.equals(HiBANetwork.LOCAL_IP)) {
                return true;
            }
            // 專用 accounting server 不參加選舉，LOCAL_IP 是空的：改看這個位址是不是本機某張網卡的
            InetAddress address = InetAddress.getByName(host);
            return address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 這台的 IP：LOCAL_IP 沒有設定時（專用 accounting server），用指向本機網卡的 rpcURL 主機 */
    static String selfIp(String url) {
        String ip = HiBANetwork.LOCAL_IP;
        if (ip != null && !ip.isBlank() && !"None".equals(ip)) {
            return ip;
        }
        try {
            String host = URI.create(url).getHost();
            if (host != null && isLocal(url) && !InetAddress.getByName(host).isLoopbackAddress()) {
                return host;
            }
        } catch (Exception e) {
            // 沒有可用的位址
        }
        return "";
    }

    private static volatile String lastDelivery = "";

    private static void reportOnce() {
        String acct = null;
        try {
            JSONObject report = probeLocal();
            NodeStatusRegistry registry = NodeStatusRegistry.get();
            if (registry.isEnabled()) {
                String err = accept(report, HiBANetwork.LOCAL_IP);
                logDelivery(err == null ? 200 : 400, err == null ? "" : err);
                if (err == null) {
                    applyDirectory(report, peerDirectoryFor(report.optString("name")));
                }
                return;
            }
            acct = AcctRole.knownAcct();
            if (acct == null) {
                acct = AcctRole.currentAcct();
            }
            if (acct == null || acct.isBlank()) {
                acct = HiBAInitial.accountingServer;
            }
            if (acct == null || acct.isBlank()) {
                return;
            }
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://" + acct + ":" + HiBAInitial.HTTP_REQUEST_PORT + "/api/besu"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(report.toString(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            logDelivery(response.statusCode(), response.body());
            if (response.statusCode() == 200) {
                // 新版 accounting server 在回覆裡附上 Besu 節點目錄；舊版沒有就不動
                applyDirectory(report, new JSONObject(response.body()).optJSONArray("peers"));
            }
        } catch (Exception e) {
            // 送不出去也要看得到（結果有變才記錄）：例如找不到目前的 accounting server、送到離線的設定位址
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logDelivery(0, (acct == null ? "" : acct + ": ") + why);
        }
    }

    private static void applyDirectory(JSONObject report, JSONArray peers) {
        try {
            BesuPeers.apply(peers, report.optString("enode", ""), report.optBoolean("local"), chainConfig());
        } catch (RuntimeException e) {
            logger.atWarn().log("Besu peer directory not applied: {}", e.getMessage());
        }
    }

    /** accounting server：給 name 這台的 Besu 節點目錄（見 {@link BesuPeers}） */
    public static JSONArray peerDirectoryFor(String name) {
        return BesuPeers.directory(REPORTS.values(), validators, NodeStatusRegistry.get()::isKnownNode,
                name == null ? "" : name.trim());
    }

    private static void logDelivery(int status, String detail) {
        String summary = status + " " + detail;
        if (!summary.equals(lastDelivery)) { // 結果有變才記錄
            lastDelivery = summary;
            if (status == 200) {
                logger.atInfo().log("Besu status report accepted by accounting server");
            } else if (status == 0) {
                logger.atWarn().log("Besu status report not delivered ({})", detail);
            } else {
                logger.atWarn().log("Besu status report rejected ({}): {}", status, detail);
            }
        }
    }

    // ============ accounting server：保存回報 ============

    /**
     * 保存一份節點回報（只取已知欄位）。
     *
     * @return null 表示接受；否則為拒絕原因
     */
    public static String accept(JSONObject body, String remoteIp) {
        String name = body.optString("name", "").trim();
        if (name.isEmpty() || name.length() > 64) {
            return "缺少 name";
        }
        if (!REPORTS.containsKey(name) && REPORTS.size() >= MAX_NODES) {
            REPORTS.values().stream()
                    .min(Comparator.comparingLong(o -> o.optLong("receivedAt")))
                    .ifPresent(oldest -> REPORTS.remove(oldest.optString("name")));
        }
        JSONObject r = new JSONObject()
                .put("name", name)
                .put("ip", limit(body.optString("ip", ""), 64))
                .put("from", remoteIp == null ? "" : remoteIp)
                .put("rpcUrl", limit(body.optString("rpcUrl", ""), 200))
                .put("local", body.optBoolean("local", false))
                .put("ok", body.optBoolean("ok", false))
                .put("error", limit(body.optString("error", ""), 300))
                .put("blockNumber", body.optLong("blockNumber", -1))
                .put("peers", body.optLong("peers", -1))
                .put("syncing", body.optBoolean("syncing", false))
                .put("syncCurrent", body.optLong("syncCurrent", -1))
                .put("syncHighest", body.optLong("syncHighest", -1))
                .put("clientVersion", limit(body.optString("clientVersion", ""), 120))
                .put("address", hexOrEmpty(body.optString("address", ""), 42))
                .put("latestTimestamp", body.optLong("latestTimestamp", -1))
                .put("latestHash", hexOrEmpty(body.optString("latestHash", ""), 66))
                .put("genesisHash", hexOrEmpty(body.optString("genesisHash", ""), 66))
                .put("receivedAt", System.currentTimeMillis());
        String enode = BesuPeers.normalize(body.optString("enode", ""));
        r.put("enode", enode == null ? "" : enode);
        JSONObject sync = body.optJSONObject("peerSync");
        if (sync != null) {
            r.put("peerSync", new JSONObject()
                    .put("entries", sync.optInt("entries", -1))
                    .put("file", limit(sync.optString("file", ""), 120))
                    .put("admin", limit(sync.optString("admin", ""), 120))
                    .put("connected", sync.optInt("connected", -1))
                    .put("added", sync.optInt("added", -1))
                    .put("at", sync.optLong("at", 0)));
        }
        JSONArray links = new JSONArray();
        JSONArray given = body.optJSONArray("peerLinks");
        for (int i = 0; given != null && i < given.length() && links.length() < MAX_LINKS; i++) {
            JSONObject l = given.optJSONObject(i);
            String ip = l == null ? "" : l.optString("remote", "");
            if (ip.matches("[0-9a-fA-F:.]{3,45}")) {
                links.put(new JSONObject().put("remote", ip).put("inbound", l.optBoolean("inbound", false)));
            }
        }
        r.put("peerLinks", links);
        REPORTS.put(name, r);
        return null;
    }

    private static String limit(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static String hexOrEmpty(String s, int len) {
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.length() == len && lower.matches("0x[0-9a-f]+") ? lower : "";
    }

    // ============ accounting server：讀鏈 ============

    public static synchronized void startChainView() {
        if (viewing) {
            return;
        }
        viewing = true;
        JSONObject chain = chainConfig();
        viewRpcUrl = rpcUrl(chain);
        emptyBlockPeriodSec = chain.optInt("emptyBlockPeriodSeconds", DEFAULT_EMPTY_BLOCK_PERIOD_SEC);
        if (viewRpcUrl.isBlank()) {
            viewError = "env.json 沒有設定 Blockchain.rpcURL";
            return;
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "besu-status-view");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(BesuStatus::scan, 0, SCAN_EVERY_SEC, TimeUnit.SECONDS);
    }

    private static void scan() {
        try {
            String url = viewRpcUrl;
            Map<Integer, Object> head = batch(url, List.of(
                    call("eth_chainId"),
                    call("eth_getBlockByNumber", "latest", false),
                    call("eth_getBlockByNumber", "0x0", false)), 10);
            if (!(head.get(1) instanceof JSONObject latest)) {
                throw new IllegalStateException("讀不到最新區塊");
            }
            chainId = quantity(head.get(0));
            if (head.get(2) instanceof JSONObject genesis) {
                genesisHash = genesis.optString("hash", "");
            }
            long latestNumber = quantity(latest.opt("number"));
            List<JSONObject> fetched = new ArrayList<>();
            synchronized (BLOCKS) {
                if (!BLOCKS.isEmpty() && BLOCKS.lastKey() > latestNumber) {
                    BLOCKS.clear(); // 鏈被重建（高度變小）
                }
            }
            long from;
            synchronized (BLOCKS) {
                from = BLOCKS.isEmpty() ? 0 : BLOCKS.lastKey() + 1;
            }
            from = Math.max(from, Math.max(0, latestNumber - RECENT_BLOCKS + 1));
            List<Object[]> calls = new ArrayList<>();
            for (long n = from; n < latestNumber; n++) {
                calls.add(call("eth_getBlockByNumber", "0x" + Long.toHexString(n), false));
            }
            if (!calls.isEmpty()) {
                Map<Integer, Object> res = batch(url, calls, 20);
                for (int i = 0; i < calls.size(); i++) {
                    if (res.get(i) instanceof JSONObject b) {
                        fetched.add(b);
                    }
                }
            }
            fetched.add(latest);
            synchronized (BLOCKS) {
                for (JSONObject b : fetched) {
                    JSONObject info = blockInfo(b);
                    BLOCKS.put(info.getLong("number"), info);
                }
                while (BLOCKS.size() > RECENT_BLOCKS) {
                    BLOCKS.pollFirstEntry();
                }
            }
            JSONObject extra = decodeExtraData(latest.optString("extraData", "0x"));
            JSONArray vals = extra.optJSONArray("validators");
            if (vals != null) {
                List<String> list = new ArrayList<>();
                for (int i = 0; i < vals.length(); i++) {
                    list.add(vals.getString(i));
                }
                validators = Collections.unmodifiableList(list);
            }
            lastScanAt = System.currentTimeMillis();
            viewError = "";
        } catch (Exception e) {
            viewError = e.getClass().getSimpleName() + ": " + e.getMessage();
            logger.atDebug().log("Besu status scan failed: {}", e.getMessage());
        }
    }

    private static JSONObject blockInfo(JSONObject b) {
        JSONArray txs = b.optJSONArray("transactions");
        JSONObject extra = decodeExtraData(b.optString("extraData", "0x"));
        JSONObject info = new JSONObject()
                .put("number", quantity(b.opt("number")))
                .put("hash", b.optString("hash", ""))
                .put("timestamp", quantity(b.opt("timestamp")))
                .put("miner", b.optString("miner", "").toLowerCase(Locale.ROOT))
                .put("txs", txs == null ? 0 : txs.length())
                .put("gasUsed", quantity(b.opt("gasUsed")))
                .put("round", extra.optLong("round", -1))
                .put("seals", extra.optInt("seals", -1));
        JSONArray signers = sealSigners(b);
        if (signers != null) {
            info.put("signers", signers);
        }
        return info;
    }

    // ============ 輸出 ============

    public static JSONObject toJson() {
        long now = System.currentTimeMillis();
        List<JSONObject> blocks;
        synchronized (BLOCKS) {
            blocks = new ArrayList<>(BLOCKS.values());
        }
        // 位址 → 節點（只採用 rpcURL 指向本機的回報）
        Map<String, JSONObject> byAddress = new HashMap<>();
        for (JSONObject r : REPORTS.values()) {
            String addr = r.optString("address", "");
            if (!addr.isEmpty() && r.optBoolean("local")) {
                JSONObject prev = byAddress.get(addr);
                if (prev == null || prev.optLong("receivedAt") < r.optLong("receivedAt")) {
                    byAddress.put(addr, r);
                }
            }
        }
        List<String> vals = validators;
        long latestNumber = blocks.isEmpty() ? -1 : blocks.get(blocks.size() - 1).optLong("number");

        // 最近區塊：間隔、出塊者名稱；各 Validator 出塊次數
        Map<String, Integer> proposed = new HashMap<>();
        Map<String, JSONObject> lastProposed = new HashMap<>();
        Map<String, Integer> signed = new HashMap<>();
        int signedBlocks = 0;
        List<Long> gaps = new ArrayList<>();
        List<Long> emptyGaps = new ArrayList<>();
        long txTotal = 0;
        long maxGap = 0;
        JSONArray blockArray = new JSONArray();
        JSONObject prev = null;
        for (JSONObject b : blocks) {
            JSONObject out = new JSONObject(b.toMap());
            // 區塊 0 的時間取自 genesis 設定，不是真的出塊時間，不算間隔
            if (prev != null && prev.optLong("number") > 0 && prev.optLong("number") == b.optLong("number") - 1) {
                long gap = b.optLong("timestamp") - prev.optLong("timestamp");
                out.put("gap", gap);
                gaps.add(gap);
                maxGap = Math.max(maxGap, gap);
                if (b.optInt("txs") == 0) {
                    emptyGaps.add(gap);
                }
            }
            String miner = b.optString("miner");
            JSONObject node = byAddress.get(miner);
            if (node != null) {
                out.put("minerName", node.optString("name"));
            }
            proposed.merge(miner, 1, Integer::sum);
            JSONArray signers = b.optJSONArray("signers");
            if (signers != null && b.optLong("number") > 0) {
                signedBlocks++;
                for (int i = 0; i < signers.length(); i++) {
                    signed.merge(signers.getString(i), 1, Integer::sum);
                }
            }
            lastProposed.put(miner, b);
            txTotal += b.optInt("txs");
            blockArray.put(out);
            prev = b;
        }
        JSONArray newestFirst = new JSONArray();
        for (int i = blockArray.length() - 1; i >= 0; i--) {
            newestFirst.put(blockArray.get(i));
        }

        // Validator 狀態
        int healthy = 0;
        JSONArray valArray = new JSONArray();
        for (String addr : vals) {
            JSONObject v = new JSONObject().put("address", addr).put("proposed", proposed.getOrDefault(addr, 0))
                    .put("signed", signed.getOrDefault(addr, 0));
            JSONObject last = lastProposed.get(addr);
            if (last != null) {
                v.put("lastProposedNumber", last.optLong("number")).put("lastProposedAt", last.optLong("timestamp"));
            }
            JSONObject r = byAddress.get(addr);
            String state = nodeState(r, latestNumber, now);
            if ("ok".equals(state)) {
                healthy++;
            }
            v.put("state", state);
            if (r != null) {
                v.put("name", r.optString("name"))
                        .put("ip", r.optString("ip"))
                        .put("blockNumber", r.optLong("blockNumber"))
                        .put("peers", r.optLong("peers"))
                        .put("clientVersion", r.optString("clientVersion"))
                        .put("reportAgeSec", (now - r.optLong("receivedAt")) / 1000);
            }
            valArray.put(v);
        }

        // 所有回報的 Besu 節點
        List<JSONObject> reports = new ArrayList<>(REPORTS.values());
        reports.sort(Comparator.comparing(o -> o.optString("name")));
        JSONArray nodeArray = new JSONArray();
        for (JSONObject r : reports) {
            JSONObject n = new JSONObject(r.toMap());
            n.put("validator", r.optBoolean("local") && vals.contains(r.optString("address")));
            n.put("state", nodeState(r, latestNumber, now));
            n.put("reportAgeSec", (now - r.optLong("receivedAt")) / 1000);
            if (!genesisHash.isEmpty() && !r.optString("genesisHash").isEmpty()) {
                n.put("sameGenesis", genesisHash.equalsIgnoreCase(r.optString("genesisHash")));
            }
            nodeArray.put(n);
        }

        JSONObject latest = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
        JSONObject out = new JSONObject()
                .put("links", links(reports))
                .put("generatedAt", now)
                .put("rpcUrl", viewRpcUrl)
                .put("error", viewError)
                .put("lastScanAt", lastScanAt)
                .put("scanIntervalSec", SCAN_EVERY_SEC)
                .put("reportIntervalSec", REPORT_EVERY_SEC)
                .put("chainId", chainId)
                .put("genesisHash", genesisHash)
                .put("emptyBlockPeriodSec", emptyBlockPeriodSec)
                .put("validatorCount", vals.size())
                .put("quorum", quorum(vals.size()))
                .put("healthyValidators", healthy)
                .put("validators", valArray)
                .put("nodes", nodeArray)
                .put("blocks", newestFirst)
                .put("window", new JSONObject()
                        .put("blocks", blocks.size())
                        .put("from", blocks.isEmpty() ? -1 : blocks.get(0).optLong("number"))
                        .put("to", latestNumber)
                        .put("txTotal", txTotal)
                        .put("signedBlocks", signedBlocks)
                        .put("maxGapSec", maxGap)
                        .put("medianGapSec", median(gaps))
                        .put("medianEmptyGapSec", median(emptyGaps)));
        if (latest != null) {
            long since = now / 1000 - latest.optLong("timestamp");
            JSONObject l = new JSONObject(latest.toMap()).put("secondsAgo", since);
            JSONObject node = byAddress.get(latest.optString("miner"));
            if (node != null) {
                l.put("minerName", node.optString("name"));
            }
            out.put("latest", l);
            // 沒有交易時每 emptyBlockPeriodSec 秒出一個空區塊；超過這段時間再加 2 分鐘仍沒有新區塊，就可能停了
            out.put("stalled", since > emptyBlockPeriodSec + 120L);
        }
        return out;
    }

    /**
     * 節點之間的 P2P 連線（兩側任一側看到就算），依 IP 對應回節點名稱；
     * 經過 NAT 而對應不到的那一側略過（另一側會看到真實位址）。
     */
    private static JSONArray links(List<JSONObject> reports) {
        Map<String, String> nameByIp = new HashMap<>();
        for (JSONObject r : reports) {
            if (r.optBoolean("local") && !r.optString("ip").isEmpty()) {
                nameByIp.put(r.optString("ip"), r.optString("name"));
            }
        }
        Map<String, JSONObject> edges = new TreeMap<>();
        for (JSONObject r : reports) {
            String name = r.optString("name");
            JSONArray links = r.optJSONArray("peerLinks");
            if (!r.optBoolean("local") || links == null) {
                continue;
            }
            for (int i = 0; i < links.length(); i++) {
                JSONObject l = links.getJSONObject(i);
                String other = nameByIp.get(l.optString("remote"));
                if (other == null || other.equals(name)) {
                    continue;
                }
                String a = name.compareTo(other) < 0 ? name : other;
                String b = a.equals(name) ? other : name;
                JSONObject e = edges.computeIfAbsent(a + "|" + b,
                        k -> new JSONObject().put("a", a).put("b", b).put("seenBy", new JSONArray()));
                e.put("dialer", l.optBoolean("inbound") ? other : name);
                if (!e.getJSONArray("seenBy").toList().contains(name)) {
                    e.getJSONArray("seenBy").put(name);
                }
            }
        }
        return new JSONArray(edges.values());
    }

    /** ok / stale（回報過期）/ none（沒有回報）/ down（Besu 沒回應）/ syncing / nopeers / behind */
    private static String nodeState(JSONObject r, long latestNumber, long now) {
        if (r == null) {
            return "none";
        }
        if (now - r.optLong("receivedAt") > STALE_MS) {
            return "stale";
        }
        if (!r.optBoolean("ok")) {
            return "down";
        }
        if (r.optBoolean("syncing")) {
            return "syncing";
        }
        if (r.optLong("peers") == 0) {
            return "nopeers";
        }
        if (latestNumber >= 0 && latestNumber - r.optLong("blockNumber") > BEHIND_BLOCKS) {
            return "behind";
        }
        return "ok";
    }

    /** QBFT 需要 ceil(2n/3) 個 Validator 才能出塊 */
    static int quorum(int n) {
        return (2 * n + 2) / 3;
    }

    private static long median(List<Long> list) {
        if (list.isEmpty()) {
            return -1;
        }
        List<Long> sorted = new ArrayList<>(list);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }
}
