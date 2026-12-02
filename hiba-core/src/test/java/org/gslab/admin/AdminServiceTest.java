package org.gslab.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.gslab.sdns.HiBAInitial;
import org.gslab.security.ChannelTls;
import org.gslab.tpm.TPMService;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 管理服務第一版：指令簽章與驗證、只給指定的節點、防重放、固定操作 */
class AdminServiceTest {

    static final String OPERATOR = "621EB343B8E83413" + "0".repeat(48);
    static final String SELF = "C3D5F6F8650CC430" + "1".repeat(48);
    static final String OTHER = "7C55477C424BC1EE" + "2".repeat(48);

    KeyPair operatorKey;
    final AtomicBoolean exited = new AtomicBoolean();

    @TempDir
    Path work;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        operatorKey = g.generateKeyPair();
        AdminService.keyLookup = ek -> OPERATOR.equals(ek) ? Optional.of(operatorKey.getPublic()) : Optional.empty();
        AdminService.exitAction = () -> exited.set(true);
        AdminConfig.set(new AdminConfig(List.of(OPERATOR.substring(0, 16)), true));
        useTpm(SELF);
        AdminService.get().reset();
    }

    @AfterEach
    void tearDown() {
        AdminService.keyLookup = ChannelTls::publicKeyOf;
        AdminService.exitAction = () -> System.exit(0);
        AdminService.tpm = () -> HiBAInitial.tpmService;
        AdminService.logFile = Path.of("./logs/hiba.log");
        AdminConfig.set(null);
        AdminService.get().reset();
    }

    /** 本機 TPM：EK 是 ek，簽章用操作者的金鑰（只有本機就是操作者時才對得上） */
    private void useTpm(String ek) throws Exception {
        TPMService t = mock(TPMService.class);
        when(t.getEKFingerprint()).thenReturn(ek);
        when(t.sign(any())).thenAnswer(inv -> sign(inv.getArgument(0)));
        AdminService.tpm = () -> t;
    }

    private byte[] sign(byte[] data) throws Exception {
        Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
        s.initSign(operatorKey.getPrivate());
        s.update(data);
        return s.sign();
    }

    private AdminCommand command(String target, String op, Map<String, String> args, long issuedAt, long expiresAt)
            throws Exception {
        AdminCommand c = new AdminCommand(UUID.randomUUID().toString(), OPERATOR, target, op, args, issuedAt, expiresAt, null);
        return c.withSignature(Base64.getEncoder().encodeToString(sign(c.payload())));
    }

    private AdminCommand command(String target, String op) throws Exception {
        long now = System.currentTimeMillis();
        return command(target, op, Map.of(), now, now + 60_000);
    }

    // ---------------------------------------------------------------------

    @Test
    @DisplayName("操作者簽的、給這台的指令 → 可以執行")
    void operatorCommandForThisNodeIsAccepted() throws Exception {
        assertThat(AdminService.verify(command(SELF, "restart"), SELF, System.currentTimeMillis())).isNull();
        assertThat(AdminService.verify(command(SELF.substring(0, 16), "status"), SELF, System.currentTimeMillis())).isNull();
        assertThat(AdminService.verify(command("*", "log"), SELF, System.currentTimeMillis())).isNull();
    }

    @Test
    @DisplayName("不在 operators 名單、名單是空的、EK 未登記 → 拒絕")
    void onlyConfiguredRegisteredOperators() throws Exception {
        AdminCommand cmd = command(SELF, "status");
        AdminConfig.set(new AdminConfig(List.of(OTHER), true));
        assertThat(AdminService.verify(cmd, SELF, System.currentTimeMillis())).contains("is not an operator");
        AdminConfig.set(new AdminConfig(List.of(), true));
        assertThat(AdminService.verify(cmd, SELF, System.currentTimeMillis())).contains("not enabled");
        AdminConfig.set(new AdminConfig(List.of(OPERATOR), true));
        AdminService.keyLookup = ek -> Optional.empty();
        assertThat(AdminService.verify(cmd, SELF, System.currentTimeMillis())).contains("not registered");
    }

    @Test
    @DisplayName("轉送途中被改（參數、目標）→ 簽章不符")
    void tamperedCommandIsRejected() throws Exception {
        AdminCommand cmd = command(SELF, "log", Map.of("grep", "TLS"), System.currentTimeMillis(), System.currentTimeMillis() + 60_000);
        AdminCommand changedArgs = new AdminCommand(cmd.commandId, cmd.operatorEk, cmd.target, cmd.op,
                Map.of("grep", ".*"), cmd.issuedAt, cmd.expiresAt, cmd.signature);
        assertThat(AdminService.verify(changedArgs, SELF, System.currentTimeMillis())).contains("signature is invalid");
        AdminCommand restart = new AdminCommand(cmd.commandId, cmd.operatorEk, cmd.target, "restart",
                cmd.args, cmd.issuedAt, cmd.expiresAt, cmd.signature);
        assertThat(AdminService.verify(restart, SELF, System.currentTimeMillis())).contains("signature is invalid");
    }

    @Test
    @DisplayName("給別台的指令、對所有節點的 restart／getfile、不認得的操作 → 拒絕")
    void targetAndOperationRules() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(AdminService.verify(command(OTHER, "status"), SELF, now)).contains("not this node");
        assertThat(AdminService.verify(command("*", "restart"), SELF, now)).contains("needs a single target");
        assertThat(AdminService.verify(command("*", "getfile"), SELF, now)).contains("needs a single target");
        assertThat(AdminService.verify(command(SELF, "shell"), SELF, now)).contains("unknown operation");
    }

    @Test
    @DisplayName("過期、未來時間、有效期太長、restart 被關閉 → 拒絕")
    void timeAndRestartRules() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(AdminService.verify(command(SELF, "status", Map.of(), now - 120_000, now - 60_000), SELF, now))
                .contains("expired");
        assertThat(AdminService.verify(command(SELF, "status", Map.of(), now + 3_600_000, now + 3_660_000), SELF, now))
                .contains("future");
        assertThat(AdminService.verify(command(SELF, "status", Map.of(), now, now + 3_600_000), SELF, now))
                .contains("longer than");
        AdminConfig.set(new AdminConfig(List.of(OPERATOR), false));
        assertThat(AdminService.verify(command(SELF, "restart"), SELF, now)).contains("restart is disabled");
    }

    @Test
    @DisplayName("同一個指令只執行一次（重放、或經另一條路徑又收到）")
    void commandRunsOnlyOnce() throws Exception {
        Path log = Files.writeString(work.resolve("hiba.log"), "{\"message\":\"hello\"}\n");
        AdminService.logFile = log;
        String json = command(SELF, "log", Map.of("grep", "hello"), System.currentTimeMillis(), System.currentTimeMillis() + 60_000).toJson();
        AdminService.Collected first = AdminService.get().gather(json, 2_000, null);
        assertThat(first.results()).hasSize(1);
        assertThat(new JSONObject(first.results().get(0)).getBoolean("ok")).isTrue();
        AdminService.Collected again = AdminService.get().gather(json, 2_000, null);
        assertThat(again.results()).isEmpty();
    }

    @Test
    @DisplayName("restart：先回覆，稍後才結束程式")
    void restartRepliesFirst() throws Exception {
        String json = command(SELF, "restart").toJson();
        AdminService.Collected c = AdminService.get().gather(json, 2_000, null);
        JSONObject r = new JSONObject(c.results().get(0));
        assertThat(r.getBoolean("ok")).isTrue();
        assertThat(r.getString("output")).contains("restarting");
        assertThat(exited.get()).isFalse(); // 還沒結束
        Thread.sleep(AdminService.RESTART_DELAY_MS + 500);
        assertThat(exited.get()).isTrue();
    }

    @Test
    @DisplayName("操作者下指令：自己簽、自己也照名單驗證；不合規則的指令不送出")
    void issueSignsAndRejectsBadRequests() throws Exception {
        useTpm(OPERATOR); // 這台就是操作者
        Path log = Files.writeString(work.resolve("hiba.log"), "{\"message\":\"[TLS] Verified peer\"}\n");
        AdminService.logFile = log;
        AdminService.Collected c = AdminService.get().issue("*", "log", Map.of("grep", "TLS"), 2_000);
        JSONObject r = new JSONObject(c.results().get(0));
        assertThat(r.getBoolean("ok")).isTrue();
        assertThat(r.getString("output")).contains("[TLS] Verified peer");

        assertThatThrownBy(() -> AdminService.get().issue("*", "restart", Map.of(), 2_000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminService.get().issue("NewNode-11", "status", Map.of(), 2_000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminService.get().issue(SELF, "shell", Map.of(), 2_000))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("log：只取符合的最後幾行，不含查詢自己的紀錄；壞的正規表示式回錯誤")
    void logLines() throws Exception {
        Path log = Files.writeString(work.resolve("hiba.log"), String.join("\n",
                "{\"instant\":{\"epochSecond\":0},\"level\":\"INFO\",\"message\":\"[TLS] Verified peer A\"}",
                "{\"message\":\"other\"}",
                "{\"instant\":{\"epochSecond\":0},\"level\":\"WARN\",\"message\":\"[TLS] Rejected B\"}",
                "{\"message\":\"[Admin] Executing x log  for operator TLS\"}",
                "not json [TLS] C",
                ""));
        AdminService.logFile = log;
        String out = AdminService.logLines("\\[TLS\\]", "2");
        assertThat(out).doesNotContain("peer A").contains("WARN [TLS] Rejected B").contains("not json [TLS] C");
        assertThat(out).doesNotContain("[Admin] Executing");
        assertThatThrownBy(() -> AdminService.logLines("(", "5")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AdminService.logLines("x", "many")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("簽章內容：參數裡的 = 和換行不會造成兩種解讀")
    void payloadIsUnambiguous() {
        AdminCommand a = new AdminCommand("id", OPERATOR, SELF, "log", Map.of("a", "b=c"), 1, 2, null);
        AdminCommand b = new AdminCommand("id", OPERATOR, SELF, "log", Map.of("a=b", "c"), 1, 2, null);
        AdminCommand c = new AdminCommand("id", OPERATOR, SELF, "log", Map.of("a", "b\nc=d"), 1, 2, null);
        AdminCommand d = new AdminCommand("id", OPERATOR, SELF, "log", Map.of("a", "b", "c", "d"), 1, 2, null);
        assertThat(new String(a.payload())).isNotEqualTo(new String(b.payload()));
        assertThat(new String(c.payload())).isNotEqualTo(new String(d.payload()));
        AdminCommand back = AdminCommand.fromJson(a.withSignature("sig").toJson());
        assertThat(back.payload()).isEqualTo(a.payload());
    }

    @Test
    @DisplayName("env.json Management：太短的 EK 忽略；allowRestart 預設 true")
    void loadsConfig() throws Exception {
        Path env = Files.writeString(work.resolve("env.json"), """
                {"Management": {"operators": ["621EB343B8E83413", "621E"], "allowRestart": false}}""");
        AdminConfig c = AdminConfig.load(env.toString());
        assertThat(c.operators).containsExactly("621EB343B8E83413");
        assertThat(c.allowRestart).isFalse();
        assertThat(c.isOperator(OPERATOR)).isTrue();
        assertThat(c.isOperator(OTHER)).isFalse();
        AdminConfig none = AdminConfig.load(Files.writeString(work.resolve("e2.json"), "{}").toString());
        assertThat(none.operators).isEmpty();
        assertThat(none.allowRestart).isTrue();
    }
}
