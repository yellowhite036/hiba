package org.gslab.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.gslab.authorization.AuthorizationConfig.Mode;
import org.gslab.authorization.ValidatorRegistryClient.Validator;
import org.gslab.authorization.ValidatorRegistryClient.ValidatorSet;
import org.gslab.sdns.HiBAInitial;
import org.gslab.tpm.TPMService;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** broker 自己執行的任務（Authorization.localExecution）：設定解析與「執不執行」的判斷 */
class LocalExecutionTest {

    @TempDir
    Path tmp;

    private String savedNodeName;
    private TPMService savedTpm;

    @BeforeEach
    void setUp() {
        savedNodeName = HiBAInitial.nodeName;
        savedTpm = HiBAInitial.tpmService;
        HiBAInitial.nodeName = "NewNode-173";
        HiBAInitial.tpmService = null; // 沒有 TPM：收集不到簽章，任務不會有授權憑證
    }

    @AfterEach
    void tearDown() {
        HiBAInitial.nodeName = savedNodeName;
        HiBAInitial.tpmService = savedTpm;
    }

    @Test
    @DisplayName("沒寫 localExecution → 預設 log")
    void defaultsToLog() throws Exception {
        assertThat(config("enforce", null).getLocalExecution()).isEqualTo(Mode.LOG);
    }

    @Test
    @DisplayName("localExecution=enforce、mode=enforce → enforce")
    void enforceWhenAllowed() throws Exception {
        assertThat(config("enforce", "enforce").getLocalExecution()).isEqualTo(Mode.ENFORCE);
    }

    @Test
    @DisplayName("不會比整體授權更嚴：mode=log 時 enforce 降成 log；mode=off 時一律 off")
    void neverStricterThanMode() throws Exception {
        assertThat(config("log", "enforce").getLocalExecution()).isEqualTo(Mode.LOG);
        assertThat(config("off", "enforce").getLocalExecution()).isEqualTo(Mode.OFF);
    }

    @Test
    @DisplayName("看不懂的值 → log")
    void unknownValueIsLog() throws Exception {
        assertThat(config("enforce", "strict").getLocalExecution()).isEqualTo(Mode.LOG);
    }

    @Test
    @DisplayName("只有 enforce 且驗證不過才不執行")
    void runDecision() {
        assertThat(AuthorizationService.shouldRunLocal(Mode.ENFORCE, false)).isFalse();
        assertThat(AuthorizationService.shouldRunLocal(Mode.ENFORCE, true)).isTrue();
        assertThat(AuthorizationService.shouldRunLocal(Mode.LOG, false)).isTrue();
        assertThat(AuthorizationService.shouldRunLocal(Mode.OFF, false)).isTrue();
    }

    @Test
    @DisplayName("localExecution=off → 不收集簽章、照常執行（舊行為）")
    void offSkipsCheck() throws Exception {
        AuthorizationService.LocalCheck lc = service("enforce", "off").authorizeLocal(task(), "r1", "getData", "getData");
        assertThat(lc.run()).isTrue();
        assertThat(lc.attach()).isNull();
    }

    @Test
    @DisplayName("enforce：拿不到授權憑證 → 不執行，附拒絕理由")
    void enforceRefusesWithoutCertificate() throws Exception {
        Map<String, Object> task = task();
        AuthorizationService.LocalCheck lc = service("enforce", "enforce").authorizeLocal(task, "r1", "getData", "getData");
        assertThat(lc.run()).isFalse();
        assertThat(lc.reason()).contains("no authorization certificate");
        assertThat(lc.attach()).isNotNull();
    }

    @Test
    @DisplayName("log：拿不到授權憑證 → 照常執行，但記下驗證結果")
    void logRunsButRecords() throws Exception {
        AuthorizationService.LocalCheck lc = service("enforce", "log").authorizeLocal(task(), "r1", "getData", "getData");
        assertThat(lc.run()).isTrue();
        assertThat(lc.reason()).contains("no authorization certificate");
        assertThat(lc.attach()).isNotNull();
    }

    @Test
    @DisplayName("整體授權 off → 本機任務也不檢查")
    void authorizationOff() throws Exception {
        AuthorizationService.LocalCheck lc = service("off", "enforce").authorizeLocal(task(), "r1", "getData", "getData");
        assertThat(lc.run()).isTrue();
        assertThat(lc.attach()).isNull();
    }

    private AuthorizationService service(String mode, String local) throws Exception {
        Web3BlockchainService chain = mock(Web3BlockchainService.class);
        ValidatorRegistryClient registry = mock(ValidatorRegistryClient.class);
        Map<String, Validator> active = new LinkedHashMap<>();
        for (String id : new String[] {"V1", "V2", "V3"}) {
            active.put(id, new Validator(id, "domainA", "127.0.0.1:8095"));
        }
        when(registry.current())
                .thenReturn(Optional.of(new ValidatorSet(1, 2, active, System.currentTimeMillis())));
        AuthorizationService s = new AuthorizationService(config(mode, local), chain, registry);
        s.upperBrokerEk = () -> null;
        return s;
    }

    private AuthorizationConfig config(String mode, String local) throws Exception {
        Path env = tmp.resolve("env-" + UUID.randomUUID() + ".json");
        Files.writeString(env, "{\"Authorization\":{\"mode\":\"" + mode
                + "\",\"validatorRegistry\":\"0x0000000000000000000000000000000000000001\""
                + (local == null ? "" : ",\"localExecution\":\"" + local + "\"") + "}}");
        return AuthorizationConfig.load(env.toString());
    }

    private static Map<String, Object> task() {
        Map<String, Object> t = new HashMap<>();
        t.put("requestName", "getData");
        t.put("serviceName", "getData");
        t.put("source", "qms");
        t.put("path", "/api/view/inspections");
        return t;
    }
}
