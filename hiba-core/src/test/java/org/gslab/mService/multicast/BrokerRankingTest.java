package org.gslab.mService.multicast;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.gslab.sdns.HiBANetwork;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** broker 排名：選舉、兩個 broker 比較、重啟回來時接手，三處用同一套規則 */
class BrokerRankingTest {

    private final String savedName = MulticastController.localName;
    private final float savedScore = HiBANetwork.localScore;

    @AfterEach
    void restore() {
        MulticastController.localName = savedName;
        HiBANetwork.localScore = savedScore;
        MulticastController.takeOutrankedBroker();
    }

    private static Map<String, Object> beacon(String name, String score) {
        Map<String, Object> m = new HashMap<>();
        m.put("mode", "brokerBroadcast");
        m.put("nodeName", name);
        m.put("ip", "192.168.1.141");
        m.put("score", score);
        m.put("mandatory", "false");
        return m;
    }

    @Test
    @DisplayName("選舉：分數高的優先；分數相同時名稱小的優先，和放進 Map 的順序無關")
    void bestCandidateIsDeterministic() {
        for (List<String> order : List.of(
                List.of("NewNode-205", "NewNode-173", "NewNode-141"),
                List.of("NewNode-141", "NewNode-205", "NewNode-173"),
                List.of("NewNode-173", "NewNode-141", "NewNode-205"))) {
            Map<String, Float> tie = new LinkedHashMap<>();
            order.forEach(n -> tie.put(n, 0f));
            assertThat(MulticastController.bestCandidate(tie)).isEqualTo("NewNode-141");

            Map<String, Float> scored = new LinkedHashMap<>(tie);
            scored.put("NewNode-173", 1f);
            assertThat(MulticastController.bestCandidate(scored)).isEqualTo("NewNode-173");
        }
        assertThat(MulticastController.bestCandidate(Map.of())).isNull();
    }

    @Test
    @DisplayName("兩個 broker 比較：任兩個節點剛好一個贏，且和選舉的結果一致")
    void comparisonAgreesWithElection() {
        String[] names = {"NewNode-11", "NewNode-12", "NewNode-141", "NewNode-173", "NewNode-205"};
        float[] scores = {0, 0, 0, 1, 0};
        for (int i = 0; i < names.length; i++) {
            for (int j = 0; j < names.length; j++) {
                if (i == j) {
                    continue;
                }
                boolean jWins = MulticastController.otherBrokerWins(false, scores[i], names[i], false, scores[j], names[j]);
                boolean iWins = MulticastController.otherBrokerWins(false, scores[j], names[j], false, scores[i], names[i]);
                assertThat(jWins).isNotEqualTo(iWins);
                Map<String, Float> pair = new HashMap<>();
                pair.put(names[i], scores[i]);
                pair.put(names[j], scores[j]);
                assertThat(MulticastController.bestCandidate(pair)).isEqualTo(jWins ? names[j] : names[i]);
            }
        }
    }

    @Test
    @DisplayName("重啟回來：排名比現任 broker 高就接手，低就加入")
    void rejoiningNodeTakesOverOnlyWhenItOutranks() {
        MulticastController.localName = "NewNode-173";
        HiBANetwork.localScore = 1f;
        assertThat(MulticastController.localOutranks(beacon("NewNode-141", "0.0"))).isTrue();

        HiBANetwork.localScore = 0f; // 分數相同：名稱小的 141 排前面
        assertThat(MulticastController.localOutranks(beacon("NewNode-141", "0.0"))).isFalse();

        MulticastController.localName = "NewNode-11";
        assertThat(MulticastController.localOutranks(beacon("NewNode-12", "0.0"))).isTrue();

        Map<String, Object> mandatory = beacon("NewNode-205", "0.0");
        mandatory.put("mandatory", "true");
        assertThat(MulticastController.localOutranks(mandatory)).isFalse();
    }

    @Test
    @DisplayName("信標不完整、或是自己的信標 → 照舊加入，不接手")
    void incompleteBeaconsAreNotTakenOver() {
        MulticastController.localName = "NewNode-173";
        HiBANetwork.localScore = 5f;
        Map<String, Object> noScore = beacon("NewNode-141", "0");
        noScore.remove("score");
        assertThat(MulticastController.localOutranks(noScore)).isFalse();
        assertThat(MulticastController.localOutranks(beacon("NewNode-141", "abc"))).isFalse();
        assertThat(MulticastController.localOutranks(beacon("NewNode-173", "0"))).isFalse();
    }

    @Test
    @DisplayName("聽到排名較低的 broker：只用一次，取出後清除")
    void outrankedBrokerIsTakenOnce() {
        MulticastController.noteOutrankedBroker("NewNode-141");
        assertThat(MulticastController.takeOutrankedBroker()).isEqualTo("NewNode-141");
        assertThat(MulticastController.takeOutrankedBroker()).isNull();
    }

    @Test
    @DisplayName("env.json brokerPriority：讀得到就用，沒有、格式錯、超出範圍時為 0")
    void brokerPriorityFromEnvJson(@TempDir Path dir) throws Exception {
        Path env = dir.resolve("env.json");
        Files.writeString(env, "{\"HiBANetwork\": {\"nodeName\": \"NewNode-173\", \"brokerPriority\": 1}}");
        assertThat(MulticastController.brokerPriority(env.toString())).isEqualTo(1);
        Files.writeString(env, "{\"HiBANetwork\": {\"nodeName\": \"NewNode-141\"}}");
        assertThat(MulticastController.brokerPriority(env.toString())).isZero();
        Files.writeString(env, "{\"HiBANetwork\": {\"brokerPriority\": 1000}}");
        assertThat(MulticastController.brokerPriority(env.toString())).isZero();
        assertThat(MulticastController.brokerPriority(dir.resolve("missing.json").toString())).isZero();
    }

    @Test
    @DisplayName("優先權一定比 CPU 分數重要；同優先權時才比 CPU 分數")
    void priorityOutweighsCpuScore() {
        float entry = MulticastController.electionScore(1, 0f);
        float fastCpu = MulticastController.electionScore(0, 123456.7f);
        assertThat(entry).isGreaterThan(fastCpu);
        assertThat(MulticastController.electionScore(0, 2f)).isGreaterThan(MulticastController.electionScore(0, 1f));
        assertThat(MulticastController.electionScore(2, 0f)).isGreaterThan(MulticastController.electionScore(1, 999_999f));

        Map<String, Float> scores = new HashMap<>();
        scores.put("NewNode-141", MulticastController.electionScore(0, 0f));
        scores.put("NewNode-173", entry);
        scores.put("NewNode-205", MulticastController.electionScore(0, 0f));
        assertThat(MulticastController.bestCandidate(scores)).isEqualTo("NewNode-173");

        // 信標裡的分數是字串，要能原樣解析回來比較
        MulticastController.localName = "NewNode-173";
        HiBANetwork.localScore = entry;
        assertThat(MulticastController.localOutranks(beacon("NewNode-141", String.valueOf(fastCpu)))).isTrue();
        assertThat(String.valueOf(MulticastController.electionScore(MulticastController.MAX_PRIORITY, 0f)))
                .doesNotContain(",", "=", " ");
    }
}
