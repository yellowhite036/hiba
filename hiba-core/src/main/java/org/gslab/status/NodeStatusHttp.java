package org.gslab.status;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultFileRegion;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.gslab.governance.GovernanceClient;
import org.gslab.sdns.AcctRole;
import org.gslab.sdns.HiBAInitial;
import org.gslab.sdns.HiBANetwork;
import org.gslab.security.SettingSync;
import org.gslab.task.TaskTracker;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 節點狀態頁的 HTTP 路由。
 * <p>accounting server 上：</p>
 * <ul>
 * <li>GET / 、GET /nodes → 狀態網頁（resources/web/nodes.html）</li>
 * <li>GET /api/nodes → 狀態 JSON（安裝腳本也會讀它）</li>
 * <li>DELETE /api/nodes/{name} → 從節點表移除一台離線節點（在線的回 409）</li>
 * <li>GET /dist/hiba-core-0.0.1.jar.md5?node=&amp;have=&amp;running= → 目前提供的 jar 的 md5；
 *     節點的自動更新程式（hiba_autoupdate.sh）每次檢查時呼叫，順便回報自己的版本</li>
 * <li>GET /dist/hiba-core-0.0.1.jar → 下載 jar（見 {@link DistJar}）</li>
 * </ul>
 * <p>每台都有：GET /chain 區塊鏈動作紀錄網頁；GET /api/chain 由 accounting server 回答（{@link ChainActivity}），
 * 一般節點轉送過去。GET /api/wallets 列出各節點 TPM 簽過的設備錢包聲明（{@link WalletAttestation}），
 * POST /api/wallets 由節點送聲明給 accounting server。</p>
 * <p>每台都有：GET /besu 區塊鏈狀態網頁（Validator、各 Besu 節點高度與 peers、出塊者）；GET /api/besu 由 accounting server
 * 回答（{@link BesuStatus}），一般節點轉送過去；POST /api/besu 由節點送本機 Besu 的狀態給 accounting server。
 * GET /topology 區塊鏈拓撲網頁（Broker 階層／實體網段／P2P 共識，加上每個區塊的出塊者與簽章者）。</p>
 * <p>每台都有：GET /gov 治理投票網頁，資料是這台自己的 /api/gov。任何人都能看；提案、投票只接受本機連線
 * （從別台用 SSH 通道：hiba_ctl.sh gov-ui &lt;節點&gt;），並要求 X-HiBA-Gov 標頭與 localhost 的 Host，
 * 擋掉瀏覽器裡其他網站代送的請求。</p>
 * <p>一般節點上：同樣提供 GET / 、GET /nodes 網頁，GET /api/nodes 與 DELETE /api/nodes/{name}
 * 轉送給 env.json 設定的 accounting server，所以從任何一台節點都能看狀態頁。</p>
 */
public final class NodeStatusHttp {

    private static final Logger logger = LoggerFactory.getLogger(NodeStatusHttp.class);
    private static final String PAGE_RESOURCE = "/web/nodes.html";
    private static final String CHAIN_PAGE_RESOURCE = "/web/chain.html";
    private static final String BESU_PAGE_RESOURCE = "/web/besu.html";
    private static final String TOPOLOGY_PAGE_RESOURCE = "/web/topology.html";
    private static final String GOV_PAGE_RESOURCE = "/web/gov.html";
    private static final String FILES_PAGE_RESOURCE = "/web/files.html";
    /** 讀檔紀錄要讀很多小檔，不在 Netty 的執行緒做 */
    private static final ExecutorService READS_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "read-history");
        t.setDaemon(true);
        return t;
    });
    /** 提案、投票必須帶這個標頭：瀏覽器跨網站送不出自訂標頭（會先 preflight，這裡不回 CORS） */
    static final String GOV_HEADER = "X-HiBA-Gov";
    private static final String NODE_PATH_PREFIX = "/api/nodes/";
    private static final String DIST_JAR_PATH = "/dist/" + DistJar.FILE_NAME;
    private static final String DIST_MD5_PATH = DIST_JAR_PATH + ".md5";
    private static final String DIST_SIG_PATH = DIST_JAR_PATH + ".sig";

    private NodeStatusHttp() {}

    /** @return true 表示已處理這個請求（呼叫端不要再處理） */
    public static boolean handle(ChannelHandlerContext ctx, FullHttpRequest request) {
        String path = request.uri();
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        NodeStatusRegistry registry = NodeStatusRegistry.get();
        if (HttpMethod.GET.equals(request.method()) && "/api/acct".equals(path)) {
            // 各節點用來找出目前的 accounting server（AcctRole）；只回答本機已知的資訊，不再去問別台
            boolean dedicated = registry.isEnabled() && !registry.isActing();
            send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                    AcctRole.describe(dedicated).toString().getBytes(StandardCharsets.UTF_8));
            return true;
        }
        if (path.equals("/api/gov") || path.startsWith("/api/gov/")) {
            handleGov(ctx, request, path);
            return true;
        }
        if (path.equals("/api/tasks") || path.startsWith(TASK_PATH_PREFIX)) {
            handleTasks(ctx, request, path);
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && ("/chain".equals(path) || "/chain/".equals(path))) {
            // 區塊鏈動作紀錄網頁：每台都提供，資料（/api/chain）由 accounting server 回答或轉送過去
            sendHtml(ctx, CHAIN_PAGE_RESOURCE);
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/chain".equals(path)) {
            if (registry.isEnabled()) {
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                        ChainActivity.get().toJson().toString().getBytes(StandardCharsets.UTF_8));
            } else {
                proxyToAcct(ctx, "GET", path, false);
            }
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && ("/gov".equals(path) || "/gov/".equals(path))) {
            // 治理投票網頁：每台都提供，顯示這台的投票身分；按鈕只在本機連線（或 SSH 通道）時可用
            sendHtml(ctx, GOV_PAGE_RESOURCE);
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && ("/files".equals(path) || "/files/".equals(path))) {
            // 讀檔網頁：每台都提供。可以讀的檔案來自 /api/nodes，紀錄來自這台的 /api/reads；
            // 讀檔按鈕送一般的 getFile 任務（POST /），只有本機連線（或 SSH 通道：hiba_ctl.sh files-ui）才會被接受
            sendHtml(ctx, FILES_PAGE_RESOURCE);
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && "/api/reads".equals(path)) {
            int limit = 30;
            List<String> l = new QueryStringDecoder(request.uri()).parameters().get("limit");
            if (l != null && !l.isEmpty()) {
                try {
                    limit = Integer.parseInt(l.get(0));
                } catch (NumberFormatException ignored) {
                    // 用預設值
                }
            }
            int n = limit;
            READS_EXECUTOR.execute(() -> {
                JSONObject out;
                try {
                    out = ReadHistory.list(new File("./response"), n);
                    out.put("node", String.valueOf(HiBAInitial.nodeName));
                } catch (RuntimeException e) {
                    out = new JSONObject().put("error", String.valueOf(e.getMessage()));
                }
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                        out.toString().getBytes(StandardCharsets.UTF_8));
            });
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && ("/besu".equals(path) || "/besu/".equals(path))) {
            // 區塊鏈狀態網頁（Validator、各 Besu 節點、出塊者）：每台都提供，資料由 accounting server 回答或轉送過去
            sendHtml(ctx, BESU_PAGE_RESOURCE);
            return true;
        }
        if (HttpMethod.GET.equals(request.method()) && ("/topology".equals(path) || "/topology/".equals(path))) {
            // 區塊鏈拓撲網頁（Broker 階層／實體網段／P2P 三種檢視 + 每個區塊的出塊者與簽章）：資料來自 /api/nodes、/api/besu
            sendHtml(ctx, TOPOLOGY_PAGE_RESOURCE);
            return true;
        }
        if ("/api/settings".equals(path)) {
            settings(ctx, request);
            return true;
        }
        if ("/api/besu".equals(path)) {
            besu(ctx, request, registry);
            return true;
        }
        if ("/api/wallets".equals(path)) {
            wallets(ctx, request, registry);
            return true;
        }
        if (!registry.isEnabled()) {
            return handleOnNode(ctx, request);
        }
        if (HttpMethod.DELETE.equals(request.method()) && path.startsWith(NODE_PATH_PREFIX)) {
            forget(ctx, URLDecoder.decode(path.substring(NODE_PATH_PREFIX.length()), StandardCharsets.UTF_8));
            return true;
        }
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }
        switch (path) {
            case "/":
            case "/nodes":
            case "/nodes/":
                byte[] page = loadResource(PAGE_RESOURCE);
                if (page == null) {
                    send(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "text/plain; charset=UTF-8",
                            "nodes.html not found in jar".getBytes(StandardCharsets.UTF_8));
                } else {
                    send(ctx, HttpResponseStatus.OK, "text/html; charset=UTF-8", page);
                }
                return true;
            case "/api/nodes":
                byte[] json = NodeStatusRegistry.get().toJson().toString().getBytes(StandardCharsets.UTF_8);
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", json);
                return true;
            case DIST_MD5_PATH:
                distMd5(ctx, request);
                return true;
            case DIST_JAR_PATH:
                distJar(ctx);
                return true;
            case DIST_SIG_PATH:
                distSig(ctx);
                return true;
            default:
                return false;
        }
    }

    // ============ 一般節點：網頁自己提供，資料轉送給 accounting server ============

    private static final HttpClient PROXY_CLIENT =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private static boolean handleOnNode(ChannelHandlerContext ctx, FullHttpRequest request) {
        HttpMethod method = request.method();
        String path = request.uri();
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        if (HttpMethod.GET.equals(method)) {
            switch (path) {
                case "/":
                case "/nodes":
                case "/nodes/":
                    sendPage(ctx);
                    return true;
                case "/api/nodes":
                    proxyToAcct(ctx, "GET", path, true);
                    return true;
                // 每台都提供自己執行中的 jar：Pi 改成一般節點後，各節點的自動更新仍可從 Pi 取得新版
                case DIST_MD5_PATH:
                    distMd5(ctx, request);
                    return true;
                case DIST_JAR_PATH:
                    distJar(ctx);
                    return true;
                case DIST_SIG_PATH:
                    distSig(ctx);
                    return true;
                default:
                    return false;
            }
        }
        if (HttpMethod.DELETE.equals(method) && path.startsWith(NODE_PATH_PREFIX)) {
            proxyToAcct(ctx, "DELETE", path, false);
            return true;
        }
        return false;
    }

    /**
     * 非同步轉送給 accounting server（不卡住 Netty 的執行緒）。
     *
     * @param rawPath 原始（已 URL 編碼）的路徑，原樣轉送
     * @param annotate true 時在回傳的 JSON 加上 accounting server 位址與「透過哪台節點檢視」
     */
    private static void proxyToAcct(ChannelHandlerContext ctx, String method, String rawPath, boolean annotate) {
        // 目前的 accounting server（可能是接手的根網段 broker）；還不知道時先用設定的位址，並在背景重新找
        String known = AcctRole.knownAcct();
        if (known == null) {
            CompletableFuture.runAsync(AcctRole::currentAcct);
        }
        String acct = known != null ? known : HiBAInitial.accountingServer;
        if (acct == null || acct.isBlank()) {
            sendError(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "這台節點的 env.json 沒有設定 accountingServer");
            return;
        }
        URI uri;
        try {
            uri = URI.create("http://" + acct + ":" + HiBAInitial.HTTP_REQUEST_PORT + rawPath);
        } catch (IllegalArgumentException e) {
            sendError(ctx, HttpResponseStatus.BAD_REQUEST, "路徑不正確");
            return;
        }
        HttpRequest proxied = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        PROXY_CLIENT
                .sendAsync(proxied, java.net.http.HttpResponse.BodyHandlers.ofByteArray()) // Netty 也有 HttpResponse
                .whenComplete((resp, err) -> {
                    if (err != null) {
                        sendError(ctx, HttpResponseStatus.BAD_GATEWAY,
                                "連不到 accounting server " + acct + "（" + rootMessage(err) + "）");
                        return;
                    }
                    byte[] body = resp.body();
                    if (annotate && resp.statusCode() == 200) {
                        body = annotate(body, acct);
                    }
                    String type = resp.headers().firstValue("content-type").orElse("application/json; charset=UTF-8");
                    send(ctx, HttpResponseStatus.valueOf(resp.statusCode()), type, body);
                });
    }

    private static byte[] annotate(byte[] body, String acct) {
        try {
            JSONObject json = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONObject server = json.optJSONObject("accountingServer");
            if (server == null) {
                server = new JSONObject();
                json.put("accountingServer", server);
            }
            server.put("address", acct);
            json.put("viewedVia", new JSONObject()
                    .put("name", HiBAInitial.nodeName == null ? JSONObject.NULL : HiBAInitial.nodeName)
                    .put("ip", HiBANetwork.LOCAL_IP == null ? JSONObject.NULL : HiBANetwork.LOCAL_IP));
            return json.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            return body;
        }
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private static void sendError(ChannelHandlerContext ctx, HttpResponseStatus status, String message) {
        send(ctx, status, "application/json; charset=UTF-8",
                new JSONObject().put("error", message).toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void sendPage(ChannelHandlerContext ctx) {
        sendHtml(ctx, PAGE_RESOURCE);
    }

    private static void sendHtml(ChannelHandlerContext ctx, String resource) {
        byte[] page = loadResource(resource);
        if (page == null) {
            send(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "text/plain; charset=UTF-8",
                    (resource + " not found in jar").getBytes(StandardCharsets.UTF_8));
        } else {
            send(ctx, HttpResponseStatus.OK, "text/html; charset=UTF-8", page);
        }
    }

    /**
     * 設備錢包聲明（見 {@link WalletAttestation}）。
     * POST：節點送來 TPM 簽過的聲明，accounting server 驗章後保存；GET：列出（一般節點轉送給 accounting server）。
     */
    private static void wallets(ChannelHandlerContext ctx, FullHttpRequest request, NodeStatusRegistry registry) {
        if (HttpMethod.GET.equals(request.method())) {
            if (registry.isEnabled()) {
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                        WalletAttestation.toJson().toString().getBytes(StandardCharsets.UTF_8));
            } else {
                proxyToAcct(ctx, "GET", "/api/wallets", false);
            }
            return;
        }
        if (!HttpMethod.POST.equals(request.method())) {
            sendError(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, "只接受 GET 或 POST");
            return;
        }
        if (!registry.isEnabled()) {
            sendError(ctx, HttpResponseStatus.MISDIRECTED_REQUEST, "這台不是 accounting server");
            return;
        }
        String err;
        try {
            JSONObject body = new JSONObject(request.content().toString(StandardCharsets.UTF_8));
            err = WalletAttestation.accept(body, remoteIp(ctx), registry.chainService());
        } catch (JSONException e) {
            err = "內容不是 JSON";
        }
        if (err == null) {
            send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                    new JSONObject().put("ok", true).toString().getBytes(StandardCharsets.UTF_8));
        } else {
            sendError(ctx, HttpResponseStatus.BAD_REQUEST, err);
        }
    }

    /**
     * 區塊鏈狀態（見 {@link BesuStatus}）。
     * POST：節點送來本機 Besu 的狀態（只用來顯示）；GET：accounting server 回答，一般節點轉送過去。
     */
    private static void besu(ChannelHandlerContext ctx, FullHttpRequest request, NodeStatusRegistry registry) {
        if (HttpMethod.GET.equals(request.method())) {
            if (registry.isEnabled()) {
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                        BesuStatus.toJson().toString().getBytes(StandardCharsets.UTF_8));
            } else {
                proxyToAcct(ctx, "GET", "/api/besu", false);
            }
            return;
        }
        if (!HttpMethod.POST.equals(request.method())) {
            sendError(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, "只接受 GET 或 POST");
            return;
        }
        if (!registry.isEnabled()) {
            sendError(ctx, HttpResponseStatus.MISDIRECTED_REQUEST, "這台不是 accounting server");
            return;
        }
        String err;
        JSONObject body = null;
        try {
            body = new JSONObject(request.content().toString(StandardCharsets.UTF_8));
            err = BesuStatus.accept(body, remoteIp(ctx));
        } catch (JSONException e) {
            err = "內容不是 JSON";
        }
        if (err == null) {
            // 回覆附上 Besu 節點目錄：其他 Besu 的 enode（見 BesuPeers）
            send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                    new JSONObject().put("ok", true).put("peers", BesuStatus.peerDirectoryFor(body.optString("name")))
                            .toString().getBytes(StandardCharsets.UTF_8));
        } else {
            sendError(ctx, HttpResponseStatus.BAD_REQUEST, err);
        }
    }

    /** 節點互傳共用設定（每台都有）：內容是節點聲明與已簽章的密文，收到的每一筆都會驗證，見 SettingSync */
    private static void settings(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (HttpMethod.GET.equals(request.method())) {
            JSONObject o = SettingSync.current();
            if (o == null) {
                sendError(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "共用設定還沒啟動");
            } else {
                send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8",
                        o.toString().getBytes(StandardCharsets.UTF_8));
            }
        } else if (!HttpMethod.POST.equals(request.method())) {
            sendError(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, "只接受 GET 或 POST");
        } else if (request.content().readableBytes() > SettingSync.MAX_BODY) {
            sendError(ctx, HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE, "內容太大");
        } else if (!SettingSync.receive(request.content().toString(StandardCharsets.UTF_8), () -> send(ctx,
                HttpResponseStatus.OK, "application/json; charset=UTF-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)))) {
            sendError(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "忙碌中，請稍後再送");
        }
    }

    /** DELETE /api/nodes/{name}：從節點表移除一台離線節點 */
    private static void forget(ChannelHandlerContext ctx, String name) {
        NodeStatusRegistry.ForgetResult result = NodeStatusRegistry.get().forget(name);
        HttpResponseStatus status =
                switch (result) {
                    case REMOVED -> HttpResponseStatus.OK;
                    case NOT_FOUND -> HttpResponseStatus.NOT_FOUND;
                    case STILL_ONLINE -> HttpResponseStatus.CONFLICT;
                };
        byte[] body = new JSONObject()
                .put("name", name)
                .put("result", result.name())
                .toString()
                .getBytes(StandardCharsets.UTF_8);
        send(ctx, status, "application/json; charset=UTF-8", body);
    }

    /** 回傳目前 jar 的 md5，並記下呼叫的節點回報的版本 */
    private static void distMd5(ChannelHandlerContext ctx, FullHttpRequest request) {
        String md5 = DistJar.md5();
        QueryStringDecoder query = new QueryStringDecoder(request.uri());
        String node = param(query, "node");
        if (node != null && !node.isBlank()) {
            NodeStatusRegistry.get()
                    .onVersionCheck(node, param(query, "have"), "1".equals(param(query, "running")), remoteIp(ctx));
        }
        if (md5 == null) {
            send(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8",
                    "no jar available\n".getBytes(StandardCharsets.UTF_8));
        } else {
            send(ctx, HttpResponseStatus.OK, "text/plain; charset=UTF-8",
                    (md5 + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** jar 的發版簽章（JSON）；沒有簽章時 404，節點的自動更新程式依設定決定要不要照樣換版 */
    private static void distSig(ChannelHandlerContext ctx) {
        File f = DistJar.sigFile();
        byte[] body = null;
        if (f != null) {
            try {
                body = java.nio.file.Files.readAllBytes(f.toPath());
            } catch (IOException e) {
                logger.atWarn().log("Cannot read {}: {}", f, e.getMessage());
            }
        }
        if (body == null) {
            send(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8",
                    "no signature\n".getBytes(StandardCharsets.UTF_8));
        } else {
            send(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", body);
        }
    }

    /** 用 FileRegion 直接從檔案送出，不把整個 jar 讀進記憶體 */
    private static void distJar(ChannelHandlerContext ctx) {
        File f = DistJar.file();
        if (f == null) {
            send(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8",
                    "no jar available\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        RandomAccessFile raf;
        long length;
        try {
            raf = new RandomAccessFile(f, "r");
            length = raf.length();
        } catch (IOException e) {
            logger.atWarn().log("Cannot open {}: {}", f, e.getMessage());
            send(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, "text/plain; charset=UTF-8",
                    "cannot read jar\n".getBytes(StandardCharsets.UTF_8));
            return;
        }
        HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/java-archive");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        ctx.write(response);
        ctx.write(new DefaultFileRegion(raf.getChannel(), 0, length)); // 傳完後 FileRegion 會關閉檔案
        ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT).addListener(ChannelFutureListener.CLOSE);
    }

    static final String TASK_PATH_PREFIX = "/api/task/";

    record ApiReply(HttpResponseStatus status, JSONObject body) {}

    /**
     * 任務狀態與取消（每台節點都有，看的是這台自己：它在分派的請求、在執行的任務、最近的紀錄）。
     * <ul>
     * <li>GET /api/tasks</li>
     * <li>GET /api/task/&lt;requestId&gt;</li>
     * <li>POST /api/task/&lt;requestId&gt;/cancel：只接受本機（和 8092 送任務一樣），broker 停止等待；
     *     已在執行節點上跑的程式不會被中斷，之後回來的結果會被丟掉</li>
     * </ul>
     */
    static ApiReply taskApi(HttpMethod method, String path, boolean localCaller, TaskTracker tracker) {
        if ("/api/tasks".equals(path)) {
            if (!HttpMethod.GET.equals(method)) {
                return new ApiReply(HttpResponseStatus.METHOD_NOT_ALLOWED, new JSONObject().put("error", "GET only"));
            }
            return new ApiReply(HttpResponseStatus.OK, tracker.toJson().put("node", String.valueOf(HiBAInitial.nodeName)));
        }
        String rest = path.substring(TASK_PATH_PREFIX.length());
        boolean cancel = rest.endsWith("/cancel");
        String id = URLDecoder.decode(cancel ? rest.substring(0, rest.length() - "/cancel".length()) : rest,
                StandardCharsets.UTF_8);
        if (id.isBlank() || id.contains("/")) {
            return new ApiReply(HttpResponseStatus.NOT_FOUND, new JSONObject().put("error", "Unknown path"));
        }
        if (!cancel) {
            if (!HttpMethod.GET.equals(method)) {
                return new ApiReply(HttpResponseStatus.METHOD_NOT_ALLOWED, new JSONObject().put("error", "GET only"));
            }
            JSONObject found = tracker.find(id);
            return found == null
                    ? new ApiReply(HttpResponseStatus.NOT_FOUND,
                            new JSONObject().put("error", "Unknown request on this node").put("requestId", id))
                    : new ApiReply(HttpResponseStatus.OK, found);
        }
        if (!HttpMethod.POST.equals(method)) {
            return new ApiReply(HttpResponseStatus.METHOD_NOT_ALLOWED, new JSONObject().put("error", "POST only"));
        }
        if (!localCaller) {
            return new ApiReply(HttpResponseStatus.FORBIDDEN,
                    new JSONObject().put("error", "Cancel is only accepted from this machine (localhost)"));
        }
        TaskTracker.CancelResult r = tracker.requestCancel(id);
        if (r == TaskTracker.CancelResult.UNKNOWN) {
            return new ApiReply(HttpResponseStatus.NOT_FOUND,
                    new JSONObject().put("error", "Not running or queued on this node").put("requestId", id));
        }
        logger.atWarn().log("Task cancel requested: {} ({})", id, r.name().toLowerCase());
        return new ApiReply(HttpResponseStatus.ACCEPTED,
                new JSONObject().put("requestId", id).put("cancel", r.name().toLowerCase()));
    }

    private static void handleTasks(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
        boolean local = ctx.channel().remoteAddress() instanceof InetSocketAddress a
                && a.getAddress() != null
                && a.getAddress().isLoopbackAddress();
        ApiReply reply = taskApi(request.method(), path, local, TaskTracker.get());
        send(ctx, reply.status(), "application/json; charset=UTF-8",
                reply.body().toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 治理 API 會連鏈、送交易（等收據），不能在 Netty event loop 上做；單一執行緒也讓這台的交易依序送出 */
    private static final ExecutorService GOV_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gov-api");
        t.setDaemon(true);
        return t;
    });

    private static void handleGov(ChannelHandlerContext ctx, FullHttpRequest request, String path) {
        GovernanceClient gov = GovernanceClient.get();
        if (gov == null) {
            send(ctx, HttpResponseStatus.SERVICE_UNAVAILABLE, "application/json; charset=UTF-8",
                    new JSONObject().put("error", "Blockchain not connected").toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        boolean local = ctx.channel().remoteAddress() instanceof InetSocketAddress a
                && a.getAddress() != null
                && a.getAddress().isLoopbackAddress();
        String method = request.method().name();
        if (local && !"GET".equals(method)
                && !browserSafe(request.headers().get(GOV_HEADER), request.headers().get(HttpHeaderNames.HOST))) {
            send(ctx, HttpResponseStatus.FORBIDDEN, "application/json; charset=UTF-8",
                    new JSONObject().put("error", "Proposals and votes need the " + GOV_HEADER
                            + " header and a localhost Host (use hiba_ctl.sh gov or the /gov page)")
                            .toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        String body = request.content().toString(StandardCharsets.UTF_8); // request 在回傳後就會被釋放，先讀出來
        GOV_EXECUTOR.execute(() -> {
            GovernanceClient.Reply r;
            try {
                r = gov.api(method, path, body, local);
            } catch (RuntimeException e) {
                r = new GovernanceClient.Reply(500, new JSONObject().put("error", String.valueOf(e.getMessage())));
            }
            send(ctx, HttpResponseStatus.valueOf(r.status()), "application/json; charset=UTF-8",
                    r.body().toString(2).getBytes(StandardCharsets.UTF_8));
        });
    }

    /**
     * 本機來的提案／投票是不是真的由這台的使用者送出：要有 {@link #GOV_HEADER}（擋跨網站表單與 fetch），
     * Host 要是 localhost／127.0.0.1／[::1]（擋 DNS rebinding：惡意網域解析到 127.0.0.1 時 Host 是那個網域）。
     */
    static boolean browserSafe(String govHeader, String host) {
        if (govHeader == null || govHeader.isBlank() || host == null) {
            return false;
        }
        // 主機名稱後面只能接 :埠
        String h = host.trim().toLowerCase().replaceFirst(":[0-9]{1,5}$", "");
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]");
    }

    private static String param(QueryStringDecoder query, String name) {
        List<String> values = query.parameters().get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String remoteIp(ChannelHandlerContext ctx) {
        return ctx.channel().remoteAddress() instanceof InetSocketAddress address
                ? address.getAddress().getHostAddress()
                : null;
    }

    private static byte[] loadResource(String resource) {
        try (InputStream in = NodeStatusHttp.class.getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            logger.atWarn().setCause(e).log("Failed to read {}", resource);
            return null;
        }
    }

    private static void send(ChannelHandlerContext ctx, HttpResponseStatus status, String contentType, byte[] body) {
        FullHttpResponse response =
                new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }
}
