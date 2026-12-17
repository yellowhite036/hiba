package org.gslab.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.gslab.authorization.ValidatorRegistryClient.Validator;
import org.gslab.authorization.ValidatorRegistryClient.ValidatorSet;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ServicePolicyTest {

    /** 和 deploy_policy.sh 的預設相同 */
    static ServicePolicy.Snapshot defaults(long version) {
        return ServicePolicy.build(version,
                List.of("BlockchainFileIntegrity", "getFile", "getModel", "trainDeepModel", "BlockchainFileProtect", "NTP",
                        "InitializeDevice"),
                List.of(0, 1, 1, 2, 2, 3, 3),
                List.of(1, 1, 2, 2), List.of(2, 2, 3, 3), List.of(0, 0, 0, 1), 600);
    }

    @Test
    @DisplayName("門檻：floor(n×num/den)+1，5 台時過半數 3、BFT 4；不會超過 n")
    void rule() {
        ServicePolicy.Rule majority = new ServicePolicy.Rule(1, 2, 0);
        ServicePolicy.Rule bft = new ServicePolicy.Rule(2, 3, 0);
        assertThat(majority.required(5)).isEqualTo(3);
        assertThat(bft.required(5)).isEqualTo(4);
        assertThat(bft.required(4)).isEqualTo(3);
        assertThat(bft.required(1)).isEqualTo(1);
        assertThat(bft.required(0)).isZero();
        assertThat(new ServicePolicy.Rule(254, 255, 0).required(3)).isEqualTo(3);
    }

    @Test
    @DisplayName("等級：登記的照表；沒有登記的一律 L3")
    void levels() {
        ServicePolicy.Snapshot s = defaults(1);
        assertThat(s.levelOf("getFile").level()).isEqualTo(1);
        assertThat(s.levelOf("getFile").listed()).isTrue();
        assertThat(s.levelOf("InitializeDevice").rule().reviewers()).isEqualTo(1);
        ServicePolicy.Level unknown = s.levelOf("rm-rf");
        assertThat(unknown.level()).isEqualTo(3);
        assertThat(unknown.listed()).isFalse();
        assertThat(unknown.label()).isEqualTo("L3 (not listed)");
        assertThat(s.levelOf(null).level()).isEqualTo(3);

        JSONObject j = s.toJson();
        assertThat(j.getJSONObject("services").getInt("NTP")).isEqualTo(3);
        assertThat(j.getJSONArray("rules").getJSONObject(2).getInt("requiredOf5")).isEqualTo(4);
        assertThat(j.getLong("reviewTimeoutSec")).isEqualTo(600);
    }

    @Test
    @DisplayName("讀到格式不對的政策就不用（等級超出範圍、規則數不對、分母為 0）")
    void rejectsMalformed() {
        assertThatThrownBy(() -> ServicePolicy.build(1, List.of("x"), List.of(4),
                List.of(1, 1, 2, 2), List.of(2, 2, 3, 3), List.of(0, 0, 0, 1), 600)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServicePolicy.build(1, List.of(), List.of(),
                List.of(1, 1, 2), List.of(2, 2, 3), List.of(0, 0, 0), 600)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ServicePolicy.build(1, List.of(), List.of(),
                List.of(1, 1, 2, 2), List.of(2, 0, 3, 3), List.of(0, 0, 0, 1), 600)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("快取 30 秒；鏈連不上時沿用最後一次的結果（最多 24 小時），從沒讀到過就是 empty")
    void cache() {
        AtomicLong now = new AtomicLong(1_000_000);
        AtomicInteger calls = new AtomicInteger();
        AtomicLong version = new AtomicLong(1);
        boolean[] up = {false};
        ServicePolicy p = new ServicePolicy(() -> {
            calls.incrementAndGet();
            return up[0] ? Optional.of(defaults(version.get())) : Optional.empty();
        }, now::get, "test");

        assertThat(p.current()).isEmpty();
        up[0] = true;
        assertThat(p.current().get().version()).isEqualTo(1L);
        int after = calls.get();
        now.addAndGet(10_000);
        version.set(2);
        assertThat(p.current().get().version()).isEqualTo(1L); // 快取中
        assertThat(calls.get()).isEqualTo(after);
        now.addAndGet(25_000);
        assertThat(p.current().get().version()).isEqualTo(2L);

        up[0] = false;
        now.addAndGet(3_600_000);
        assertThat(p.current().get().version()).isEqualTo(2L); // 沿用
        now.addAndGet(ServicePolicy.STALE_LIMIT_MS);
        assertThat(p.current()).isEmpty();
    }

    static ValidatorSet fiveValidators() {
        Map<String, Validator> active = new LinkedHashMap<>();
        for (int i = 1; i <= 5; i++) {
            active.put("EK" + i, new Validator("EK" + i, "default", ""));
        }
        return new ValidatorSet(1, 3, active, System.currentTimeMillis());
    }

    @Test
    @DisplayName("依政策評估收到的簽章：L1 3/5 夠、L2 要 4/5、L3 簽章夠也要等人工核准")
    void outcome() {
        ServicePolicy.Snapshot s = defaults(7);
        ValidatorSet set = fiveValidators();

        JSONObject l1 = AuthorizationService.policyOutcome(s.levelOf("getFile"), Map.of("default", 3), set);
        assertThat(l1.getString("outcome")).isEqualTo("pass");
        assertThat(l1.getString("need")).isEqualTo("default 3/5");
        assertThat(l1.getLong("policyVersion")).isEqualTo(7);
        assertThat(l1.getString("mode")).isEqualTo("log");

        JSONObject l2 = AuthorizationService.policyOutcome(s.levelOf("trainDeepModel"), Map.of("default", 3), set);
        assertThat(l2.getString("outcome")).isEqualTo("insufficient");
        assertThat(l2.getString("need")).isEqualTo("default 4/5");
        assertThat(AuthorizationService.policyOutcome(s.levelOf("trainDeepModel"), Map.of("default", 4), set)
                .getString("outcome")).isEqualTo("pass");

        JSONObject l3 = AuthorizationService.policyOutcome(s.levelOf("NTP"), Map.of("default", 5), set);
        assertThat(l3.getString("outcome")).isEqualTo("review");
        assertThat(l3.getInt("reviewers")).isEqualTo(1);
        JSONObject unlisted = AuthorizationService.policyOutcome(s.levelOf("newService"), Map.of("default", 5), set);
        assertThat(unlisted.getBoolean("listed")).isFalse();
        assertThat(unlisted.getString("outcome")).isEqualTo("review");
    }
}
