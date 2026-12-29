package org.gslab.security;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;

/**
 * 發布 AI 模型設定（網址、API key、模型）給所有裝了 AI 的節點。平常用 {@code hiba_dist/ai_key.sh}。
 *
 * <pre>
 *   SettingTool status  [--peer 位址] [--env env.json]
 *   SettingTool publish --key 管理員私鑰檔 [--group default] [--only 名稱,名稱] [--stdin]
 *   SettingTool undo    --key 管理員私鑰檔 [--group default]
 * </pre>
 * API key 只從終端機（或 --stdin）讀，不放在參數裡，也不會印出來。
 */
public final class SettingTool {

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build(); // 預設不跟隨轉址
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private String peer = "127.0.0.1:8092";
    private Path env = Path.of("env.json");
    private Path keyFile;
    private String group = "default";
    private List<String> only = List.of();
    private BufferedReader stdin;

    private final List<String> trusted;
    private final Function<String, Optional<PublicKey>> testKeys; // 測試用；null＝查鏈

    SettingTool(List<String> trusted, Function<String, Optional<PublicKey>> testKeys, BufferedReader stdin) {
        this.trusted = trusted;
        this.testKeys = testKeys;
        this.stdin = stdin;
    }

    public static void main(String[] args) {
        int rc;
        try {
            rc = new SettingTool(JarSignature.TRUSTED_SIGNERS, null, null).run(args);
        } catch (Stop e) {
            System.out.println("  ✘ " + e.getMessage());
            rc = 1;
        } catch (Exception e) {
            System.out.println("  ✘ " + e.getClass().getSimpleName() + ": " + e.getMessage());
            rc = 1;
        }
        System.exit(rc);
    }

    /** 給使用者看的錯誤 */
    static final class Stop extends RuntimeException {
        Stop(String m) {
            super(m);
        }
    }

    int run(String... a) throws Exception {
        if (a.length == 0) {
            throw new Stop("用法：SettingTool status|publish|undo [選項]");
        }
        for (int i = 1; i < a.length; i++) {
            if (a[i].equals("--stdin")) {
                stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                continue;
            }
            if (i + 1 >= a.length) {
                throw new Stop("選項 " + a[i] + " 少了值");
            }
            String v = a[++i];
            switch (a[i - 1]) {
                case "--peer" -> peer = v.contains(":") ? v : v + ":8092";
                case "--env" -> env = Path.of(v);
                case "--key" -> keyFile = Path.of(v);
                case "--group" -> group = v;
                case "--only" -> only = List.of(v.split(","));
                default -> throw new Stop("不認得的選項 " + a[i - 1]);
            }
        }
        return switch (a[0]) {
            case "status" -> status();
            case "publish" -> publish();
            case "undo" -> undo();
            default -> throw new Stop("不認得的動作 " + a[0]);
        };
    }

    // ============ 動作 ============

    private int status() throws Exception {
        JSONObject state = fetch();
        JSONObject latest = latest(state);
        System.out.println(latest == null ? "  還沒有發布過設定（群組 " + group + "）"
                : "  最新：" + time(latest.getLong("signedAt")) + (latest.getLong("undo") > 0 ? "（取消上一份，換回之前的設定）" : ""));
        for (JSONObject n : verifiedNodes(state)) {
            System.out.printf("  %-14s %s%n", n.getString("name"), describe(n));
        }
        return 0;
    }

    private int publish() throws Exception {
        Credentials admin = admin();
        List<JSONObject> to = new ArrayList<>();
        JSONObject state = fetch();
        for (JSONObject n : verifiedNodes(state)) {
            if (!n.getString("state").equals("no-ai") && !n.getString("state").equals("starting")
                    && (only.isEmpty() || only.contains(n.getString("name")))) {
                to.add(n);
            }
        }
        if (to.isEmpty()) {
            throw new Stop("群組 " + group + " 沒有裝了 AI 的節點（剛換版的話，等 2 分鐘再試）");
        }
        System.out.println("  會更新：" + String.join("、", to.stream().map(n -> n.getString("name")).toList()));
        if (!only.isEmpty()) {
            for (String o : only) {
                if (to.stream().noneMatch(n -> n.getString("name").equals(o))) {
                    throw new Stop("找不到節點 " + o + "，或它沒有裝 AI");
                }
            }
        }
        JSONObject v = askModel();
        long at = nextTime(state);
        send(SharedSetting.create(SharedSetting.AI_MODEL, group, v, 0, to, admin, at));
        System.out.println("  ✔ 已簽章並送出（" + time(at) + "），等節點套用…");
        return waitFor(to, at);
    }

    private int undo() throws Exception {
        Credentials admin = admin();
        JSONObject state = fetch();
        JSONObject latest = latest(state);
        if (latest == null || latest.getLong("undo") > 0) {
            throw new Stop("沒有可以取消的設定");
        }
        long at = nextTime(state);
        long undone = latest.getLong("signedAt");
        send(SharedSetting.create(SharedSetting.AI_MODEL, group, new JSONObject(), undone, List.of(), admin, at));
        System.out.println("  ✔ 已取消 " + time(undone) + " 的設定，節點會在幾分鐘內換回之前的");
        return 0;
    }

    private int waitFor(List<JSONObject> to, long at) throws Exception {
        List<String> left = new ArrayList<>(to.stream().map(n -> n.getString("ek")).toList());
        for (int i = 0; i < 36 && !left.isEmpty(); i++) {
            Thread.sleep(5000);
            for (Object o : fetch().getJSONArray("nodes")) {
                JSONObject n = (JSONObject) o;
                if (left.contains(n.getString("ek")) && n.getLong("active") == at) {
                    left.remove(n.getString("ek"));
                    System.out.println("  ✔ " + n.getString("name") + " 已套用");
                }
            }
        }
        for (JSONObject n : to) {
            if (left.contains(n.getString("ek"))) {
                System.out.println("  ⚠ " + n.getString("name") + " 還沒回報；如果它離線，上線後會自己補拿");
            }
        }
        return 0;
    }

    // ============ 讀節點與鏈 ============

    private JSONObject fetch() throws IOException, InterruptedException {
        HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create("http://" + peer + "/api/settings"))
                .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new Stop(peer + " 還沒有提供共用設定（HTTP " + r.statusCode() + "）；剛啟動的話等 1 分鐘再試");
        }
        return new JSONObject(r.body());
    }

    private void send(JSONObject setting) throws IOException, InterruptedException {
        String body = new JSONObject().put("nodes", new JSONArray()).put("settings", new JSONArray().put(setting)).toString();
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create("http://" + peer + "/api/settings"))
                    .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) {
                JSONObject now = latest(fetch());
                if (now != null && now.getLong("signedAt") == setting.getLong("signedAt")) {
                    return;
                }
                throw new Stop(peer + " 沒有接受這份設定（看它的 hiba.log 裡的 [Settings]）");
            }
            Thread.sleep(2000);
        }
        throw new Stop(peer + " 忙碌中，沒有送出，請再試一次");
    }

    /** 這個群組裡、鏈上仍有效而且 TPM 簽章正確的節點。這裡自己查鏈，不相信 peer 的說法 */
    private List<JSONObject> verifiedNodes(JSONObject state) throws IOException {
        if (testKeys != null) {
            return verifiedNodes(state, testKeys);
        }
        JSONObject e = new JSONObject(Files.readString(env));
        JSONObject chain = e.getJSONObject("Blockchain");
        try (Web3BlockchainService service = new Web3BlockchainService.Builder()
                .rpcUrl(chain.getString("rpcURL"))
                .networkId(chain.getString("networkID"))
                .contractAddress(e.getJSONObject("BlockchainTPMRegistry").getString("contractAddress"))
                .build()) {
            return verifiedNodes(state, ek -> {
                Optional<PublicKey> key = service.getPublicKey(ek);
                if (!service.isChainAvailable()) {
                    throw new Stop("連不到區塊鏈，不能確認節點身分");
                }
                return key;
            });
        }
    }

    private List<JSONObject> verifiedNodes(JSONObject state, Function<String, Optional<PublicKey>> keys) {
        List<JSONObject> out = new ArrayList<>();
        for (Object o : state.getJSONArray("nodes")) {
            JSONObject n = (JSONObject) o;
            if (!group.equals(n.optString("group"))) {
                continue;
            }
            Optional<PublicKey> key = keys.apply(n.getString("ek"));
            String bad = key.isEmpty() ? "沒有在鏈上註冊或已撤銷"
                    : SharedSetting.checkAnnouncement(n, key.get(), System.currentTimeMillis());
            if (bad != null) {
                System.out.println("  ⚠ 略過 " + n.optString("name").replaceAll("\\p{Cntrl}", "?") + "：" + bad);
            } else {
                out.add(n);
            }
        }
        out.sort(Comparator.comparing(n -> n.getString("name")));
        return out;
    }

    private JSONObject latest(JSONObject state) {
        for (Object o : state.getJSONArray("settings")) {
            JSONObject s = (JSONObject) o;
            if (SharedSetting.AI_MODEL.equals(s.optString("name")) && group.equals(s.optString("group"))) {
                String bad = SharedSetting.checkSetting(s, trusted, System.currentTimeMillis());
                if (bad != null) {
                    throw new Stop("目前的設定簽章不正確：" + bad);
                }
                return s;
            }
        }
        return null;
    }

    private long nextTime(JSONObject state) {
        JSONObject latest = latest(state);
        return Math.max(System.currentTimeMillis(), latest == null ? 0 : latest.getLong("signedAt") + 1);
    }

    private Credentials admin() throws IOException {
        if (keyFile == null || !Files.isReadable(keyFile)) {
            throw new Stop("讀不到管理員私鑰 " + keyFile + "（要用 sudo，或插上放私鑰的 USB 後用 --key 指定）");
        }
        Credentials c = JarSignature.readKey(keyFile);
        if (trusted.stream().noneMatch(t -> t.equalsIgnoreCase(c.getAddress()))) {
            throw new Stop("這把私鑰不是節點信任的管理員私鑰");
        }
        return c;
    }

    // ============ 詢問模型 ============

    private JSONObject askModel() throws IOException {
        while (true) {
            String url = ask("  模型網址（例如 https://主機/v1，直接按 Enter 取消）：", false).replaceAll("/+$", "");
            if (url.isEmpty()) {
                throw new Stop("已取消，沒有修改任何節點");
            }
            String bad = badUrl(url);
            if (bad != null) {
                System.out.println("  ✘ " + bad);
                stopIfStdin();
                continue;
            }
            String key = ask("  API 金鑰（貼上後不會顯示）：", true);
            if (key.isEmpty() || !key.chars().allMatch(c -> c > 32 && c < 127)) {
                System.out.println("  ✘ 金鑰是空的或含有不正確的字元");
                stopIfStdin();
                continue;
            }
            String model = chooseModel(url, key);
            if (model == null) {
                stopIfStdin();
                continue;
            }
            String err = tryModel(url, key, model);
            if (err == null) {
                System.out.println("  ✔ 模型有回應：" + model);
                return new JSONObject().put("url", url).put("key", key).put("model", model);
            }
            System.out.println("  ✘ " + err + "。請重新輸入");
            stopIfStdin();
        }
    }

    private void stopIfStdin() {
        if (stdin != null) {
            throw new Stop("沒有修改任何節點");
        }
    }

    private String chooseModel(String url, String key) throws IOException {
        List<String> ids = new ArrayList<>();
        try {
            HttpResponse<String> r = CLIENT.send(request(url + "/models", key).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) {
                for (Object m : new JSONObject(r.body()).getJSONArray("data")) {
                    ids.add(((JSONObject) m).getString("id"));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | JSONException e) {
            // 有些服務沒有模型清單，改成直接輸入名稱
        }
        ids.sort(null);
        if (ids.size() == 1 && stdin == null) {
            return ids.get(0);
        }
        System.out.println(ids.isEmpty() ? "  這個服務沒有提供模型清單，請直接輸入模型名稱"
                : "  有 " + ids.size() + " 個模型。輸入完整名稱，或輸入一部分來搜尋");
        while (true) {
            String q = ask("  模型名稱（直接按 Enter 重來）：", false);
            if (q.isEmpty() || ids.isEmpty() || ids.contains(q)) {
                return q.isEmpty() ? null : q;
            }
            List<String> hit = ids.stream().filter(m -> m.toLowerCase().contains(q.toLowerCase())).toList();
            hit.stream().limit(40).forEach(m -> System.out.println("    " + m));
            if (hit.isEmpty()) {
                System.out.println("  找不到包含「" + q + "」的模型");
            }
            stopIfStdin();
        }
    }

    /** 真的問一句，確認金鑰、模型和額度都能用 */
    private static String tryModel(String url, String key, String model) {
        JSONObject body = new JSONObject().put("model", model).put("messages",
                new JSONArray().put(new JSONObject().put("role", "user").put("content", "Reply with OK only.")));
        try {
            HttpResponse<String> r = CLIENT.send(request(url + "/chat/completions", key)
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(120))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                return switch (r.statusCode()) {
                    case 401, 403 -> "金鑰不正確或沒有權限";
                    case 404 -> "找不到這個模型，或網址不對";
                    case 429 -> "額度用完或太頻繁（HTTP 429）";
                    default -> "伺服器回 HTTP " + r.statusCode();
                };
            }
            return new JSONObject(r.body()).getJSONArray("choices").isEmpty() ? "模型沒有回答" : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "被中斷";
        } catch (IOException e) {
            return "連不到模型伺服器";
        } catch (JSONException e) {
            return "伺服器的回應格式不正確（要用 OpenAI 相容的網址）";
        }
    }

    private static HttpRequest.Builder request(String url, String key) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + key).header("User-Agent", "hiba-ai/1");
    }

    /** https，或公司內部 IP 的 http；不然金鑰會沒有加密就送出去 */
    static String badUrl(String url) {
        try {
            URI u = URI.create(url);
            if (u.getHost() != null && u.getUserInfo() == null && u.getQuery() == null && u.getFragment() == null) {
                if ("https".equals(u.getScheme())) {
                    return null;
                }
                if ("http".equals(u.getScheme()) && u.getHost().matches("[0-9.]+")
                        && (InetAddress.getByName(u.getHost()).isSiteLocalAddress() || u.getHost().startsWith("127."))) {
                    return null;
                }
            }
        } catch (IllegalArgumentException | IOException e) {
            // 下面回報
        }
        return "網址要用 https:// 開頭（公司內部 IP 才可以用 http://）";
    }

    private String ask(String prompt, boolean secret) throws IOException {
        if (stdin != null) {
            String l = stdin.readLine();
            return l == null ? "" : l.trim();
        }
        Console c = System.console();
        if (c == null) {
            throw new Stop("要在終端機執行（ssh 請加 -t）");
        }
        if (secret) {
            char[] s = c.readPassword("%s", prompt);
            return s == null ? "" : new String(s).trim();
        }
        String l = c.readLine("%s", prompt);
        return l == null ? "" : l.trim();
    }

    private static String describe(JSONObject n) {
        return switch (n.getString("state")) {
            case "active" -> "使用發布的設定（" + time(n.getLong("active")) + "）";
            case "local" -> "使用這台自己的設定";
            case "none" -> "還沒設定模型";
            case "no-ai" -> "沒有裝 AI";
            case "not-included" -> "最新的設定沒有包含這台，請再發布一次";
            case "error" -> "套用失敗，請看這台的 hiba.log";
            default -> "剛啟動";
        };
    }

    private static String time(long ms) {
        return TIME.format(Instant.ofEpochMilli(ms));
    }
}
