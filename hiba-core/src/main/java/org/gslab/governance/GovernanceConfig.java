package org.gslab.governance;

import java.nio.file.Files;
import java.nio.file.Path;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;

/**
 * 治理合約（HiBAGovernance）、發起者角色合約（InitiatorRegistry）與任務安全政策合約（ServicePolicy）的位址。
 * <p>
 * 預設值寫在程式裡，跟著 jar 自動更新（節點的 env.json 不會被覆蓋）；env.json 的
 * {@code Governance.address}、{@code Governance.initiatorRegistry}、{@code Governance.servicePolicy} 可以覆寫（測試鏈用）。
 * 位址是空字串＝這個功能沒有啟用：不能投票、不檢查發起者角色、不查服務等級。
 * </p>
 */
@Slf4j
public final class GovernanceConfig {

    /** deploy/besu/deploy_governance.sh 部署（2026-12-14，第二階段：DeviceWallets 錢包表；第一版 0x84918124… 已停用） */
    static final String DEFAULT_GOVERNANCE = "0x9488A2aBe556C4cE76A210A61594DD7867c493B8";
    static final String DEFAULT_INITIATOR_REGISTRY = "0x648EA9615A528Bc2ac192eF315A8498D1C198589";
    /** deploy/besu/deploy_policy.sh 部署（2026-12-16，第 2b 階段：任務安全等級，只能由治理合約修改） */
    static final String DEFAULT_SERVICE_POLICY = "0x5F23253A89fDDde5C131Fb7ac9FB077eEE9D9D28";

    private final String governance;
    private final String initiatorRegistry;
    private final String servicePolicy;

    public GovernanceConfig(String governance, String initiatorRegistry) {
        this(governance, initiatorRegistry, "");
    }

    public GovernanceConfig(String governance, String initiatorRegistry, String servicePolicy) {
        this.governance = clean(governance);
        this.initiatorRegistry = clean(initiatorRegistry);
        this.servicePolicy = clean(servicePolicy);
    }

    private static volatile GovernanceConfig loaded;

    /** 讀 ./env.json 一次 */
    public static GovernanceConfig get() {
        GovernanceConfig c = loaded;
        if (c == null) {
            synchronized (GovernanceConfig.class) {
                c = loaded;
                if (c == null) {
                    c = load(Path.of("./env.json"));
                    loaded = c;
                }
            }
        }
        return c;
    }

    static GovernanceConfig load(Path envFile) {
        String gov = DEFAULT_GOVERNANCE;
        String reg = DEFAULT_INITIATOR_REGISTRY;
        String policy = DEFAULT_SERVICE_POLICY;
        try {
            if (Files.exists(envFile)) {
                JSONObject g = new JSONObject(Files.readString(envFile)).optJSONObject("Governance");
                if (g != null) {
                    gov = g.optString("address", gov);
                    reg = g.optString("initiatorRegistry", reg);
                    policy = g.optString("servicePolicy", policy);
                }
            }
        } catch (Exception e) {
            log.warn("[Gov] Cannot read Governance from {}: {}", envFile, e.getMessage());
        }
        return new GovernanceConfig(gov, reg, policy);
    }

    private static String clean(String address) {
        String a = address == null ? "" : address.trim();
        if (!a.isEmpty() && !a.matches("0x[0-9a-fA-F]{40}")) {
            log.warn("[Gov] Ignoring invalid contract address '{}'", a);
            return "";
        }
        return a;
    }

    public String getGovernance() {
        return governance;
    }

    public String getInitiatorRegistry() {
        return initiatorRegistry;
    }

    public String getServicePolicy() {
        return servicePolicy;
    }

    public boolean policyEnabled() {
        return !servicePolicy.isEmpty();
    }

    public boolean governanceEnabled() {
        return !governance.isEmpty();
    }

    public boolean rolesEnabled() {
        return !initiatorRegistry.isEmpty();
    }
}
