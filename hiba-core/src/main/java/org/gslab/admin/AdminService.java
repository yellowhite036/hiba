package org.gslab.admin;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import lombok.extern.slf4j.Slf4j;
import org.gslab.SdnNetwork;
import org.gslab.mService.multicast.MulticastController;
import org.gslab.message_hiba.AdminRequest;
import org.gslab.message_hiba.AdminResponse;
import org.gslab.sdns.HiBAInitial;
import org.gslab.security.ChannelTls;
import org.gslab.security.FileTransferAuth;
import org.gslab.security.PeerPins;
import org.gslab.status.DistJar;
import org.gslab.tpm.TPMService;
import org.json.JSONObject;

/**
 * HiBA 管理服務（第一版，見 docs/ADMIN_SERVICE.md）。
 *
 * <p>操作者在自己的節點（本機 {@code POST /admin}）用 TPM 簽一個 {@link AdminCommand}，沿著 HiBA 既有的
 * broker／client 連線轉送到所有節點（做法同 M1 的 SignRelay）：NAT 後面、SSH 連不到的節點也送得到。
 * 目標節點自己驗證：操作者在 env.json {@code Management.operators} 裡、簽章對得上鏈上公鑰、指令是給自己的、
 * 沒過期、沒用過。轉送的節點不需要被信任：它改不了指令，最多只能不轉送。
 *
 * <p>只開放固定的操作，不提供任意 shell 指令：
 * <ul>
 * <li>{@code status}：名稱、EK、jar 版本、角色、上層、下層、執行時間</li>
 * <li>{@code log}：hiba.log 裡符合 {@code grep}（正規表示式）的最後 {@code lines} 行</li>
 * <li>{@code getfile}：在目標節點本機送一次 getFile（{@code fileName}）</li>
 * <li>{@code restart}：結束 HiBA，由 systemd（Restart=always）重新啟動</li>
 * </ul>
 * {@code status}、{@code log} 可以送給所有節點（target {@code *}）；其他操作只能指定一台。
 */
@Slf4j
public final class AdminService {

    static final long MAX_TTL_MS = 10 * 60_000L;
    static final long MAX_SKEW_MS = 5 * 60_000L;
    static final int MAX_OUTPUT_CHARS = 16 * 1024;
    static final int MAX_LOG_LINES = 200;
    static final int MAX_PATTERN_CHARS = 200;
    static final long RESTART_DELAY_MS = 3000;

    /** 每往下一跳，等待時間扣掉這麼多，讓下層先回覆 */
    static final long HOP_MARGIN_MS = 500;
    /** 剩下的時間少於這個就不再往下轉送 */
    static final long MIN_FORWARD_MS = 300;
    /** 轉送節點回覆上層前保留的時間 */
    static final long REPLY_MARGIN_MS = 100;

    static final Set<String> OPERATIONS = Set.of("status", "log", "getfile", "restart");
    static final Set<String> BROADCAST_OPERATIONS = Set.of("status", "log");
    static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    static final Pattern TARGET = Pattern.compile("\\*|[0-9A-Fa-f]{16,128}");

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private static final AdminService INSTANCE = new AdminService();

    // 測試可替換
    static volatile Supplier<TPMService> tpm = () -> HiBAInitial.tpmService;
    static volatile Function<String, Optional<PublicKey>> keyLookup = ChannelTls::publicKeyOf;
    static volatile Runnable exitAction = () -> System.exit(0);
    static volatile Path logFile = Path.of("./logs/hiba.log");

    private volatile SdnNetwork network;
    private volatile String selfEk;
    /** commandId → (送出的連線 → 等待的回覆) */
    private final Map<String, Map<Channel, CompletableFuture<AdminResponse>>> pending = new ConcurrentHashMap<>();
    /** 處理過的 commandId → 何時可以忘掉（同一個指令只處理一次：去重＋防重放） */
    private final Map<String, Long> seen = new ConcurrentHashMap<>();

    private final ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "admin-relay");
        t.setDaemon(true);
        return t;
    });

    /** 收集到的結果：每台一個 JSON（{@link #result}），以及沒有回覆的相鄰節點 */
    public record Collected(String commandId, List<String> results, List<String> notes) {}

    private AdminService() {}

    public static AdminService get() {
        return INSTANCE;
    }

    /** 背景執行緒（HTTP 下指令、轉送） */
    java.util.concurrent.Executor executor() {
        return pool;
    }

    /** App 建立時設定（取得相鄰連線用） */
    public void setNetwork(SdnNetwork network) {
        this.network = network;
    }

    // =====================================================================
    // 操作者
    // =====================================================================

    /**
     * 簽好指令、送出，收集結果（會阻塞到收齊或 waitMs 用完）。
     *
     * @param target 目標節點 EK（至少前 16 字）或 {@code *}
     */
    public Collected issue(String target, String op, Map<String, String> args, long waitMs) throws Exception {
        if (target == null || !TARGET.matcher(target).matches()) {
            throw new IllegalArgumentException("target must be * or an EK (at least 16 hex characters)");
        }
        if (!OPERATIONS.contains(op)) {
            throw new IllegalArgumentException("unknown operation " + op + " (allowed: " + OPERATIONS + ")");
        }
        if ("*".equals(target) && !BROADCAST_OPERATIONS.contains(op)) {
            throw new IllegalArgumentException("operation " + op + " needs a single target node");
        }
        TPMService t = tpm.get();
        if (t == null) {
            throw new IllegalStateException("this node has no TPM, it cannot sign management commands");
        }
        long now = System.currentTimeMillis();
        long ttl = Math.min(MAX_TTL_MS, waitMs + 60_000);
        AdminCommand cmd = new AdminCommand(
                UUID.randomUUID().toString(), t.getEKFingerprint(), target.toUpperCase(), op, args, now, now + ttl, null);
        cmd = cmd.withSignature(Base64.getEncoder().encodeToString(t.sign(cmd.payload())));
        log.info("[Admin] Issued {} {} {} to {}", shortId(cmd.commandId), op, cmd.args, shortTarget(cmd.target));
        return gather(cmd.toJson(), waitMs, null);
    }

    // =====================================================================
    // 轉送與執行（每個節點）
    // =====================================================================

    Collected gather(String commandJson, long budgetMs, Channel from) {
        long start = System.currentTimeMillis();
        List<String> results = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        AdminCommand cmd;
        try {
            cmd = AdminCommand.fromJson(commandJson);
        } catch (Exception e) {
            notes.add(HiBAInitial.nodeName + ": bad command (" + e.getMessage() + ")");
            return new Collected("", results, notes);
        }
        purgeSeen(start);
        long forgetAt = Math.max(cmd.expiresAt, start) + 60_000;
        if (cmd.commandId.isEmpty() || seen.putIfAbsent(cmd.commandId, forgetAt) != null) {
            return new Collected(cmd.commandId, results, notes); // 已經處理過（經由另一條路徑又收到、或重放）
        }

        String self = selfEk();
        boolean forMe = cmd.isBroadcast() || (self != null && PeerPins.matches(cmd.target, self));
        if (forMe) {
            results.add(executeLocally(cmd, self, budgetMs - (System.currentTimeMillis() - start)));
        }
        if (forMe && !cmd.isBroadcast()) {
            return new Collected(cmd.commandId, results, notes); // 指定的那台就是自己，不必再轉送
        }

        long childBudget = budgetMs - (System.currentTimeMillis() - start) - HOP_MARGIN_MS;
        SdnNetwork net = network;
        if (net == null || childBudget < MIN_FORWARD_MS) {
            return new Collected(cmd.commandId, results, notes);
        }
        Map<Channel, CompletableFuture<AdminResponse>> waits = new LinkedHashMap<>();
        List<Channel> neighbors = new ArrayList<>(net.getClients().keySet());
        neighbors.add(net.getBrokerChannel());
        for (Channel ch : neighbors) {
            if (ch != null && ch != from && ch.isActive() && !waits.containsKey(ch)) {
                waits.put(ch, new CompletableFuture<>());
            }
        }
        if (waits.isEmpty()) {
            return new Collected(cmd.commandId, results, notes);
        }

        pending.put(cmd.commandId, new ConcurrentHashMap<>(waits));
        try {
            AdminRequest req = new AdminRequest(commandJson, childBudget);
            for (Channel ch : waits.keySet()) {
                ch.writeAndFlush(req);
            }
            long waitMs = budgetMs - (System.currentTimeMillis() - start) - (from == null ? 0 : REPLY_MARGIN_MS);
            if (waitMs > 0) {
                try {
                    CompletableFuture.allOf(waits.values().toArray(new CompletableFuture[0]))
                            .get(waitMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    // 沒回的列在 notes
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.debug("[Admin] Relay {} wait failed: {}", shortId(cmd.commandId), e.getMessage());
        } finally {
            pending.remove(cmd.commandId);
        }

        for (Map.Entry<Channel, CompletableFuture<AdminResponse>> e : waits.entrySet()) {
            AdminResponse resp = e.getValue().getNow(null);
            if (resp == null) {
                notes.add(peerName(net, e.getKey()) + ": no response");
                continue;
            }
            results.addAll(resp.getResults());
            notes.addAll(resp.getNotes());
        }
        return new Collected(cmd.commandId, results, notes);
    }

    /** 驗證後執行；回傳這台的結果 JSON */
    String executeLocally(AdminCommand cmd, String self, long budgetMs) {
        String reason = verify(cmd, self, System.currentTimeMillis());
        if (reason != null) {
            log.warn("[Admin] Rejected {} {} from operator {}: {}",
                    shortId(cmd.commandId), cmd.op, FileTransferAuth.shortId(cmd.operatorEk), reason);
            return result(cmd, self, false, null, reason);
        }
        log.info("[Admin] Executing {} {} {} for operator {}",
                shortId(cmd.commandId), cmd.op, "log".equals(cmd.op) ? "" : cmd.args, FileTransferAuth.shortId(cmd.operatorEk));
        try {
            return switch (cmd.op) {
                case "status" -> result(cmd, self, true, status(), null);
                case "log" -> result(cmd, self, true, logLines(cmd.arg("grep", ""), cmd.arg("lines", "20")), null);
                case "getfile" -> getFile(cmd, self, budgetMs);
                case "restart" -> restart(cmd, self);
                default -> result(cmd, self, false, null, "unknown operation " + cmd.op);
            };
        } catch (IllegalArgumentException e) {
            return result(cmd, self, false, null, e.getMessage());
        } catch (Exception e) {
            log.warn("[Admin] {} failed: {}", cmd.op, e.toString());
            return result(cmd, self, false, null, cmd.op + " failed: " + e.getMessage());
        }
    }

    /** @return null 表示可以執行，否則為原因 */
    static String verify(AdminCommand cmd, String self, long now) {
        AdminConfig cfg = AdminConfig.get();
        if (cfg.operators.isEmpty()) {
            return "management service is not enabled on this node (env.json Management.operators is empty)";
        }
        if (!OPERATIONS.contains(cmd.op)) {
            return "unknown operation " + cmd.op;
        }
        if (cmd.isBroadcast()) {
            if (!BROADCAST_OPERATIONS.contains(cmd.op)) {
                return "operation " + cmd.op + " needs a single target node";
            }
        } else if (self == null || !PeerPins.matches(cmd.target, self)) {
            return "command is for EK " + FileTransferAuth.shortId(cmd.target) + ", not this node";
        }
        if (!cfg.isOperator(cmd.operatorEk)) {
            return "EK " + FileTransferAuth.shortId(cmd.operatorEk) + " is not an operator on this node";
        }
        if (cmd.expiresAt < now) {
            return "command expired";
        }
        if (cmd.issuedAt > now + MAX_SKEW_MS) {
            return "command issued in the future (clock skew?)";
        }
        if (cmd.expiresAt - cmd.issuedAt > MAX_TTL_MS) {
            return "command validity is longer than " + MAX_TTL_MS / 60_000 + " minutes";
        }
        if ("restart".equals(cmd.op) && !cfg.allowRestart) {
            return "restart is disabled on this node (env.json Management.allowRestart)";
        }
        Optional<PublicKey> pk;
        try {
            pk = keyLookup.apply(cmd.operatorEk);
        } catch (RuntimeException e) {
            pk = Optional.empty();
        }
        if (pk == null || pk.isEmpty()) {
            return "operator EK " + FileTransferAuth.shortId(cmd.operatorEk) + " is not registered or is revoked";
        }
        try {
            Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
            s.initVerify(pk.get());
            s.update(cmd.payload());
            if (!s.verify(Base64.getDecoder().decode(cmd.signature))) {
                return "operator signature is invalid";
            }
        } catch (Exception e) {
            return "operator signature is invalid: " + e.getMessage();
        }
        return null;
    }

    // =====================================================================
    // 操作
    // =====================================================================

    String status() {
        SdnNetwork net = network;
        StringBuilder sb = new StringBuilder();
        String md5 = DistJar.md5();
        sb.append("jar=").append(md5 == null ? "?" : md5.substring(0, 8));
        sb.append(" mode=").append(MulticastController.getMode());
        Channel upper = net == null ? null : net.getBrokerChannel();
        sb.append(" upper=").append(upper == null ? "-" : addr(upper));
        List<String> lowers = new ArrayList<>();
        if (net != null) {
            net.getClients().values().forEach(e -> lowers.add(e.getKey()));
        }
        sb.append(" lowers=").append(lowers);
        long up = ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        sb.append(" uptime=").append(up / 3600).append('h').append(up % 3600 / 60).append('m');
        sb.append(" channelTls=").append(ChannelTls.mode().name().toLowerCase());
        return sb.toString();
    }

    /** hiba.log 裡符合 grep 的最後幾行（時間＋訊息） */
    static String logLines(String grep, String linesArg) {
        if (grep.length() > MAX_PATTERN_CHARS) {
            throw new IllegalArgumentException("grep pattern is longer than " + MAX_PATTERN_CHARS + " characters");
        }
        int lines;
        try {
            lines = Math.max(1, Math.min(MAX_LOG_LINES, Integer.parseInt(linesArg.trim())));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("lines must be a number");
        }
        Pattern p;
        try {
            p = Pattern.compile(grep);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("bad grep pattern: " + e.getDescription());
        }
        Deque<String> last = new ArrayDeque<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(Files.newInputStream(logFile), UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.contains("[Admin] Executing") || !p.matcher(line).find()) {
                    continue; // 不要把這次查詢自己的紀錄也列進去
                }
                last.addLast(line);
                if (last.size() > lines) {
                    last.removeFirst();
                }
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("cannot read " + logFile + ": " + e.getMessage());
        }
        StringBuilder sb = new StringBuilder();
        for (String l : last) {
            sb.append(formatLogLine(l)).append('\n');
        }
        return sb.toString();
    }

    static String formatLogLine(String line) {
        try {
            JSONObject o = new JSONObject(line);
            JSONObject instant = o.optJSONObject("instant");
            String t = instant == null ? "" : TIME.format(Instant.ofEpochSecond(instant.optLong("epochSecond")));
            return t + " " + o.optString("level", "") + " " + o.optString("message", "");
        } catch (Exception e) {
            return line.length() > 300 ? line.substring(0, 300) + "…" : line;
        }
    }

    private String getFile(AdminCommand cmd, String self, long budgetMs) throws Exception {
        String name = cmd.arg("fileName", "");
        if (!FILE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("fileName must be 1-128 characters of letters, digits, . _ -");
        }
        long timeout = Math.max(5_000, Math.min(90_000, budgetMs - 1_000));
        JSONObject body = new JSONObject().put("serviceName", "getFile").put("requestName", "getFile").put("fileName", name);
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + HiBAInitial.HTTP_REQUEST_PORT + "/"))
                .timeout(Duration.ofMillis(timeout))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> resp = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()
                .send(req, HttpResponse.BodyHandlers.ofString());
        String text = resp.body();
        boolean ok = false;
        try {
            JSONObject r = new JSONObject(text);
            JSONObject data = r.optJSONObject("data");
            ok = r.optBoolean("success") && (data == null || data.optInt("successCount", 1) > 0);
        } catch (Exception ignored) {
            // 不是 JSON：照原文回傳
        }
        return result(cmd, self, ok, text, ok ? null : "getFile did not succeed (see output)");
    }

    private String restart(AdminCommand cmd, String self) {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(RESTART_DELAY_MS); // 先讓結果送回操作者
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            log.warn("[Admin] Restarting HiBA as requested by operator {}", FileTransferAuth.shortId(cmd.operatorEk));
            exitAction.run();
        }, "admin-restart");
        t.start();
        return result(cmd, self, true, "restarting in " + RESTART_DELAY_MS / 1000 + " s", null);
    }

    // =====================================================================

    static String result(AdminCommand cmd, String self, boolean ok, String output, String error) {
        JSONObject o = new JSONObject();
        o.put("node", String.valueOf(HiBAInitial.nodeName));
        o.put("ek", FileTransferAuth.shortId(self));
        o.put("op", cmd.op);
        o.put("ok", ok);
        if (output != null) {
            o.put("output", output.length() > MAX_OUTPUT_CHARS ? output.substring(0, MAX_OUTPUT_CHARS) + "…" : output);
        }
        if (error != null) {
            o.put("error", error);
        }
        return o.toString();
    }

    String selfEk() {
        String s = selfEk;
        if (s == null) {
            try {
                TPMService t = tpm.get();
                s = t == null ? null : t.getEKFingerprint();
                selfEk = s;
            } catch (Exception e) {
                log.debug("[Admin] Cannot read own EK: {}", e.getMessage());
            }
        }
        return s;
    }

    /** 測試用 */
    void reset() {
        seen.clear();
        pending.clear();
        selfEk = null;
        network = null;
    }

    private void purgeSeen(long now) {
        if (seen.size() > 1000) {
            seen.values().removeIf(exp -> exp < now);
        }
    }

    private static String peerName(SdnNetwork net, Channel ch) {
        Map.Entry<String, String> client = net.getClients().get(ch);
        if (client != null && client.getKey() != null) {
            return client.getKey();
        }
        if (ch == net.getBrokerChannel()) {
            return "upper broker";
        }
        return addr(ch);
    }

    private static String addr(Channel ch) {
        return ch.remoteAddress() instanceof InetSocketAddress a ? a.getAddress().getHostAddress() : "peer";
    }

    static String shortId(String id) {
        return id == null || id.length() < 8 ? id : id.substring(0, 8);
    }

    private static String shortTarget(String target) {
        return "*".equals(target) ? "all nodes" : "EK " + FileTransferAuth.shortId(target);
    }

    // =====================================================================
    // Netty handlers（加在 broker 端與 client 端的 pipeline）
    // =====================================================================

    /** 收到相鄰節點轉來的指令：在背景執行緒驗證、執行與轉送，完成後回覆來源 */
    public static final class RequestHandler extends SimpleChannelInboundHandler<AdminRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, AdminRequest msg) {
            Channel from = ctx.channel();
            INSTANCE.pool.execute(() -> {
                Collected c;
                try {
                    c = INSTANCE.gather(msg.getCommandJson(), msg.getBudgetMs(), from);
                } catch (Exception e) {
                    log.warn("[Admin] Relay failed: {}", e.toString());
                    c = new Collected("", List.of(), List.of(HiBAInitial.nodeName + ": relay error"));
                }
                if (from.isActive() && !c.commandId().isEmpty()) {
                    from.writeAndFlush(new AdminResponse(c.commandId(), c.results(), c.notes()));
                }
            });
        }
    }

    /** 收到相鄰節點的回覆：交給等待中的 gather */
    public static final class ResponseHandler extends SimpleChannelInboundHandler<AdminResponse> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, AdminResponse msg) {
            Map<Channel, CompletableFuture<AdminResponse>> waits = INSTANCE.pending.get(msg.getCommandId());
            CompletableFuture<AdminResponse> f = waits == null ? null : waits.get(ctx.channel());
            if (f != null) {
                f.complete(msg);
            }
        }
    }
}
