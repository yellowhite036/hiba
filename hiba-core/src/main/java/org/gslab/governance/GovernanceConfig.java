package org.gslab.governance;

import java.nio.file.Files;
import java.nio.file.Path;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;

/**
 * 治理合約（HiBAGovernance）與發起者角色合約（InitiatorRegistry）的位址。
 * <p>
 * 預設值寫在程式裡，跟著 jar 自動更新（節點的 env.json 不會被覆蓋）；env.json 的
 * {@code Governance.address}、{@code Governance.initiatorRegistry} 可以覆寫（測試鏈用）。
 * 位址是空字串＝這個功能沒有啟用：不能投票，也不檢查發起者角色。
 * </p>
 */
@Slf4j
public final class GovernanceConfig {

    /** deploy/besu/deploy_governance.sh 部署（2026-12-14，第二階段：DeviceWallets 錢包表；第一版 0x84918124… 已停用） */
    static final String DEFAULT_GOVERNANCE = "0x9488A2aBe556C4cE76A210A61594DD7867c493B8";
    static final String DEFAULT_INITIATOR_REGISTRY = "0x648EA9615A528Bc2ac192eF315A8498D1C198589";

    private final String governance;
    private final String initiatorRegistry;

    public GovernanceConfig(String governance, String initiatorRegistry) {
        this.governance = clean(governance);
        this.initiatorRegistry = clean(initiatorRegistry);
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
        try {
            if (Files.exists(envFile)) {
                JSONObject g = new JSONObject(Files.readString(envFile)).optJSONObject("Governance");
                if (g != null) {
                    gov = g.optString("address", gov);
                    reg = g.optString("initiatorRegistry", reg);
                }
            }
        } catch (Exception e) {
            log.warn("[Gov] Cannot read Governance from {}: {}", envFile, e.getMessage());
        }
        return new GovernanceConfig(gov, reg);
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

    public boolean governanceEnabled() {
        return !governance.isEmpty();
    }

    public boolean rolesEnabled() {
        return !initiatorRegistry.isEmpty();
    }
}
