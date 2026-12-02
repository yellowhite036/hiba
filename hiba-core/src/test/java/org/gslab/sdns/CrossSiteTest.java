package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 跨網路連線（env.json CrossSite）：設定讀取、位址對應、跨網路判斷、根網段判斷。 */
class CrossSiteTest {

    @TempDir
    Path work;

    @AfterEach
    void reset() {
        CrossSite.set(null);
        HiBAInitial.accountingServer = null;
        HiBANetwork.LOCAL_IP = null;
    }

    @Test
    @DisplayName("沒有 CrossSite 區塊 → 停用，所有位址照舊、區網判斷")
    void disabledWithoutBlock() throws Exception {
        Path env = Files.writeString(work.resolve("env.json"), "{\"HiBANetwork\":{}}");
        CrossSite cs = CrossSite.load(env.toString());
        assertThat(cs.isEnabled()).isFalse();
        assertThat(cs.hasUpper()).isFalse();
        assertThat(cs.resolve("192.168.1.141")).isEqualTo("192.168.1.141");
        assertThat(cs.connectTimeoutMs("192.168.1.141")).isEqualTo(CrossSite.LAN_CONNECT_TIMEOUT_MS);
        assertThat(cs.keepaliveMisses("192.168.1.141")).isEqualTo(CrossSite.LAN_KEEPALIVE_MISSES);
    }

    @Test
    @DisplayName("讀取設定：上層位址、位址對應、SSH port、逾時、斷線判定")
    void loadsBlock() throws Exception {
        Path env = Files.writeString(work.resolve("env.json"), """
                {"CrossSite": {
                    "upperBrokers": ["203.0.113.5", " "],
                    "addressMap": {"192.168.1.62": "203.0.113.5"},
                    "sshPort": 2222,
                    "connectTimeoutMs": 8000,
                    "wanKeepaliveMisses": 15
                }}""");
        CrossSite cs = CrossSite.load(env.toString());
        assertThat(cs.upperBrokers()).containsExactly("203.0.113.5");
        assertThat(cs.hasUpper()).isTrue();
        assertThat(cs.sshPort()).isEqualTo(2222);
        assertThat(cs.resolve("192.168.1.62")).isEqualTo("203.0.113.5");
        assertThat(cs.connectTimeoutMs("203.0.113.5")).isEqualTo(8000);
        assertThat(cs.keepaliveMisses("203.0.113.5")).isEqualTo(15);
    }

    @Test
    @DisplayName("upperBrokerEks：指定上層的 EK（太短的忽略），對應後的位址也適用")
    void pinsUpperBrokerEk() throws Exception {
        String ek = "621EB343".repeat(8);
        Path env = Files.writeString(work.resolve("env.json"), """
                {"CrossSite": {
                    "upperBrokers": ["upper.example.org", "203.0.113.9"],
                    "addressMap": {"upper.example.org": "203.0.113.5"},
                    "upperBrokerEks": {"upper.example.org": "%s", "203.0.113.9": "621EB343"}
                }}""".formatted(ek));
        CrossSite cs = CrossSite.load(env.toString());
        assertThat(cs.pinnedEk("upper.example.org")).isEqualTo(ek);
        assertThat(cs.pinnedEk("203.0.113.5")).isEqualTo(ek); // 實際連的位址
        assertThat(cs.pinnedEk("203.0.113.9")).isNull(); // 只寫 8 字 → 忽略
        assertThat(cs.pinnedEk("192.168.1.141")).isNull();
        assertThat(CrossSite.disabled().pinnedEk("203.0.113.5")).isNull();
    }

    @Test
    @DisplayName("連上上層後，它回報的私有位址自動對應到實際連上的位址")
    void learnsReportedAddress() {
        CrossSite cs = new CrossSite(List.of("203.0.113.5"), Map.of(), 22, 5000, 10);
        cs.learn("192.168.1.141", "203.0.113.5", "192.168.43.20");
        assertThat(cs.resolve("192.168.1.141")).isEqualTo("203.0.113.5");
        assertThat(cs.isWan("192.168.1.141")).isTrue();
        // 其他私有位址不受影響
        assertThat(cs.resolve("192.168.1.173")).isEqualTo("192.168.1.173");
    }

    @Test
    @DisplayName("上層回報的位址和本站點同網段 → 不建立對應（避免把本站點的機器導走）")
    void doesNotLearnSameSubnet() {
        CrossSite cs = new CrossSite(List.of("203.0.113.5"), Map.of(), 22, 5000, 10);
        cs.learn("192.168.1.141", "203.0.113.5", "192.168.1.20");
        assertThat(cs.resolve("192.168.1.141")).isEqualTo("192.168.1.141");
    }

    @Test
    @DisplayName("addressMap 優先於自動學到的對應")
    void staticMapWins() {
        CrossSite cs = new CrossSite(List.of("203.0.113.5"), Map.of("192.168.1.141", "198.51.100.7"), 22, 5000, 10);
        cs.learn("192.168.1.141", "203.0.113.5", "192.168.43.20");
        assertThat(cs.resolve("192.168.1.141")).isEqualTo("198.51.100.7");
    }

    @Test
    @DisplayName("跨網路判斷：公網、網域名稱、設定的上層算跨網路；私有、localhost 不算")
    void wanDetection() {
        CrossSite cs = new CrossSite(List.of("192.168.1.141"), Map.of(), 22, 5000, 10);
        assertThat(cs.isWan("8.8.8.8")).isTrue();
        assertThat(cs.isWan("site-a.example.net")).isTrue();
        assertThat(cs.isWan("192.168.1.141")).isTrue(); // 設定的上層（區網模擬時也用跨網路參數）
        assertThat(cs.isWan("192.168.1.173")).isFalse();
        assertThat(cs.isWan("10.10.2.11")).isFalse();
        assertThat(cs.isWan("localhost")).isFalse();
        assertThat(cs.isWan(null)).isFalse();
        assertThat(cs.keepaliveMisses("8.8.8.8")).isEqualTo(10);
        assertThat(cs.keepaliveMisses("192.168.1.173")).isEqualTo(3);
    }

    @Test
    @DisplayName("私有位址範圍：10/8、172.16/12、192.168/16、127/8、169.254/16、100.64/10")
    void privateRanges() {
        assertThat(CrossSite.isPrivate("10.1.2.3")).isTrue();
        assertThat(CrossSite.isPrivate("172.16.0.1")).isTrue();
        assertThat(CrossSite.isPrivate("172.31.255.1")).isTrue();
        assertThat(CrossSite.isPrivate("172.32.0.1")).isFalse();
        assertThat(CrossSite.isPrivate("192.168.0.1")).isTrue();
        assertThat(CrossSite.isPrivate("100.64.0.1")).isTrue();
        assertThat(CrossSite.isPrivate("100.128.0.1")).isFalse();
        assertThat(CrossSite.isPrivate("203.0.113.5")).isFalse();
        assertThat(CrossSite.isPrivate("example.com")).isFalse();
    }

    @Test
    @DisplayName("設定了上層位址的站點不是根網段（即使和根網段用同一個 /24）")
    void crossSiteIsNeverRootTier() {
        HiBAInitial.accountingServer = "192.168.1.62";
        HiBANetwork.LOCAL_IP = "192.168.1.50";
        CrossSite.set(CrossSite.disabled());
        assertThat(AcctRole.isRootTier()).isTrue();
        CrossSite.set(new CrossSite(List.of("203.0.113.5"), Map.of(), 22, 5000, 10));
        assertThat(AcctRole.isRootTier()).isFalse();
    }

    @Test
    @DisplayName("過小的設定值不會比區網更嚴格")
    void clampsTooSmallValues() {
        CrossSite cs = new CrossSite(List.of("203.0.113.5"), Map.of(), 22, 10, 1);
        assertThat(cs.connectTimeoutMs("203.0.113.5")).isEqualTo(CrossSite.LAN_CONNECT_TIMEOUT_MS);
        assertThat(cs.keepaliveMisses("203.0.113.5")).isEqualTo(CrossSite.LAN_KEEPALIVE_MISSES);
    }
}
