package org.gslab.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.gslab.authorization.AuthorizationCertificate.ValidatorSignature;
import org.gslab.authorization.ValidatorRegistryClient.Validator;
import org.gslab.authorization.ValidatorRegistryClient.ValidatorSet;
import org.gslab.model.RequestId;
import org.gslab.sdns.HiBAInitial;
import org.gslab.tpm.TPMService;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** M1 第二版第一步：發起憑據（誰發起了這個任務） */
class InitiatorStampTest {

    private static final String TARGET = "NewNode-141";
    private static final Map<String, KeyPair> KEYS = new HashMap<>();

    @TempDir
    Path tmp;

    private Web3BlockchainService chain;
    private ValidatorRegistryClient registry;
    private String savedNodeName;
    private TPMService savedTpm;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        for (String id : List.of("V1", "V2", "V3", "R", "I", "U")) {
            KEYS.put(id, g.generateKeyPair());
        }
    }

    @BeforeEach
    void setUp() {
        savedNodeName = HiBAInitial.nodeName;
        savedTpm = HiBAInitial.tpmService;
        HiBAInitial.nodeName = TARGET;
        chain = mock(Web3BlockchainService.class);
        // U（未登記的設備）查不到公鑰
        when(chain.getPublicKeyWithCache(anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0, String.class);
            return "U".equals(id) ? Optional.empty() : Optional.ofNullable(KEYS.get(id)).map(KeyPair::getPublic);
        });
        registry = mock(ValidatorRegistryClient.class);
        Map<String, Validator> active = new LinkedHashMap<>();
        for (String id : List.of("V1", "V2", "V3")) {
            active.put(id, new Validator(id, "domainA", ""));
        }
        when(registry.current()).thenReturn(Optional.of(new ValidatorSet(4, 2, active, System.currentTimeMillis())));
    }

    @AfterEach
    void tearDown() {
        HiBAInitial.nodeName = savedNodeName;
        HiBAInitial.tpmService = savedTpm;
    }

    // ------------------------------------------------------------------ 設定

    @Test
    @DisplayName("initiatorCheck 預設 log；不會比 mode 更嚴")
    void configLevels() throws Exception {
        assertThat(config("enforce", null).getInitiatorCheck()).isEqualTo(AuthorizationConfig.Mode.LOG);
        assertThat(config("enforce", "enforce").getInitiatorCheck()).isEqualTo(AuthorizationConfig.Mode.ENFORCE);
        assertThat(config("log", "enforce").getInitiatorCheck()).isEqualTo(AuthorizationConfig.Mode.LOG);
        assertThat(config("enforce", "off").getInitiatorCheck()).isEqualTo(AuthorizationConfig.Mode.OFF);
        assertThat(AuthorizationConfig.off().getInitiatorCheck()).isEqualTo(AuthorizationConfig.Mode.OFF);
        assertThat(config("enforce", null).getInitiatorMaxAgeSeconds()).isEqualTo(7200);
    }

    // ------------------------------------------------------------------ 發起端

    @Test
    @DisplayName("發起端用自己的 TPM 簽，放進請求；Java 序列化與 JSON 轉送後簽章仍有效")
    void stampAndTransport() throws Exception {
        actAs("I");
        HiBAInitial.nodeName = "NewNode-205";
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();
        svc.stampInitiator(request);

        assertThat(request).containsKey(InitiatorStamp.KEY);
        InitiatorStamp st = InitiatorStamp.fromObject(roundTrip(request).get(InitiatorStamp.KEY));
        assertThat(st.getInitiatorId()).isEqualTo("I");
        assertThat(st.getInitiatorNode()).isEqualTo("NewNode-205");
        assertThat(st.getRequestId()).isEqualTo(request.get("requestId").toString());
        assertThat(svc.initiatorProblem(st, st.getRequestId(), "getFile")).isNull();

        // broker → Validator：JSON 請求
        AuthorizationCertificate c = new AuthorizationCertificate();
        c.certificateId = "c";
        c.initiator = st;
        AuthorizationCertificate back = AuthorizationCertificate.fromRequestJson(
                new JSONObject(c.toRequestJson().toString()));
        assertThat(svc.initiatorProblem(back.initiator, st.getRequestId(), "getFile")).isNull();
        assertThat(c.toMap()).as("不放進任務裡的授權憑證").doesNotContainKey(InitiatorStamp.KEY);
    }

    @Test
    @DisplayName("initiatorCheck=off：不簽發起憑據")
    void noStampWhenOff() throws Exception {
        actAs("I");
        Map<String, Object> request = request();
        service("enforce", "off").stampInitiator(request);
        assertThat(request).doesNotContainKey(InitiatorStamp.KEY);
    }

    @Test
    @DisplayName("檢查：請求、服務不符、未登記、太舊、被竄改都不行")
    void problems() throws Exception {
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();
        String rid = request.get("requestId").toString();
        long now = System.currentTimeMillis();

        assertThat(svc.initiatorProblem(null, rid, "getFile")).isEqualTo("no initiator stamp");
        assertThat(svc.initiatorProblem(stamp("I", request, now), "other", "getFile")).contains("stamp is for request");
        assertThat(svc.initiatorProblem(stamp("I", request, now), rid, "trainDeepModel")).contains("stamp is for service");
        assertThat(svc.initiatorProblem(stamp("U", request, now), rid, "getFile")).contains("not registered");
        assertThat(svc.initiatorProblem(stamp("I", request, now - 7_300_000), rid, "getFile")).contains("too old");
        assertThat(svc.initiatorProblem(stamp("I", request, now + 120_000), rid, "getFile")).contains("future");

        InitiatorStamp forged = stamp("I", request, now);
        forged.initiatorNode = "NewNode-173"; // 改了內容，簽章就不對
        assertThat(svc.initiatorProblem(forged, rid, "getFile")).contains("signature invalid");
    }

    @Test
    @DisplayName("發起者角色：鏈上沒有角色就不行，\"*\" 代表全部服務；鏈連不上又沒有快取時無法確認")
    void initiatorRoles() throws Exception {
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();
        String rid = request.get("requestId").toString();
        long now = System.currentTimeMillis();
        java.util.Set<String> grants = new java.util.HashSet<>(java.util.List.of("I|getFile"));
        boolean[] chainUp = {true};
        long[] clock = {now};
        svc.setInitiatorRoles(new InitiatorRoles(
                (ek, service) -> chainUp[0]
                        ? java.util.Optional.of(grants.contains(ek + "|" + service) || grants.contains(ek + "|*"))
                        : java.util.Optional.empty(),
                () -> clock[0],
                "test registry"));

        assertThat(svc.initiatorProblem(stamp("I", request, now), rid, "getFile")).isNull();
        assertThat(svc.initiatorProblem(stamp("R", request, now), rid, "getFile")).contains("no on-chain role");

        // 鏈離線：快取還在就沿用；沒查過的設備無法確認
        chainUp[0] = false;
        clock[0] += InitiatorRoles.CACHE_MS + 1;
        assertThat(svc.initiatorProblem(stamp("I", request, now), rid, "getFile")).isNull();
        Map<String, Object> train = request();
        train.put("serviceName", "trainDeepModel");
        assertThat(svc.initiatorProblem(stamp("I", train, now), train.get("requestId").toString(), "trainDeepModel"))
                .contains("unreachable");

        // "*"：全部服務
        chainUp[0] = true;
        grants.add("I|*");
        assertThat(svc.initiatorProblem(stamp("I", train, now), train.get("requestId").toString(), "trainDeepModel"))
                .isNull();
    }

    // ------------------------------------------------------------------ Validator

    @Test
    @DisplayName("Validator（initiatorCheck=enforce）：沒有或不合格的發起憑據就不簽")
    void validatorEnforce() throws Exception {
        actAs("V1");
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();

        AuthorizationCertificate none = cert(task(request, null));
        assertThatThrownBy(() -> svc.evaluateAndSign(none)).hasMessageContaining("initiator check failed: no initiator");

        InitiatorStamp good = stamp("I", request, System.currentTimeMillis());
        AuthorizationCertificate ok = cert(task(request, good));
        ok.initiator = good;
        assertThat(svc.evaluateAndSign(ok)).isNotBlank();

        InitiatorStamp unknown = stamp("U", request, System.currentTimeMillis());
        AuthorizationCertificate bad = cert(task(request, unknown));
        bad.initiator = unknown;
        assertThatThrownBy(() -> svc.evaluateAndSign(bad)).hasMessageContaining("not registered");
    }

    @Test
    @DisplayName("Validator（initiatorCheck=log）：沒有發起憑據仍然簽，只記錄")
    void validatorLog() throws Exception {
        actAs("V1");
        AuthorizationService svc = service("enforce", "log");
        assertThat(svc.evaluateAndSign(cert(task(request(), null)))).isNotBlank();
    }

    // ------------------------------------------------------------------ 執行節點

    @Test
    @DisplayName("執行節點（initiatorCheck=enforce）：任務裡要有合格的發起憑據")
    void workerEnforce() throws Exception {
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();

        Map<String, Object> withStamp = task(request, stamp("I", request, System.currentTimeMillis()));
        signWith(withStamp, cert(withStamp), "V1", "V2");
        AuthorizationService.Verdict v = svc.verify(roundTrip(withStamp));
        assertThat(v.ok()).as(v.reason()).isTrue();
        assertThat(v.reason()).contains("initiator NewNode-205");

        Map<String, Object> without = task(request, null);
        signWith(without, cert(without), "V1", "V2");
        AuthorizationService.Verdict v2 = svc.verify(without);
        assertThat(v2.ok()).isFalse();
        assertThat(v2.reason()).contains("initiator check failed: no initiator stamp");

        // log：照樣執行
        Map<String, Object> without2 = task(request, null);
        signWith(without2, cert(without2), "V1", "V2");
        assertThat(service("enforce", "log").verify(without2).ok()).isTrue();
    }

    @Test
    @DisplayName("broker 換掉任務裡的發起憑據：任務內容雜湊對不上")
    void swappedStamp() throws Exception {
        AuthorizationService svc = service("enforce", "enforce");
        Map<String, Object> request = request();
        Map<String, Object> t = task(request, stamp("I", request, System.currentTimeMillis()));
        signWith(t, cert(t), "V1", "V2");
        t.put(InitiatorStamp.KEY, stamp("R", request, System.currentTimeMillis()).toMap());
        assertThat(svc.verify(t).reason()).contains("task content does not match");
    }

    // ------------------------------------------------------------------ helpers

    private AuthorizationService service(String mode, String initiatorCheck) throws Exception {
        AuthorizationService s = new AuthorizationService(config(mode, initiatorCheck), chain, registry);
        s.upperBrokerEk = () -> null; // 沒有上層 broker
        return s;
    }

    private AuthorizationConfig config(String mode, String initiatorCheck) throws Exception {
        Path env = tmp.resolve("env-" + UUID.randomUUID() + ".json");
        Files.writeString(env, "{\"Authorization\":{\"mode\":\"" + mode
                + "\",\"validatorRegistry\":\"0x0000000000000000000000000000000000000001\""
                + (initiatorCheck == null ? "" : ",\"initiatorCheck\":\"" + initiatorCheck + "\"") + "}}");
        return AuthorizationConfig.load(env.toString());
    }

    private static Map<String, Object> request() {
        Map<String, Object> r = new HashMap<>();
        r.put("requestId", RequestId.of(UUID.randomUUID().toString()));
        r.put("requestName", "getFile");
        r.put("serviceName", "getFile");
        r.put("fileName", "wallet_test.txt");
        return r;
    }

    private static InitiatorStamp stamp(String id, Map<String, Object> request, long at) throws Exception {
        return InitiatorStamp.create(id, "NewNode-205", request, at, data -> rawSign(id, data));
    }

    /** broker 分派給 TARGET 的任務（帶發起憑據） */
    private static Map<String, Object> task(Map<String, Object> request, InitiatorStamp st) {
        Map<String, Object> t = new HashMap<>();
        t.put("requestId", request.get("requestId"));
        t.put("requestName", "getFile");
        t.put("serviceName", "getFile");
        t.put("nodeName", TARGET);
        t.put("files", new ArrayList<>(List.of("wallet_test.txt")));
        if (st != null) {
            t.put(InitiatorStamp.KEY, st.toMap());
        }
        return t;
    }

    private static AuthorizationCertificate cert(Map<String, Object> task) throws Exception {
        long now = System.currentTimeMillis();
        AuthorizationCertificate c = new AuthorizationCertificate();
        c.certificateId = UUID.randomUUID().toString();
        c.requesterId = "R";
        c.requesterNode = "NewNode-173";
        c.targetNode = TARGET;
        c.requestId = String.valueOf(task.get("requestId"));
        c.requestName = "getFile";
        c.serviceName = "getFile";
        c.taskDigest = AuthorizationCertificate.taskDigest(task);
        c.nonce = UUID.randomUUID().toString();
        c.issuedAt = now;
        c.expiresAt = now + 300_000;
        c.validatorSetVersion = 4;
        c.requiredThreshold = 2;
        c.requesterSignature = sign("R", c.signingPayload());
        return c;
    }

    private static void signWith(Map<String, Object> task, AuthorizationCertificate c, String... validators)
            throws Exception {
        for (String v : validators) {
            c.signatures.add(new ValidatorSignature(v, sign(v, c.signingPayload())));
        }
        task.put(AuthorizationCertificate.TASK_KEY, c.toMap());
    }

    private static String sign(String id, byte[] data) throws Exception {
        return Base64.getEncoder().encodeToString(rawSign(id, data));
    }

    private static byte[] rawSign(String id, byte[] data) throws Exception {
        Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
        s.initSign(KEYS.get(id).getPrivate());
        s.update(data);
        return s.sign();
    }

    private static void actAs(String id) throws Exception {
        TPMService tpm = mock(TPMService.class);
        when(tpm.getEKFingerprint()).thenReturn(id);
        when(tpm.sign(any(byte[].class))).thenAnswer(inv -> rawSign(id, inv.getArgument(0, byte[].class)));
        HiBAInitial.tpmService = tpm;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> roundTrip(Map<String, Object> m) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(new HashMap<>(m));
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            return (Map<String, Object>) ois.readObject();
        }
    }
}
