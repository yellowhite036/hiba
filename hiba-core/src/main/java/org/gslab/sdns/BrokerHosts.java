package org.gslab.sdns;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.gslab.message_hiba.GetBrokerNameMessage;
import org.gslab.message_hiba.GetBrokerNameResponse;
import org.gslab.message_hiba.Message;
import org.gslab.message_hiba.lowerBrokerScansMessage;
import org.gslab.message_hiba.lowerBrokerScansResponse;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 收不到 multicast 的節點（例如部分 Wi-Fi、擋 multicast 的公司網路）怎麼找到 broker。
 *
 * <pre>
 * "HiBANetwork": { "brokerHosts": ["192.168.1.173", "192.168.1.141"] }   // 同一個區域網路內的節點，依序詢問
 * </pre>
 *
 * <ul>
 * <li>清單上不必是 broker：每台都會回答「我就是 broker」或「我的 broker 是誰」，回答的位址再直接確認一次，
 *     所以 broker 換人後仍找得到。列兩台以上，其中一台關機時才問得到別台。</li>
 * <li>設定了清單的節點只當成員：不發 init 廣播、不參加選舉、不會因為沒人回應就自己當 broker。
 *     聽得到 broker 信標時也會照常加入。</li>
 * <li>詢問走和其他節點訊息相同的連線（channelTls、TPM 簽章），對方必須是已登記的設備。</li>
 * <li>設定了 {@code mandatoryBroker} 或 {@code CrossSite.upperBrokers}（本機要當 broker）時不使用這份清單。</li>
 * </ul>
 * 沒有設定時完全不影響原本行為。
 */
@Slf4j
public final class BrokerHosts {

    /** 送一則訊息給 host 並等回覆（HiBANetwork.sendMessage） */
    public interface Asker {
        Object ask(String host, Message message) throws Exception;
    }

    public record Broker(String name, String ip) {}

    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})(\\.\\d{1,3}){3}");
    /** 找不到時多久寫一次 log */
    private static final long LOG_EVERY_MS = 60_000L;

    private static volatile List<String> hosts;
    private static volatile Asker asker;
    private static volatile long lastLog = 0;

    private BrokerHosts() {}

    static void setAsker(Asker a) {
        asker = a;
    }

    /** 測試用 */
    static void setHosts(List<String> h) {
        hosts = h;
    }

    static List<String> hosts() {
        List<String> h = hosts;
        if (h == null) {
            synchronized (BrokerHosts.class) {
                if (hosts == null) {
                    hosts = load("./env.json");
                    if (!hosts.isEmpty()) {
                        log.info("[BrokerHosts] {} (member only: {})", hosts, memberOnly(hosts));
                    }
                }
                h = hosts;
            }
        }
        return h;
    }

    static List<String> load(String envJsonPath) {
        Set<String> out = new LinkedHashSet<>();
        try {
            JSONObject net = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("HiBANetwork");
            JSONArray arr = net == null ? null : net.optJSONArray("brokerHosts");
            for (int i = 0; arr != null && i < arr.length(); i++) {
                String h = arr.optString(i, "").trim();
                if (!h.isEmpty()) {
                    out.add(h);
                }
            }
        } catch (Exception e) {
            log.warn("[BrokerHosts] Cannot read {}: {}", envJsonPath, e.getMessage());
        }
        return List.copyOf(out);
    }

    /** 本機只當成員，用清單找 broker */
    public static boolean memberOnly() {
        return memberOnly(hosts());
    }

    private static boolean memberOnly(List<String> h) {
        return !h.isEmpty() && !HiBAInitial.mandatoryBroker && !CrossSite.get().hasUpper();
    }

    /** 依序詢問清單上的節點，找出目前的 broker；都問不到時回傳 null */
    public static Broker find() {
        Asker a = asker;
        if (a == null) {
            return null;
        }
        List<String> problems = new ArrayList<>();
        Set<String> asked = new LinkedHashSet<>();
        for (String host : hosts()) {
            // 本機的位址也可以留在清單裡（每台用同一份設定）
            if (host.equals(HiBANetwork.LOCAL_IP) || !asked.add(host)) {
                continue;
            }
            try {
                String ip = brokerOf(a, host);
                if (ip == null) {
                    problems.add(host + " has no broker now");
                    continue;
                }
                // 回答的是別台：可能是它記得的舊 broker，直接問那台是不是真的是 broker
                if (!ip.equals(host) && !ip.equals(brokerOf(a, ip))) {
                    problems.add(host + " points to " + ip + ", which is not a broker");
                    continue;
                }
                if (ip.equals(HiBANetwork.LOCAL_IP)) {
                    problems.add(host + " points to this node");
                    continue;
                }
                Object name = a.ask(ip, new GetBrokerNameMessage());
                if (name instanceof GetBrokerNameResponse r && r.getName() != null && !r.getName().isBlank()) {
                    return new Broker(r.getName(), ip);
                }
                problems.add(ip + " did not answer its name");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                problems.add(host + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        long now = System.currentTimeMillis();
        if (now - lastLog >= LOG_EVERY_MS) {
            lastLog = now;
            log.warn("[BrokerHosts] No broker found, still trying: {}", problems);
        }
        return null;
    }

    /** host 回答的 broker 位址；沒有回答、不是 IP 時為 null */
    private static String brokerOf(Asker a, String host) throws Exception {
        Object reply = a.ask(host, new lowerBrokerScansMessage());
        if (!(reply instanceof lowerBrokerScansResponse r) || r.getBrokerAddress() == null) {
            return null;
        }
        String ip = r.getBrokerAddress().trim();
        return IPV4.matcher(ip).matches() ? ip : null;
    }
}
