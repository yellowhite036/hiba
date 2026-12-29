package org.gslab.asklog;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.gslab.datasource.GetDataRequest;
import org.gslab.util.PrivateFile;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 問 AI 的鏈上紀錄（合約 AskLog）。問題、回答、讀過的檔案各自加上隨機值算雜湊，只有雜湊上鏈；
 * 隨機值存在這台的 {@value #FILE_NAME}，原文由 AI 問答服務保存。兩者都在才能對照，所以從鏈上猜不出短問題。
 * <ul>
 * <li>發問的節點（kind 0）：送出 {@code ai…/ask} 任務有結果時記錄，沒送到、被拒絕也記，見 {@link #askFinished}。</li>
 * <li>回答的節點（kind 1）：AI 問答服務答完後呼叫本機的 {@code POST /ask-log}。</li>
 * </ul>
 * 先存在本機再由背景逐筆寫鏈，鏈停住時排隊，不影響問 AI；一次只送一筆，沒確定之前不重送。
 */
public final class AskLog {

    private static final Logger log = LoggerFactory.getLogger(AskLog.class);
    /** deploy/besu/deploy_ask_log.sh 部署；空字串＝還沒啟用。env.json 的 AskLog.contract 可以覆寫 */
    static final String DEFAULT_CONTRACT = "0x7B1aD324bC5EB97C0491764AEbf89d1C0cfE030B";
    static final String FILE_NAME = "ask_log.db";
    public static final int MAX_BODY = 512 * 1024;
    private static final int MAX_QUEUE = 10_000;
    static final int ASKED = 0;
    static final int ANSWERED = 1;

    /** 寫鏈與讀鏈（測試時換成假的） */
    interface Chain {
        /** @return 0 沒有、1 相同、2 不同 */
        int check(Entry e) throws Exception;

        /** 送出交易，不等待；合約拒絕時丟出 {@link Refused} */
        String send(Entry e) throws Exception;

        /** @return 區塊編號；還沒進區塊 0；節點不認得這筆交易或執行失敗 -1 */
        long blockOf(String tx) throws Exception;
    }

    /** 合約拒絕（例如錢包沒綁定）：之後再試 */
    static final class Refused extends Exception {
        Refused(String m) {
            super(m);
        }
    }

    record Entry(int kind, String id, String peer, int outcome, long at, String question, String answer, String context) {}

    private static volatile AskLog instance;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Connection db;
    private final Chain chain;
    private long retryAt = 0;
    private String lastError = "";

    AskLog(Path file, Chain chain) throws Exception {
        if (!Files.exists(file)) {
            PrivateFile.create(file, ""); // 裡面有隨機值，只有自己能讀
        }
        this.chain = chain;
        db = DriverManager.getConnection("jdbc:sqlite:" + file);
        try (Statement s = db.createStatement()) {
            s.execute("create table if not exists records (seq integer primary key autoincrement, kind integer, id text, peer text,"
                    + " outcome integer, at integer, salt text, question text, answer text, context text,"
                    + " tx text, block integer, unique(kind, id))");
        }
    }

    /** 合約位址；沒有設定或格式不對時是空字串 */
    public static String address(JSONObject env) {
        JSONObject c = env.optJSONObject("AskLog");
        String a = c == null ? DEFAULT_CONTRACT : c.optString("contract", DEFAULT_CONTRACT);
        return a.matches("0x[0-9a-fA-F]{40}") ? a : "";
    }

    /** App 啟動時呼叫 */
    public static synchronized void start() {
        if (instance != null) {
            return;
        }
        try {
            JSONObject env = new JSONObject(Files.readString(Path.of("env.json")));
            String address = address(env);
            JSONObject bc = env.optJSONObject("Blockchain");
            if (address.isEmpty() || bc == null || bc.optString("rpcURL").isBlank()) {
                log.info("[AskLog] No contract configured, AI questions are not recorded on chain");
                return;
            }
            instance = new AskLog(Path.of(FILE_NAME), new AskLogChain(bc.getString("rpcURL"), address, Path.of(".")));
            ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ask-log");
                t.setDaemon(true);
                return t;
            });
            ex.scheduleWithFixedDelay(instance::sendNext, 20, 3, TimeUnit.SECONDS);
            log.info("[AskLog] Recording AI questions on contract {}", address);
        } catch (Exception e) {
            log.warn("[AskLog] Not started: {}", e.toString());
        }
    }

    // ============ 記錄 ============

    /** 存進本機等待上鏈；同一筆（kind＋id）只存第一次。@return 有沒有新增 */
    synchronized boolean add(int kind, String id, String peer, int outcome, long at, String question, String answer,
            String context) throws SQLException {
        if (!id.matches("[0-9a-zA-Z-]{1,64}")) {
            throw new IllegalArgumentException("invalid id");
        }
        try (Statement s = db.createStatement();
                ResultSet r = s.executeQuery("select count(*) from records where block is null")) {
            if (r.getInt(1) >= MAX_QUEUE) {
                throw new IllegalStateException("too many records are waiting for the chain");
            }
        }
        byte[] salt = new byte[32];
        RANDOM.nextBytes(salt);
        try (PreparedStatement p = db.prepareStatement("insert or ignore into records"
                + " (kind, id, peer, outcome, at, salt, question, answer, context) values (?,?,?,?,?,?,?,?,?)")) {
            p.setInt(1, kind);
            p.setString(2, id);
            p.setString(3, shorten(peer));
            p.setInt(4, outcome);
            p.setLong(5, at);
            p.setString(6, HexFormat.of().formatHex(salt));
            p.setString(7, hash(salt, "question", question));
            p.setString(8, hash(salt, "answer", answer));
            p.setString(9, hash(salt, "context", context));
            return p.executeUpdate() == 1;
        }
    }

    /** 合約限制 64 bytes */
    private static String shorten(String peer) {
        String s = peer == null ? "" : peer.replaceAll("\\p{Cntrl}", "");
        while (s.getBytes(StandardCharsets.UTF_8).length > 64) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    static String hash(byte[] salt, String label, String text) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            mac.update((label + "\n").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Entry entry(ResultSet r) throws SQLException {
        return new Entry(r.getInt("kind"), r.getString("id"), r.getString("peer"), r.getInt("outcome"), r.getLong("at"),
                r.getString("question"), r.getString("answer"), r.getString("context"));
    }

    /** 處理最舊的一筆：沒送過就送；送過就看進區塊了沒 */
    void sendNext() {
        if (System.currentTimeMillis() < retryAt) {
            return;
        }
        Entry e = null;
        try {
            long seq;
            String tx;
            synchronized (this) {
                try (Statement s = db.createStatement();
                        ResultSet r = s.executeQuery("select * from records where block is null order by seq limit 1")) {
                    if (!r.next()) {
                        return;
                    }
                    e = entry(r);
                    seq = r.getLong("seq");
                    tx = r.getString("tx");
                }
            }
            if (tx != null) {
                long block = chain.blockOf(tx);
                if (block == 0) {
                    return; // 還在等出塊，不重送
                }
                if (block > 0) {
                    update(seq, tx, block);
                    log.info("[AskLog] Recorded {} {} in block {}", e.kind() == ASKED ? "question" : "answer", e.id(), block);
                    lastError = "";
                    return;
                }
                update(seq, null, null); // 交易不見了或失敗：下一次重新檢查再送
                retryAt = System.currentTimeMillis() + 15_000;
                return;
            }
            int have = chain.check(e);
            if (have != 0) { // 之前送的其實有寫進去，只是沒記到
                update(seq, null, -1L);
                if (have == 2) {
                    log.warn("[AskLog] {} is already on chain with different content", e.id());
                }
                return;
            }
            update(seq, chain.send(e), null);
        } catch (Exception ex) {
            retryAt = System.currentTimeMillis() + (ex instanceof Refused ? 300_000 : 30_000);
            String m = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            if (!m.equals(lastError)) { // 同樣的原因只記一次
                lastError = m;
                log.warn("[AskLog] Cannot record {} yet, will retry: {}", e == null ? "" : e.id(), m);
            }
        }
    }

    private synchronized void update(long seq, String tx, Long block) throws SQLException {
        try (PreparedStatement p = db.prepareStatement("update records set tx=?, block=? where seq=?")) {
            p.setString(1, tx);
            p.setObject(2, block);
            p.setLong(3, seq);
            p.executeUpdate();
        }
    }

    // ============ 對照 ============

    /**
     * 用現在的原文和鏈上比對。
     *
     * @return state：none（沒有紀錄）、queued（等待上鏈）、ok（相符）、changed（原文和紀錄不同）、error（讀不到鏈）；block
     */
    JSONObject verify(int kind, String id, String question, String answer, String context) throws SQLException {
        Entry e;
        byte[] salt;
        long block;
        synchronized (this) {
            try (PreparedStatement p = db.prepareStatement("select * from records where kind=? and id=?")) {
                p.setInt(1, kind);
                p.setString(2, id);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) {
                        return new JSONObject().put("state", "none");
                    }
                    e = entry(r);
                    salt = HexFormat.of().parseHex(r.getString("salt"));
                    block = r.getLong("block"); // null → 0
                }
            }
        }
        if (block == 0) {
            JSONObject o = new JSONObject().put("state", "queued");
            return lastError.isEmpty() ? o : o.put("reason", lastError);
        }
        Entry now = new Entry(kind, id, e.peer(), e.outcome(), e.at(), hash(salt, "question", question),
                answer == null ? e.answer() : hash(salt, "answer", answer),
                context == null ? e.context() : hash(salt, "context", context));
        try {
            int c = chain.check(now);
            JSONObject o = new JSONObject().put("state", c == 1 ? "ok" : c == 2 ? "changed" : "none");
            return block > 0 ? o.put("block", block) : o;
        } catch (Exception ex) {
            return new JSONObject().put("state", "error");
        }
    }

    // ============ 本機 HTTP 與發問端 ============

    /** POST /ask-log（呼叫端已確認是本機）：{"record": {...}} 或 {"check": [{...}]} */
    public static JSONObject http(String body) throws SQLException {
        AskLog a = instance;
        if (a == null) {
            return new JSONObject().put("state", "off");
        }
        return a.handle(new JSONObject(body));
    }

    JSONObject handle(JSONObject in) throws SQLException {
        JSONObject rec = in.optJSONObject("record");
        if (rec != null) {
            int outcome = rec.getInt("outcome");
            if (outcome < 0 || outcome > 2) {
                throw new IllegalArgumentException("invalid outcome");
            }
            boolean added = add(ANSWERED, rec.getString("id"), rec.optString("peer"), outcome, rec.getLong("at"),
                    rec.getString("question"), rec.optString("answer"), rec.optString("context"));
            return new JSONObject().put("state", "queued").put("added", added);
        }
        JSONObject out = new JSONObject();
        JSONArray list = in.getJSONArray("check");
        for (int i = 0; i < Math.min(list.length(), 30); i++) {
            JSONObject c = list.getJSONObject(i);
            out.put(c.getString("id"), verify(c.optInt("kind", ANSWERED), c.getString("id"), c.getString("question"),
                    c.has("answer") ? c.getString("answer") : null, c.has("context") ? c.getString("context") : null));
        }
        return new JSONObject().put("state", "on").put("records", out);
    }

    /** 這台送出的 ai…/ask 任務有結果了。response 是回給呼叫者的 JSON。不丟例外，不影響回覆 */
    public static void askFinished(Map<String, Object> request, JSONObject response) {
        AskLog a = instance;
        if (a == null) {
            return;
        }
        try {
            a.asked(request, response, System.currentTimeMillis());
        } catch (Exception e) {
            log.warn("[AskLog] Cannot store the question: {}", e.toString());
        }
    }

    void asked(Map<String, Object> request, JSONObject response, long now) throws SQLException {
        String source = String.valueOf(request.get("source"));
        if (!"ask".equals(request.get("query")) || !source.matches("ai[0-9]{1,3}")) {
            return;
        }
        String question = String.valueOf(GetDataRequest.params(request.get("params")).get("q"));
        JSONObject data = response.optJSONObject("data");
        JSONObject json = data == null ? null : data.optJSONObject("json");
        String id = json == null || !response.optBoolean("success") ? "" : json.optString("id");
        boolean sent = id.matches("[0-9a-f]{16}");
        String peer = sent && data.optString("node").length() > 0 ? data.optString("node") : source;
        add(ASKED, sent ? id : "r-" + request.get("requestId"), peer, sent ? 0 : 2, now, question, "", "");
    }

}
