package org.gslab.datasource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本機的外部資料來源（getData 服務）。設定在各節點 env.json 的 {@code DataSources}，節點自動更新不會覆蓋：
 *
 * <pre>
 * "DataSources": {
 *   "erp": { "type": "http", "url": "http://127.0.0.1:8300", "allow": ["/api/", "/export/"] }
 * }
 * </pre>
 *
 * <p>來源名稱會在 HiBA 啟動時當成 {@code dataSource} 資源公告給 broker，其他節點就能以名稱讀取。
 * 只接受連到本機（loopback）的網址：HiBA 讀的是「這台機器上的系統」，要連別台必須明確寫 {@code "allowRemote": true}。
 * 不合法的項目只記 log、略過，不會影響其他來源或 HiBA 啟動。
 */
public final class DataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfig.class);

    public static final String ENV_KEY = "DataSources";
    static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,31}");
    public static final int DEFAULT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_MAX_BYTES = 2 * 1024 * 1024;
    static final List<String> DEFAULT_ALLOW = List.of("/api/");

    /** 一個資料來源。allow 是允許讀取的路徑前綴 */
    public record Source(String name, String type, URI baseUrl, List<String> allow, int timeoutMs, int maxBytes) {}

    private static volatile DataSourceConfig instance;

    private final Map<String, Source> sources;

    private DataSourceConfig(Map<String, Source> sources) {
        this.sources = Collections.unmodifiableMap(sources);
    }

    public static DataSourceConfig empty() {
        return new DataSourceConfig(new LinkedHashMap<>());
    }

    /** 這個節點的設定（第一次呼叫時讀 ./env.json） */
    public static DataSourceConfig get() {
        DataSourceConfig c = instance;
        if (c == null) {
            synchronized (DataSourceConfig.class) {
                if (instance == null) {
                    instance = load("./env.json");
                }
                c = instance;
            }
        }
        return c;
    }

    /** 測試用：直接指定這個節點的設定 */
    static void setForTest(DataSourceConfig c) {
        instance = c;
    }

    public static DataSourceConfig load(String envJsonPath) {
        try {
            JSONObject root = new JSONObject(Files.readString(Path.of(envJsonPath)));
            DataSourceConfig c = parse(root);
            if (!c.sources.isEmpty()) {
                log.info("[DataSource] {} data source(s): {}", c.sources.size(), c.describe());
            }
            return c;
        } catch (Exception e) {
            log.warn("[DataSource] Cannot read {} from {}: {}", ENV_KEY, envJsonPath, e.toString());
            return empty();
        }
    }

    public static DataSourceConfig parse(JSONObject root) {
        Map<String, Source> out = new LinkedHashMap<>();
        JSONObject ds = root == null ? null : root.optJSONObject(ENV_KEY);
        if (ds == null) {
            return new DataSourceConfig(out);
        }
        for (String name : ds.keySet()) {
            if (name.startsWith("//")) {
                continue; // 註解欄位
            }
            JSONObject o = ds.optJSONObject(name);
            String problem = o == null ? "must be an object" : null;
            Source s = null;
            if (problem == null) {
                try {
                    s = parseSource(name, o);
                } catch (IllegalArgumentException e) {
                    problem = e.getMessage();
                }
            }
            if (s == null) {
                log.warn("[DataSource] Ignoring {}.{}: {}", ENV_KEY, name, problem);
                continue;
            }
            out.put(name, s);
        }
        return new DataSourceConfig(out);
    }

    private static Source parseSource(String name, JSONObject o) {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("name must be 1-32 letters, digits, '_', '.', '-'");
        }
        String type = o.optString("type", "http").trim().toLowerCase();
        if (!type.equals("http")) {
            throw new IllegalArgumentException("unsupported type '" + type + "' (only http)");
        }
        String url = o.optString("url", "").trim();
        URI base;
        try {
            base = new URI(url.endsWith("/") ? url.substring(0, url.length() - 1) : url);
        } catch (Exception e) {
            throw new IllegalArgumentException("bad url '" + url + "'");
        }
        String scheme = base.getScheme() == null ? "" : base.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https") || base.getHost() == null) {
            throw new IllegalArgumentException("url must be http(s)://host[:port], got '" + url + "'");
        }
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null) {
            throw new IllegalArgumentException("url must not contain user info, query or fragment");
        }
        if (!isLoopback(base.getHost()) && !o.optBoolean("allowRemote", false)) {
            throw new IllegalArgumentException("url host '" + base.getHost()
                    + "' is not this machine (127.0.0.1/localhost/::1); set \"allowRemote\": true to allow it");
        }
        List<String> allow = new ArrayList<>();
        JSONArray a = o.optJSONArray("allow");
        if (a == null) {
            allow.addAll(DEFAULT_ALLOW);
        } else {
            for (int i = 0; i < a.length(); i++) {
                String p = a.optString(i, "");
                if (!p.startsWith("/") || p.contains("..") || p.contains("?") || p.contains("#") || p.contains("\\")) {
                    throw new IllegalArgumentException("allow entry '" + p + "' must be a path prefix starting with /");
                }
                allow.add(p);
            }
        }
        if (allow.isEmpty()) {
            throw new IllegalArgumentException("allow must not be empty");
        }
        int timeout = clamp(o.optInt("timeoutMs", DEFAULT_TIMEOUT_MS), 1_000, 60_000);
        int maxBytes = clamp(o.optInt("maxBytes", DEFAULT_MAX_BYTES), 1024, 16 * 1024 * 1024);
        return new Source(name, type, base, List.copyOf(allow), timeout, maxBytes);
    }

    static boolean isLoopback(String host) {
        String h = host.toLowerCase();
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h.equals("localhost") || h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")
                || h.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public List<String> names() {
        return new ArrayList<>(sources.keySet());
    }

    public boolean has(String name) {
        return name != null && sources.containsKey(name);
    }

    public Optional<Source> source(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(sources.get(name));
    }

    String describe() {
        StringBuilder b = new StringBuilder();
        sources.values().forEach(s -> {
            if (b.length() > 0) {
                b.append(", ");
            }
            b.append(s.name()).append(" -> ").append(s.baseUrl()).append(' ').append(s.allow());
        });
        return b.toString();
    }
}
