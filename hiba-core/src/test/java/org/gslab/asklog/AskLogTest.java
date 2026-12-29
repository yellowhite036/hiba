package org.gslab.asklog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AskLogTest {

    @TempDir
    Path dir;

    /** 假的鏈：可以停住、可以拒絕、可以讓交易不見 */
    private static class FakeChain implements AskLog.Chain {
        final Map<String, AskLog.Entry> stored = new HashMap<>();
        final Map<String, AskLog.Entry> pending = new HashMap<>();
        int sent = 0;
        boolean halted = false;
        String refuse = null;

        @Override
        public int check(AskLog.Entry e) {
            AskLog.Entry have = stored.get(e.kind() + e.id());
            return have == null ? 0 : have.equals(e) ? 1 : 2;
        }

        @Override
        public String send(AskLog.Entry e) throws Exception {
            if (refuse != null) {
                throw new AskLog.Refused(refuse);
            }
            String tx = "tx" + ++sent;
            pending.put(tx, e);
            return tx;
        }

        @Override
        public long blockOf(String tx) {
            AskLog.Entry e = pending.get(tx);
            if (e == null) {
                return -1;
            }
            if (halted) {
                return 0;
            }
            stored.put(e.kind() + e.id(), e);
            return 100;
        }
    }

    private final FakeChain chain = new FakeChain();
    private AskLog log;

    @BeforeEach
    void setUp() throws Exception {
        log = new AskLog(dir.resolve("a.db"), chain);
    }

    private static JSONObject record(String id, String q, String a) {
        return new JSONObject().put("record", new JSONObject().put("id", id).put("peer", "NewNode-Win").put("outcome", 0)
                .put("at", 123L).put("question", q).put("answer", a).put("context", "[\"a.pdf\"]"));
    }

    private JSONObject check(String id, String q, String a) throws Exception {
        return log.handle(new JSONObject().put("check", new JSONArray().put(
                new JSONObject().put("id", id).put("question", q).put("answer", a).put("context", "[\"a.pdf\"]"))))
                .getJSONObject("records").getJSONObject(id);
    }

    @Test
    @DisplayName("寫上鏈後對照：相符、問題或回答被改過都看得出來；本機檔案沒有原文")
    void recordAndVerify() throws Exception {
        log.handle(record("00aa", "王小明的薪水", "五萬元"));
        assertThat(check("00aa", "王小明的薪水", "五萬元").getString("state")).isEqualTo("queued");
        log.sendNext();
        log.sendNext();
        assertThat(check("00aa", "王小明的薪水", "五萬元").getString("state")).isEqualTo("ok");
        assertThat(check("00aa", "王小明的薪水", "五萬元").getLong("block")).isEqualTo(100);
        assertThat(check("00aa", "王小明的薪水", "六萬元").getString("state")).isEqualTo("changed");
        assertThat(check("00aa", "李小華的薪水", "五萬元").getString("state")).isEqualTo("changed");
        assertThat(check("ffff", "x", "y").getString("state")).isEqualTo("none");
        String file = Files.readString(dir.resolve("a.db"), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(file).doesNotContain(new String("王小明".getBytes("UTF-8"), java.nio.charset.StandardCharsets.ISO_8859_1));
    }

    @Test
    @DisplayName("同樣的問題每次雜湊都不同，從鏈上猜不出內容")
    void salted() throws Exception {
        log.handle(record("01", "same", "same"));
        log.handle(record("02", "same", "same"));
        for (int i = 0; i < 4; i++) {
            log.sendNext();
        }
        AskLog.Entry a = chain.stored.get("101");
        AskLog.Entry b = chain.stored.get("102");
        assertThat(a.question()).hasSize(64).isNotEqualTo(b.question()).isNotEqualTo(a.answer());
    }

    @Test
    @DisplayName("鏈停住時排隊、不重送；重新啟動後接著處理；交易不見才重送")
    void haltedChain() throws Exception {
        chain.halted = true;
        log.handle(record("01", "q1", "a1"));
        log.handle(record("02", "q2", "a2"));
        for (int i = 0; i < 5; i++) {
            log.sendNext();
        }
        assertThat(chain.sent).isEqualTo(1);
        AskLog again = new AskLog(dir.resolve("a.db"), chain);
        again.sendNext();
        assertThat(chain.sent).isEqualTo(1);
        chain.halted = false;
        for (int i = 0; i < 3; i++) {
            again.sendNext();
        }
        assertThat(chain.stored).containsOnlyKeys("101", "102");

        again.handle(record("03", "q3", "a3"));
        again.sendNext();
        chain.pending.clear();
        again.sendNext(); // 發現不見了，等一下再送
        assertThat(chain.sent).isEqualTo(3);
        AskLog later = new AskLog(dir.resolve("a.db"), chain);
        later.sendNext();
        later.sendNext();
        assertThat(chain.stored).containsKey("103");
    }

    @Test
    @DisplayName("合約拒絕（錢包沒綁定）時保留紀錄並說明原因；同一題不能重複記或改寫")
    void refusedAndDuplicate() throws Exception {
        chain.refuse = "not an active device wallet";
        log.handle(record("01", "q", "a"));
        log.sendNext();
        assertThat(check("01", "q", "a").getString("reason")).contains("not an active device wallet");
        assertThat(log.handle(record("01", "q", "changed")).getBoolean("added")).isFalse();
        chain.refuse = null;
        AskLog later = new AskLog(dir.resolve("a.db"), chain);
        later.sendNext();
        later.sendNext();
        assertThat(check("01", "q", "a").getString("state")).isEqualTo("ok");
        assertThatThrownBy(() -> log.handle(record("../x", "q", "a"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("發問端：送到的用對方的編號，沒送到也記；其他任務不記")
    void asked() throws Exception {
        Map<String, Object> req = new HashMap<>(Map.of("source", "ai141", "query", "ask", "params", "{\"q\":\"有幾張發票\"}",
                "requestId", "abc-1"));
        JSONObject ok = new JSONObject().put("success", true).put("data", new JSONObject().put("node", "NewNode-141")
                .put("json", new JSONObject().put("id", "0123456789abcdef")));
        log.asked(req, ok, 5);
        log.asked(req, new JSONObject().put("success", false).put("data", JSONObject.NULL), 6);
        req.put("query", "result");
        log.asked(req, ok, 7);
        req.putAll(Map.of("query", "ask", "source", "erp"));
        log.asked(req, ok, 8);
        for (int i = 0; i < 6; i++) {
            log.sendNext();
        }
        assertThat(chain.stored).containsOnlyKeys("00123456789abcdef", "0r-abc-1");
        assertThat(chain.stored.get("00123456789abcdef").peer()).isEqualTo("NewNode-141");
        assertThat(chain.stored.get("0r-abc-1").outcome()).isEqualTo(2);
        JSONObject c = log.verify(AskLog.ASKED, "0123456789abcdef", "有幾張發票", null, null);
        assertThat(c.getString("state")).isEqualTo("ok");
    }
}
