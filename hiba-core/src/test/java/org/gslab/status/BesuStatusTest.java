package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 區塊鏈狀態頁（/besu）：enode → Validator 位址、QBFT extraData 解碼、出塊門檻、節點回報。資料取自 2026-12-03 重建的鏈。 */
class BesuStatusTest {

    /** 區塊 #48 的 extraData：5 個 Validator、沒有投票、第 0 輪、4 個簽章 */
    private static final String EXTRA_DATA_48 = "0xf9019da00000000000000000000000000000000000000000626573752032362e31312e30"
            + "f86994226130fae4de6f8029bc0567b90051b5d6c3d27a94274241197e31bd5c352a8c05576e10220d2c89f6"
            + "9434e9a66a22facafae25aea0adb0d9eaf1583f56494bf5ebad15f7660f5314e3aff781a54d9a1b43baf"
            + "94d75fd7b17bb2c70a6058f754bed8bd343cbe57f3c080f9010c"
            + "b841bca1aa873e09545aa78e6494a164f273f26a38b5c66373583b6d16d4352cba4d25143acac0401652e730b8feeafd134f31bb8be3714edb3b6d575fcaf377aa6c01"
            + "b8413cae2745ddd23aeea1aee1083fd8f979f5a62026728c354c876ff9ea2e5952f16fbf081d13ad84866a948c904a22b53cf296df9e5ccc6bc66f2414c6402f22fa00"
            + "b8419271f02cf8066113214254ba1db6db23cbbbce13e9de07829209a43877c36d1329a8be7034b8ea425701d2e9a034c3066dd925f720a60ef4b90f3b4c83b0c19a01"
            + "b841caa2e6c4d8f2011235209ee713717c2c19cb8f9d2eda59be521aa8d1db5680ac676e2af2fe81ea37ccd70517fc5de89a69dd28d6acfff83a94051be3ff8ba7f101";

    @Test
    @DisplayName("enode 公鑰的 keccak 後 20 bytes 等於 QBFT Validator 位址（173）")
    void enodeAddress() {
        String enode = "enode://710561c937ce600466552af38c1a470891c01f8bb364c9a0d7897f352af72b49"
                + "166d4f2c1543b51188723edae931ec8cc8e6eaa384bbf575ccef4b35a2ae8221@192.168.1.173:30303";
        assertThat(BesuStatus.enodeAddress(enode)).isEqualTo("0x274241197e31bd5c352a8c05576e10220d2c89f6");
        assertThat(BesuStatus.enodeAddress("enode://abc@1.2.3.4:30303")).isEmpty();
        assertThat(BesuStatus.enodeAddress(null)).isEmpty();
    }

    @Test
    @DisplayName("解出 extraData 的 Validator 名單、輪次、簽章數")
    void decodeExtraData() {
        JSONObject out = BesuStatus.decodeExtraData(EXTRA_DATA_48);
        assertThat(out.has("decodeError")).isFalse();
        assertThat(out.getJSONArray("validators").toList()).containsExactly(
                "0x226130fae4de6f8029bc0567b90051b5d6c3d27a",
                "0x274241197e31bd5c352a8c05576e10220d2c89f6",
                "0x34e9a66a22facafae25aea0adb0d9eaf1583f564",
                "0xbf5ebad15f7660f5314e3aff781a54d9a1b43baf",
                "0xd75fd7b17bb2c70a6058f754bed8bd343cbe57f3");
        assertThat(out.getLong("round")).isZero();
        assertThat(out.getInt("seals")).isEqualTo(4);
    }

    @Test
    @DisplayName("區塊 #46（第 7 輪）：從 committed seals 還原 4 個簽章的 Validator；hash 對不上就不猜")
    void sealSigners() {
        JSONObject b = new JSONObject()
                .put("parentHash", "0xc031f50ebe5a9f66c87e09109260f6a2734e89c5f05a7510bf30bb69b3c7aadf")
                .put("sha3Uncles", "0x1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347")
                .put("miner", "0xbf5ebad15f7660f5314e3aff781a54d9a1b43baf")
                .put("stateRoot", "0x2b31b6a218d74d065c419b49542c31b2e1534d2b1def6775d8cc88a6dae2aa40")
                .put("transactionsRoot", "0x5cbe00d84a3bd5c499f92297a77e3c5d06e5d949709af891da4dfc8365206c5b")
                .put("receiptsRoot", "0x056b23fbba480696b65fe5a59b8f2148a1299103c4f57df839233af2cf4ca2d2")
                .put("logsBloom", "0x" + "0".repeat(512))
                .put("difficulty", "0x1")
                .put("number", "0x2e")
                .put("gasLimit", "0x1fffffffffffff")
                .put("gasUsed", "0x5208")
                .put("timestamp", "0x6b114168")
                .put("extraData", "0xf9019da00000000000000000000000000000000000000000626573752032362e31312e30"
                        + "f86994226130fae4de6f8029bc0567b90051b5d6c3d27a94274241197e31bd5c352a8c05576e10220d2c89f6"
                        + "9434e9a66a22facafae25aea0adb0d9eaf1583f56494bf5ebad15f7660f5314e3aff781a54d9a1b43baf"
                        + "94d75fd7b17bb2c70a6058f754bed8bd343cbe57f3c007f9010c"
                        + "b8413ddc39d52381dba9957361aee86e188f2cc90132efdddc1a5124dd09ec6016e8325bd3d0838927d21dee0a989b78652440614fc61a5296ebfd93cf723df48a9e00"
                        + "b84109d2ef4870bacd3b23e6ba7ec23bbf6a0c59b88bface2e3a27c074572b276bfa460090cd13e842dc4b00064955a336ebf71d2001deae38f8259555101bf6a7a400"
                        + "b8414f783161a770b55554ec77d51aa12de657b24692c4d0f2899506a6bd4901100a4c008a3a341b67ee2d25a4fb6931a93bac7d0f8435243260220e2cc1c045488100"
                        + "b841d1c3583b95e58966047b20cf105da05275c5285d8459a013f56bdda0a9d34c025c8512f9b7ba331c1ec0b385e2e14d6ab343cae2b87e8c7d900919cacf307df501")
                .put("mixHash", "0x63746963616c2062797a616e74696e65206661756c7420746f6c6572616e6365")
                .put("nonce", "0x0000000000000000")
                .put("baseFeePerGas", "0x0")
                .put("hash", "0xe970ec7397347576d3ba50e8c88d23f353f89b31533a67eafbc5857d28ac28ad");
        assertThat(BesuStatus.decodeExtraData(b.getString("extraData")).getLong("round")).isEqualTo(7);
        assertThat(BesuStatus.sealSigners(b).toList()).containsExactly(
                "0x274241197e31bd5c352a8c05576e10220d2c89f6",
                "0xd75fd7b17bb2c70a6058f754bed8bd343cbe57f3",
                "0xbf5ebad15f7660f5314e3aff781a54d9a1b43baf",
                "0x34e9a66a22facafae25aea0adb0d9eaf1583f564");
        assertThat(BesuStatus.sealSigners(new JSONObject(b.toMap()).put("gasUsed", "0x5209"))).isNull();
        assertThat(BesuStatus.sealSigners(new JSONObject())).isNull();
    }

    @Test
    @DisplayName("壞掉的 extraData 不丟例外")
    void decodeGarbage() {
        assertThat(BesuStatus.decodeExtraData("0x").has("decodeError")).isTrue();
        assertThat(BesuStatus.decodeExtraData("0x1234").has("decodeError")).isTrue();
    }

    @Test
    @DisplayName("rpcURL 是否指向本機：loopback、本機網卡位址算；別台不算")
    void isLocal() {
        assertThat(BesuStatus.isLocal("http://127.0.0.1:8545")).isTrue();
        assertThat(BesuStatus.isLocal("http://localhost:8545")).isTrue();
        assertThat(BesuStatus.isLocal("http://203.0.113.9:8545")).isFalse();
        assertThat(BesuStatus.isLocal("not a url")).isFalse();
    }

    @Test
    @DisplayName("QBFT 出塊門檻 ceil(2n/3)")
    void quorum() {
        assertThat(BesuStatus.quorum(1)).isEqualTo(1);
        assertThat(BesuStatus.quorum(4)).isEqualTo(3);
        assertThat(BesuStatus.quorum(5)).isEqualTo(4);
        assertThat(BesuStatus.quorum(6)).isEqualTo(4);
        assertThat(BesuStatus.quorum(7)).isEqualTo(5);
    }

    @Test
    @DisplayName("/proc/net/tcp 位址：IPv4 小端序、IPv4-mapped IPv6 轉回 IPv4")
    void procIp() {
        assertThat(BesuStatus.procIp("AD01A8C0")).isEqualTo("192.168.1.173");
        assertThat(BesuStatus.procIp("0000000000000000FFFF00003E01A8C0")).isEqualTo("192.168.1.62");
        assertThat(BesuStatus.procIp("123")).isNull();
    }

    @Test
    @DisplayName("TCP 連線表：只取 ESTABLISHED 且一端是 P2P 埠；分辨連進來或連出去")
    void parseTcpLine() {
        // 本機 :39716 → 192.168.1.62:30303（連出去）
        JSONObject out = BesuStatus.parseTcpLine(
                "   3: 0000000000000000FFFF0000AD01A8C0:9B24 0000000000000000FFFF00003E01A8C0:765F 01 00000000:00000000 00:00000000 00000000  1000 0 1 1", 30303);
        assertThat(out.getString("remote")).isEqualTo("192.168.1.62");
        assertThat(out.getBoolean("inbound")).isFalse();
        // 192.168.1.132:46296 → 本機 :30303（連進來，經 NAT）
        JSONObject in = BesuStatus.parseTcpLine(
                "   0: AD01A8C0:765F 8401A8C0:B4D8 01 00000000:00000000 00:00000000 00000000  1000 0 1 1", 30303);
        assertThat(in.getString("remote")).isEqualTo("192.168.1.132");
        assertThat(in.getBoolean("inbound")).isTrue();
        // LISTEN（0A）與其他埠不算
        assertThat(BesuStatus.parseTcpLine("   1: 00000000:765F 00000000:0000 0A 0", 30303)).isNull();
        assertThat(BesuStatus.parseTcpLine("   2: AD01A8C0:1F9B 3E01A8C0:1F9C 01 0", 30303)).isNull();
        assertThat(BesuStatus.enodePort("enode://ab@192.168.1.173:30303?discport=30304")).isEqualTo(30303);
        assertThat(BesuStatus.enodePort("enode://ab@192.168.1.62:30305")).isEqualTo(30305);
    }

    @Test
    @DisplayName("拓撲連線：依 IP 對應節點、兩側去重；NAT 位址（對應不到）略過")
    void links() {
        BesuStatus.accept(new JSONObject().put("name", "L-173").put("ip", "10.0.9.173").put("local", true).put("ok", true)
                .put("peerLinks", new JSONArray()
                        .put(new JSONObject().put("remote", "10.0.9.62").put("inbound", false))
                        .put(new JSONObject().put("remote", "10.0.9.132").put("inbound", true))), "x");
        BesuStatus.accept(new JSONObject().put("name", "L-11").put("ip", "10.0.8.11").put("local", true).put("ok", true)
                .put("peerLinks", new JSONArray()
                        .put(new JSONObject().put("remote", "10.0.9.173").put("inbound", false))), "x");
        BesuStatus.accept(new JSONObject().put("name", "L-pi").put("ip", "10.0.9.62").put("local", true).put("ok", true)
                .put("peerLinks", new JSONArray()), "x");
        List<String> edges = new ArrayList<>();
        for (Object o : BesuStatus.toJson().getJSONArray("links")) {
            JSONObject e = (JSONObject) o;
            if (e.getString("a").startsWith("L-")) {
                edges.add(e.getString("a") + "-" + e.getString("b") + " by " + e.getString("dialer"));
            }
        }
        assertThat(edges).containsExactlyInAnyOrder("L-11-L-173 by L-11", "L-173-L-pi by L-173");
    }

    @Test
    @DisplayName("節點回報：缺 name 拒絕；位址格式不對就丟掉；回報出現在 toJson")
    void acceptReport() {
        assertThat(BesuStatus.accept(new JSONObject(), "1.2.3.4")).isNotNull();
        String err = BesuStatus.accept(new JSONObject()
                .put("name", "TestNode-x")
                .put("ok", true)
                .put("local", true)
                .put("blockNumber", 48)
                .put("peers", 5)
                .put("address", "0xNOT-HEX")
                .put("genesisHash", "0x" + "ab".repeat(32)), "1.2.3.4");
        assertThat(err).isNull();
        JSONObject node = null;
        for (Object o : BesuStatus.toJson().getJSONArray("nodes")) {
            JSONObject n = (JSONObject) o;
            if ("TestNode-x".equals(n.getString("name"))) {
                node = n;
            }
        }
        assertThat(node).isNotNull();
        assertThat(node.getString("address")).isEmpty();
        assertThat(node.getLong("peers")).isEqualTo(5);
        assertThat(node.getString("from")).isEqualTo("1.2.3.4");
    }
}
