package org.gslab.sdns;

import io.netty.channel.Channel;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 跨網路連線（第一版：位址寫在 env.json）。
 *
 * <pre>
 * "CrossSite": {
 *     "upperBrokers": ["203.0.113.5"],          // 本站點 broker 要連的上層 broker（公網 IP 或 port forward 位址），依序嘗試
 *     "upperBrokerEks": {"203.0.113.5": "621EB343…"}, // （可省略）上層 broker 的 EK，至少前 16 字；連上的不是這台就斷線
 *     "addressMap": {"192.168.1.62": "203.0.113.5"}, // 對方回報的私有位址 → 本站點連得到的位址
 *     "sshPort": 22,                             // 反向 SSH 通道連上層 broker 用的 port（對方 port forward 不是 22 時改）
 *     "connectTimeoutMs": 5000,                  // 跨網路連線逾時（區網維持 1000）
 *     "wanKeepaliveMisses": 10                   // 跨網路連線幾秒沒有心跳才算斷線（區網維持 3）
 * }
 * </pre>
 *
 * <ul>
 * <li>設定了 {@code upperBrokers} 的節點：在站點內照常用 multicast 選 broker；只有自己一台時也會當 broker
 *     （原本只有根網段可以）；當上 broker 後直接連設定的位址，不用 traceroute 與 accounting server 的 broker 清單。</li>
 * <li>上層回報的私有位址（例如 handleBrokerHost、反向通道的 SSH 位址）會自動對應到實際連上的位址；
 *     其他要寫死的對應放在 {@code addressMap}。</li>
 * <li>{@code upperBrokerEks}：連到這些位址（及其對應後的位址）的所有 TLS 連線，對方都必須是指定的 EK（見 PeerPins）。</li>
 * <li>連到公網位址、設定的上層、對應後位址的連線視為跨網路，使用較長的連線逾時與斷線判定；
 *     上層 broker 看到的下層是公網位址（NAT 外的位址），同樣適用。</li>
 * </ul>
 * 沒有這個區塊時完全不影響原本行為。
 */
@Slf4j
public final class CrossSite {

    public static final int LAN_CONNECT_TIMEOUT_MS = 1000;
    public static final int LAN_KEEPALIVE_MISSES = 3;
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    static final int DEFAULT_WAN_KEEPALIVE_MISSES = 10;

    private static volatile CrossSite current;

    private final List<String> upperBrokers;
    private final Map<String, String> addressMap;
    private final Map<String, String> upperBrokerEks;
    private final Map<String, String> learned = new ConcurrentHashMap<>();
    private final int sshPort;
    private final int connectTimeoutMs;
    private final int wanKeepaliveMisses;

    public CrossSite(
            List<String> upperBrokers,
            Map<String, String> addressMap,
            int sshPort,
            int connectTimeoutMs,
            int wanKeepaliveMisses) {
        this(upperBrokers, addressMap, Map.of(), sshPort, connectTimeoutMs, wanKeepaliveMisses);
    }

    public CrossSite(
            List<String> upperBrokers,
            Map<String, String> addressMap,
            Map<String, String> upperBrokerEks,
            int sshPort,
            int connectTimeoutMs,
            int wanKeepaliveMisses) {
        this.upperBrokers = List.copyOf(upperBrokers);
        this.addressMap = Map.copyOf(addressMap);
        this.upperBrokerEks = Map.copyOf(upperBrokerEks);
        this.sshPort = sshPort;
        this.connectTimeoutMs = Math.max(connectTimeoutMs, LAN_CONNECT_TIMEOUT_MS);
        this.wanKeepaliveMisses = Math.max(wanKeepaliveMisses, LAN_KEEPALIVE_MISSES);
    }

    /** 沒有設定（不影響原本行為） */
    public static CrossSite disabled() {
        return new CrossSite(List.of(), Map.of(), 22, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_WAN_KEEPALIVE_MISSES);
    }

    /** 目前設定（第一次呼叫時讀 ./env.json） */
    public static CrossSite get() {
        CrossSite c = current;
        if (c == null) {
            synchronized (CrossSite.class) {
                if (current == null) {
                    current = load("./env.json");
                }
                c = current;
            }
        }
        return c;
    }

    /** 測試用 */
    static void set(CrossSite c) {
        current = c;
    }

    public static CrossSite load(String envJsonPath) {
        JSONObject block = null;
        try {
            block = new JSONObject(Files.readString(Path.of(envJsonPath))).optJSONObject("CrossSite");
        } catch (Exception e) {
            log.warn("[CrossSite] Cannot read {}: {}", envJsonPath, e.getMessage());
        }
        if (block == null) {
            return disabled();
        }
        List<String> uppers = new ArrayList<>();
        JSONArray arr = block.optJSONArray("upperBrokers");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String h = arr.optString(i, "").trim();
                if (!h.isEmpty()) {
                    uppers.add(h);
                }
            }
        }
        Map<String, String> map = new HashMap<>();
        JSONObject m = block.optJSONObject("addressMap");
        if (m != null) {
            for (String k : m.keySet()) {
                String v = m.optString(k, "").trim();
                if (!k.isBlank() && !v.isEmpty()) {
                    map.put(k.trim(), v);
                }
            }
        }
        Map<String, String> eks = new HashMap<>();
        JSONObject e = block.optJSONObject("upperBrokerEks");
        if (e != null) {
            for (String k : e.keySet()) {
                String v = e.optString(k, "").trim();
                if (k.isBlank()) {
                    continue;
                }
                if (v.length() < org.gslab.security.PeerPins.MIN_PIN_LENGTH) {
                    log.warn("[CrossSite] upperBrokerEks.{} is too short (need at least {} characters), ignored",
                            k, org.gslab.security.PeerPins.MIN_PIN_LENGTH);
                    continue;
                }
                eks.put(k.trim(), v);
            }
        }
        CrossSite c = new CrossSite(
                uppers,
                map,
                eks,
                block.optInt("sshPort", 22),
                block.optInt("connectTimeoutMs", DEFAULT_CONNECT_TIMEOUT_MS),
                block.optInt("wanKeepaliveMisses", DEFAULT_WAN_KEEPALIVE_MISSES));
        if (c.isEnabled()) {
            log.info(
                    "[CrossSite] upperBrokers={}, addressMap={}, upperBrokerEks={}, sshPort={}, connectTimeoutMs={}, "
                            + "wanKeepaliveMisses={}",
                    c.upperBrokers,
                    c.addressMap,
                    c.upperBrokerEks.keySet(),
                    c.sshPort,
                    c.connectTimeoutMs,
                    c.wanKeepaliveMisses);
        }
        return c;
    }

    public boolean isEnabled() {
        return !upperBrokers.isEmpty() || !addressMap.isEmpty();
    }

    /** 本機所在站點要連到設定的上層 broker */
    public boolean hasUpper() {
        return !upperBrokers.isEmpty();
    }

    public List<String> upperBrokers() {
        return upperBrokers;
    }

    /**
     * 連到 host 時對方必須是的 EK（{@code upperBrokerEks}；沒有指定時為 null）。
     * host 可以是設定裡的位址，或它經 {@link #resolve} 對應後實際連的位址。
     */
    public String pinnedEk(String host) {
        if (host == null || upperBrokerEks.isEmpty()) {
            return null;
        }
        String ek = upperBrokerEks.get(host);
        if (ek != null) {
            return ek;
        }
        for (Map.Entry<String, String> en : upperBrokerEks.entrySet()) {
            if (host.equals(resolve(en.getKey()))) {
                return en.getValue();
            }
        }
        return null;
    }

    public int sshPort() {
        return sshPort;
    }

    /** 要連 host 時實際使用的位址：addressMap → 自動學到的對應 → 原位址 */
    public String resolve(String host) {
        if (host == null) {
            return null;
        }
        String mapped = addressMap.get(host);
        if (mapped != null) {
            return mapped;
        }
        mapped = learned.get(host);
        return mapped != null ? mapped : host;
    }

    /**
     * 連上 dialed 之後，對方回報自己的位址是 reported（通常是它的私有 IP）：之後要連 reported 時改連 dialed。
     *
     * @param localIp 本機 IP；reported 和本機在同一個 /24 時不建立對應（避免把本站點的機器導到別處）
     */
    public void learn(String reported, String dialed, String localIp) {
        if (reported == null || dialed == null || reported.isBlank() || reported.equals(dialed)) {
            return;
        }
        if (addressMap.containsKey(reported)) {
            return;
        }
        String reportedPrefix = AcctRole.prefixOf(reported);
        if (reportedPrefix != null && reportedPrefix.equals(AcctRole.prefixOf(localIp))) {
            log.warn(
                    "[CrossSite] Upper broker {} reports address {} in this site's subnet; not mapping it "
                            + "(use a different subnet at each site, or set addressMap)",
                    dialed,
                    reported);
            return;
        }
        String old = learned.put(reported, dialed);
        if (!dialed.equals(old)) {
            log.info("[CrossSite] {} is reachable at {}", reported, dialed);
        }
    }

    /** 是否為跨網路的位址（公網、設定的上層、對應後的位址） */
    public boolean isWan(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        if (upperBrokers.contains(host) || addressMap.containsKey(host) || addressMap.containsValue(host)
                || learned.containsKey(host) || learned.containsValue(host)) {
            return true;
        }
        if (!isIpv4(host)) {
            return !"localhost".equalsIgnoreCase(host); // 網域名稱（例如 DDNS）視為跨網路
        }
        return !isPrivate(host);
    }

    public int connectTimeoutMs(String host) {
        return isWan(host) ? connectTimeoutMs : LAN_CONNECT_TIMEOUT_MS;
    }

    /** 這條連線連續幾秒沒有心跳才算斷線 */
    public int keepaliveMisses(Channel channel) {
        if (channel != null && channel.remoteAddress() instanceof InetSocketAddress a) {
            return keepaliveMisses(a.getHostString());
        }
        return LAN_KEEPALIVE_MISSES;
    }

    public int keepaliveMisses(String host) {
        return isWan(host) ? wanKeepaliveMisses : LAN_KEEPALIVE_MISSES;
    }

    static boolean isIpv4(String s) {
        return s != null && s.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    /** 私有、迴路、link-local、電信商 NAT（100.64/10）位址 */
    static boolean isPrivate(String ip) {
        if (!isIpv4(ip)) {
            return false;
        }
        String[] p = ip.split("\\.");
        int a = Integer.parseInt(p[0]);
        int b = Integer.parseInt(p[1]);
        return a == 10
                || a == 127
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 192 && b == 168)
                || (a == 169 && b == 254)
                || (a == 100 && b >= 64 && b <= 127);
    }
}
