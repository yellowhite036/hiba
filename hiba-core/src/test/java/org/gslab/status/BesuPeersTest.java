package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Besu 節點目錄（BesuPeers）：enode 正規化、accounting server 給的名單、節點合併與 static-nodes.json。 */
class BesuPeersTest {

    private static final String PUB_173 = "710561c937ce600466552af38c1a470891c01f8bb364c9a0d7897f352af72b49"
            + "166d4f2c1543b51188723edae931ec8cc8e6eaa384bbf575ccef4b35a2ae8221";
    private static final String PUB_141 = "f24e9d7ca7a6fc718516e0634e1133ad5a568ddce097ed79e61a70f9c8535f28"
            + "ce8871738d5846651502665ee5d13a29d9d46d4ec65c0ff24bd298a7a97da7b8";
    private static final String PUB_11 = "779afc03bd27e7a1cf5c97d676aae0912b951af9171aa08378c5ec9181b6cd2e"
            + "5b151b0d4dc89fd73c29a32d85de0d7081db2caea24bfa87b97a932a139778ad";
    private static final String PUB_PI = "a100378525d835b2719e9d2e2eb74053c56f643cb90f5995eed2b6395676b848"
            + "6402a8931ebe0a3acbd510393578cbc3f4c4498e52ee72eb32269dcf973bda05";
    private static final String E_173 = "enode://" + PUB_173 + "@192.168.1.173:30303";
    private static final String E_141 = "enode://" + PUB_141 + "@192.168.1.141:30303";
    private static final String E_11 = "enode://" + PUB_11 + "@10.10.2.11:30303";
    private static final String E_PI = "enode://" + PUB_PI + "@192.168.1.62:30303";
    private static final String ADDR_173 = "0x274241197e31bd5c352a8c05576e10220d2c89f6";
    private static final String ADDR_141 = "0xbf5ebad15f7660f5314e3aff781a54d9a1b43baf";
    private static final String ADDR_11 = "0x226130fae4de6f8029bc0567b90051b5d6c3d27a";

    @Test
    @DisplayName("enode 正規化：去掉 discport、公鑰轉小寫；0.0.0.0／loopback／格式錯誤不收")
    void normalize() {
        assertThat(BesuPeers.normalize(E_173.replace("710561c9", "710561C9") + "?discport=30304")).isEqualTo(E_173);
        assertThat(BesuPeers.normalize("enode://" + PUB_173 + "@0.0.0.0:30303")).isNull();
        assertThat(BesuPeers.normalize("enode://" + PUB_173 + "@127.0.0.1:30303")).isNull();
        assertThat(BesuPeers.normalize("enode://abc@1.2.3.4:30303")).isNull();
        assertThat(BesuPeers.normalize("enode://" + PUB_173 + "@1.2.3.4:70000")).isNull();
        assertThat(BesuPeers.normalize(null)).isNull();
        assertThat(BesuPeers.pubkey(E_173)).isEqualTo(PUB_173);
        assertThat(BesuPeers.pubkey("0x" + PUB_173.toUpperCase())).isEqualTo(PUB_173);
        assertThat(BesuPeers.pubkey("garbage")).isNull();
    }

    @Test
    @DisplayName("enode 公鑰算出的位址就是各台的 Validator 位址（141、11）")
    void validatorAddresses() {
        assertThat(BesuStatus.enodeAddress(E_141)).isEqualTo(ADDR_141);
        assertThat(BesuStatus.enodeAddress(E_11)).isEqualTo(ADDR_11);
    }

    private static JSONObject report(String name, String enode, boolean local) {
        return new JSONObject().put("name", name).put("enode", enode).put("local", local);
    }

    @Test
    @DisplayName("名單：Validator 以 enode 重算位址比對鏈上名單；只同步的只收已知節點；不含自己、不含非本機的回報")
    void directory() {
        List<JSONObject> reports = List.of(
                report("NewNode-173", E_173, true),
                report("NewNode-141", E_141, true),
                report("NewNode-11", E_11, true),
                report("pi-acct", E_PI, true),
                // 沒有人認識的名字、不是 Validator：不收
                report("stranger", "enode://" + "ab".repeat(64) + "@192.168.1.99:30303", true),
                // rpcURL 指向別台：不代表自己的 Besu
                report("remote-reader", "enode://" + "cd".repeat(64) + "@192.168.1.98:30303", false),
                // 冒用 Validator 的名字但公鑰不是：不是 Validator，名字也不在節點表
                report("fake-validator", "enode://" + "ef".repeat(64) + "@192.168.1.97:30303", true));
        Set<String> validators = Set.of(ADDR_173, ADDR_141, ADDR_11);
        Set<String> known = Set.of("NewNode-173", "NewNode-141", "NewNode-11", "pi-acct");

        JSONArray forTwelve = BesuPeers.directory(reports, validators, known::contains, "NewNode-12");
        assertThat(forTwelve.toList()).containsExactlyInAnyOrder(E_173, E_141, E_11, E_PI);

        JSONArray forEleven = BesuPeers.directory(reports, validators, known::contains, "NewNode-11");
        assertThat(forEleven.toList()).containsExactlyInAnyOrder(E_173, E_141, E_PI);

        // Validator 不在節點表也收（位址由鏈驗證）
        JSONArray noKnown = BesuPeers.directory(reports, validators, n -> false, "NewNode-12");
        assertThat(noKnown.toList()).containsExactlyInAnyOrder(E_173, E_141, E_11);
    }

    @Test
    @DisplayName("合併：依公鑰；換位址時舊 enode 要移除；自己不放；7 天沒出現才刪")
    void merge() {
        Map<String, JSONObject> state = new TreeMap<>();
        List<String> removed = new ArrayList<>();
        long t0 = 1_000_000_000_000L;
        BesuPeers.merge(state, List.of(E_173, E_141, E_11, "not an enode"), PUB_11, t0, removed);
        assertThat(state.keySet()).containsExactlyInAnyOrder(PUB_173, PUB_141);
        assertThat(removed).isEmpty();

        // 141 換了 IP；這次名單沒有 173（accounting server 剛重開）→ 173 保留
        String moved = "enode://" + PUB_141 + "@192.168.1.150:30303";
        BesuPeers.merge(state, List.of(moved), PUB_11, t0 + 60_000, removed);
        assertThat(state.get(PUB_141).getString("enode")).isEqualTo(moved);
        assertThat(state).containsKey(PUB_173);
        assertThat(removed).containsExactly(E_141);

        // 8 天後 173 還是沒出現 → 刪掉
        removed.clear();
        BesuPeers.merge(state, List.of(moved), PUB_11, t0 + 8L * 24 * 3600 * 1000, removed);
        assertThat(state.keySet()).containsExactly(PUB_141);
        assertThat(removed).containsExactly(E_173);
    }

    @Test
    @DisplayName("static-nodes.json：排序後寫入、內容相同不改檔；目錄不存在就不寫；空字串＝關閉")
    void staticFile(@TempDir Path dir) throws Exception {
        Map<String, JSONObject> state = new TreeMap<>();
        BesuPeers.merge(state, List.of(E_PI, E_173), null, 1L, new ArrayList<>());
        String content = BesuPeers.staticFileContent(state);
        assertThat(new JSONArray(content).toList()).containsExactly(E_173, E_PI);

        Path file = dir.resolve("static-nodes.json");
        assertThat(BesuPeers.writeStaticFile(file, content)).isEqualTo("ok");
        assertThat(Files.readString(file)).isEqualTo(content);
        long modified = Files.getLastModifiedTime(file).toMillis();
        Thread.sleep(20);
        assertThat(BesuPeers.writeStaticFile(file, content)).isEqualTo("ok");
        assertThat(Files.getLastModifiedTime(file).toMillis()).isEqualTo(modified);

        assertThat(BesuPeers.writeStaticFile(dir.resolve("nope/static-nodes.json"), content)).startsWith("off");
        assertThat(BesuPeers.staticFilePath(new JSONObject().put("staticNodesFile", ""))).isNull();
        assertThat(BesuPeers.staticFilePath(new JSONObject().put("staticNodesFile", file.toString()))).isEqualTo(file);
    }

    @Test
    @DisplayName("回報帶 enode：accounting server 存正規化後的值，peerDirectoryFor 給出其他台")
    void acceptEnode() {
        BesuStatus.accept(new JSONObject().put("name", "PeerTest-a").put("local", true).put("ok", true)
                .put("enode", E_PI + "?discport=0"), "x");
        JSONObject saved = null;
        for (Object o : BesuStatus.toJson().getJSONArray("nodes")) {
            JSONObject n = (JSONObject) o;
            if ("PeerTest-a".equals(n.getString("name"))) {
                saved = n;
            }
        }
        assertThat(saved).isNotNull();
        assertThat(saved.getString("enode")).isEqualTo(E_PI);
    }
}
