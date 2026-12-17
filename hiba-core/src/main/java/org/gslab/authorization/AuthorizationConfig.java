package org.gslab.authorization;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * env.json 的 "Authorization" 區塊（M1 多 Validator 授權）。
 * <p>
 * 節點的 env.json 不會被自動更新覆蓋，所以每一項都有程式內預設值；沒有這個區塊等於 mode=off。
 * </p>
 */
@Slf4j
public final class AuthorizationConfig {

    public enum Mode {
        /** 完全不啟用（不收集簽章、不驗證、不開簽章服務） */
        OFF,
        /** 收集與驗證，但結果只寫 log，不攔截任務 */
        LOG,
        /** 驗證不通過就拒絕執行任務 */
        ENFORCE
    }

    /** Broker 向 Validator 收集簽章的方式 */
    public enum Transport {
        /** 沿 HiBA 既有連線轉送（SignRelay），上層不需要能主動連到下層（預設） */
        NETTY,
        /** 直接 HTTP 連到每個 Validator 的 endpoint（M1 最初的做法） */
        HTTP,
        /** 先 NETTY，缺少的 Validator 再用 HTTP 補 */
        BOTH
    }

    private final Mode mode;
    private final String validatorRegistry;
    private final int validatorPort;
    private final int certTtlSeconds;
    private final int signTimeoutMs;
    private final List<String> allowedServices;
    private final Transport signTransport;
    private final String domainId;
    private final Mode initiatorCheck;
    private final int initiatorMaxAgeSeconds;
    private final Mode localExecution;

    /** 發起憑據最長可用多久（trainDeepModel 的多輪分派可能超過 1 小時） */
    static final int DEFAULT_INITIATOR_MAX_AGE_SEC = 7200;

    private AuthorizationConfig(
            Mode mode,
            String validatorRegistry,
            int validatorPort,
            int certTtlSeconds,
            int signTimeoutMs,
            List<String> allowedServices,
            Transport signTransport,
            String domainId,
            Mode initiatorCheck,
            int initiatorMaxAgeSeconds,
            Mode localExecution) {
        this.mode = mode;
        this.validatorRegistry = validatorRegistry;
        this.validatorPort = validatorPort;
        this.certTtlSeconds = certTtlSeconds;
        this.signTimeoutMs = signTimeoutMs;
        this.allowedServices = List.copyOf(allowedServices);
        this.signTransport = signTransport;
        this.domainId = domainId;
        // 發起者檢查不會比整體授權更嚴：mode=log 時最多只記錄
        Mode ic = mode == Mode.OFF ? Mode.OFF : initiatorCheck;
        this.initiatorCheck = mode == Mode.LOG && ic == Mode.ENFORCE ? Mode.LOG : ic;
        this.initiatorMaxAgeSeconds = initiatorMaxAgeSeconds;
        Mode le = mode == Mode.OFF ? Mode.OFF : localExecution;
        this.localExecution = mode == Mode.LOG && le == Mode.ENFORCE ? Mode.LOG : le;
    }

    public static AuthorizationConfig off() {
        return new AuthorizationConfig(
                Mode.OFF, "", 8095, 300, 3000, List.of(), Transport.NETTY, "", Mode.OFF,
                DEFAULT_INITIATOR_MAX_AGE_SEC, Mode.OFF);
    }

    public static AuthorizationConfig load(String envJsonPath) {
        try {
            JSONObject root = new JSONObject(Files.readString(Path.of(envJsonPath)));
            JSONObject a = root.optJSONObject("Authorization");
            if (a == null) {
                return off();
            }
            Mode mode;
            try {
                mode = Mode.valueOf(a.optString("mode", "off").trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("[Auth] Unknown Authorization.mode '{}', using off", a.optString("mode"));
                mode = Mode.OFF;
            }
            String registry = a.optString("validatorRegistry", "").trim();
            if (mode != Mode.OFF && registry.isEmpty()) {
                log.warn("[Auth] Authorization.mode={} but validatorRegistry is empty, using off", mode);
                mode = Mode.OFF;
            }
            Transport transport;
            try {
                transport = Transport.valueOf(a.optString("signTransport", "netty").trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("[Auth] Unknown Authorization.signTransport '{}', using netty", a.optString("signTransport"));
                transport = Transport.NETTY;
            }
            Mode initiatorCheck;
            try {
                initiatorCheck = Mode.valueOf(a.optString("initiatorCheck", "log").trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("[Auth] Unknown Authorization.initiatorCheck '{}', using log", a.optString("initiatorCheck"));
                initiatorCheck = Mode.LOG;
            }
            Mode localExecution;
            try {
                localExecution = Mode.valueOf(a.optString("localExecution", "log").trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                log.warn("[Auth] Unknown Authorization.localExecution '{}', using log", a.optString("localExecution"));
                localExecution = Mode.LOG;
            }
            List<String> allowed = new ArrayList<>();
            JSONArray arr = a.optJSONArray("allowedServices");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "").trim();
                    if (!s.isEmpty()) {
                        allowed.add(s);
                    }
                }
            }
            return new AuthorizationConfig(
                    mode,
                    registry,
                    a.optInt("validatorPort", 8095),
                    Math.max(30, a.optInt("certTtlSeconds", 300)),
                    Math.max(500, a.optInt("signTimeoutMs", 3000)),
                    allowed,
                    transport,
                    a.optString("domainId", "").trim(),
                    initiatorCheck,
                    Math.max(60, a.optInt("initiatorMaxAgeSec", DEFAULT_INITIATOR_MAX_AGE_SEC)),
                    localExecution);
        } catch (Exception e) {
            log.warn("[Auth] Cannot read Authorization config from {}: {}, using off", envJsonPath, e.getMessage());
            return off();
        }
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isEnabled() {
        return mode != Mode.OFF;
    }

    public String getValidatorRegistry() {
        return validatorRegistry;
    }

    public int getValidatorPort() {
        return validatorPort;
    }

    public int getCertTtlSeconds() {
        return certTtlSeconds;
    }

    public int getSignTimeoutMs() {
        return signTimeoutMs;
    }

    /** 不是 Validator 的節點所屬網域（Validator 以鏈上名單為準）；空字串＝未設定 */
    public String getDomainId() {
        return domainId;
    }

    public Transport getSignTransport() {
        return signTransport;
    }

    /**
     * 發起者檢查（env.json Authorization.initiatorCheck，預設 log）：任務要帶發起設備 TPM 簽的發起憑據。
     * 不會比 mode 更嚴（mode=log 時這裡最多是 LOG）。
     */
    public Mode getInitiatorCheck() {
        return initiatorCheck;
    }

    public int getInitiatorMaxAgeSeconds() {
        return initiatorMaxAgeSeconds;
    }

    /**
     * broker 自己執行的任務要不要授權（env.json Authorization.localExecution，預設 log）。
     * broker 分給自己的任務不經過網路，以前完全不檢查；現在和派給別台一樣收集 Validator 簽章、自己驗證。
     * log：只記錄驗證結果，照常執行；enforce：驗證不過就不執行。不會比整體授權（mode）更嚴。
     */
    public Mode getLocalExecution() {
        return localExecution;
    }

    /** 空的代表不限制服務 */
    public List<String> getAllowedServices() {
        return allowedServices;
    }

    @Override
    public String toString() {
        return "mode=" + mode + ", validatorRegistry=" + validatorRegistry + ", validatorPort=" + validatorPort
                + ", certTtlSeconds=" + certTtlSeconds + ", signTimeoutMs=" + signTimeoutMs
                + ", allowedServices=" + allowedServices + ", signTransport=" + signTransport
                + (domainId.isEmpty() ? "" : ", domainId=" + domainId)
                + ", initiatorCheck=" + initiatorCheck + ", initiatorMaxAgeSec=" + initiatorMaxAgeSeconds
                + ", localExecution=" + localExecution;
    }
}
