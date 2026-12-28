package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.gslab.mService.multicast.MulticastController;
import org.gslab.message_hiba.GetBrokerNameMessage;
import org.gslab.message_hiba.GetBrokerNameResponse;
import org.gslab.message_hiba.lowerBrokerScansResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 收不到 multicast 時用 HiBANetwork.brokerHosts 找 broker。 */
class BrokerHostsTest {

    @TempDir
    Path work;

    /** 位址 → 它回答的 broker 位址；不在表裡的連不上 */
    private final Map<String, String> answers = new HashMap<>();

    @BeforeEach
    void setUp() {
        CrossSite.set(CrossSite.disabled());
        HiBAInitial.mandatoryBroker = false;
        HiBANetwork.LOCAL_IP = "10.0.0.9";
        BrokerHosts.setAsker((host, msg) -> {
            if (!answers.containsKey(host)) {
                throw new Exception("Connection refused");
            }
            return msg instanceof GetBrokerNameMessage
                    ? new GetBrokerNameResponse("node-" + host)
                    : new lowerBrokerScansResponse(answers.get(host));
        });
    }

    @AfterEach
    void reset() {
        BrokerHosts.setAsker(null);
        BrokerHosts.setHosts(null);
        CrossSite.set(null);
        HiBAInitial.mandatoryBroker = false;
        HiBANetwork.LOCAL_IP = null;
    }

    @Test
    @DisplayName("讀設定：去掉空白與重複；沒有設定時是空的")
    void loads() throws Exception {
        Path env = Files.writeString(
                work.resolve("a.json"), "{\"HiBANetwork\":{\"brokerHosts\":[\"10.0.0.1\",\" \",\"10.0.0.2 \",\"10.0.0.1\"]}}");
        assertThat(BrokerHosts.load(env.toString())).containsExactly("10.0.0.1", "10.0.0.2");
        Path none = Files.writeString(work.resolve("b.json"), "{\"HiBANetwork\":{}}");
        assertThat(BrokerHosts.load(none.toString())).isEmpty();
        assertThat(BrokerHosts.load(work.resolve("missing.json").toString())).isEmpty();
    }

    @Test
    @DisplayName("清單上的就是 broker")
    void direct() {
        BrokerHosts.setHosts(List.of("10.0.0.1"));
        answers.put("10.0.0.1", "10.0.0.1");
        assertThat(BrokerHosts.find()).isEqualTo(new BrokerHosts.Broker("node-10.0.0.1", "10.0.0.1"));
    }

    @Test
    @DisplayName("清單上的是成員：跟著它的回答找到目前的 broker；第一台關機時問下一台")
    void followsMember() {
        BrokerHosts.setHosts(List.of("10.0.0.1", "10.0.0.2"));
        answers.put("10.0.0.2", "10.0.0.3");
        answers.put("10.0.0.3", "10.0.0.3");
        assertThat(BrokerHosts.find()).isEqualTo(new BrokerHosts.Broker("node-10.0.0.3", "10.0.0.3"));
    }

    @Test
    @DisplayName("成員記得的舊 broker 已經不是 broker 或連不上：不採用")
    void staleAnswer() {
        BrokerHosts.setHosts(List.of("10.0.0.2"));
        answers.put("10.0.0.2", "10.0.0.3");
        assertThat(BrokerHosts.find()).isNull();
        answers.put("10.0.0.3", "10.0.0.4");
        assertThat(BrokerHosts.find()).isNull();
    }

    @Test
    @DisplayName("回答 None、空值、指向本機：不採用；本機在清單裡會略過")
    void badAnswers() {
        BrokerHosts.setHosts(List.of("10.0.0.9", "10.0.0.1"));
        answers.put("10.0.0.9", "10.0.0.9");
        for (String bad : new String[] {"None", "", null, "10.0.0.9"}) {
            answers.put("10.0.0.1", bad);
            assertThat(BrokerHosts.find()).as("answer %s", bad).isNull();
        }
    }

    @Test
    @DisplayName("只當成員：沒設定、mandatoryBroker、CrossSite 上層時不適用；成員不取代現任 broker")
    void memberOnly() {
        BrokerHosts.setHosts(List.of());
        assertThat(BrokerHosts.memberOnly()).isFalse();
        MulticastController.localName = "a-node";
        Map<String, Object> beacon = Map.of("nodeName", "z-node", "score", "0.0");
        assertThat(MulticastController.localOutranks(beacon)).isTrue();
        BrokerHosts.setHosts(List.of("10.0.0.1"));
        assertThat(BrokerHosts.memberOnly()).isTrue();
        assertThat(MulticastController.localOutranks(beacon)).isFalse();
        HiBAInitial.mandatoryBroker = true;
        assertThat(BrokerHosts.memberOnly()).isFalse();
        HiBAInitial.mandatoryBroker = false;
        CrossSite.set(new CrossSite(List.of("203.0.113.5"), Map.of(), 22, 5000, 10));
        assertThat(BrokerHosts.memberOnly()).isFalse();
    }

    @Test
    @DisplayName("送給別台的路徑：Windows 的反斜線換成斜線，Linux 不變")
    void portablePath() {
        assertThat(FileTransferClient.portablePath("files\\NewNode-Win", '\\')).isEqualTo("files/NewNode-Win");
        assertThat(FileTransferClient.portablePath("files/a\\b", '/')).isEqualTo("files/a\\b");
        assertThat(FileTransferClient.portablePath(null, '\\')).isNull();
    }
}
