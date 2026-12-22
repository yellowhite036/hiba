package org.gslab.model.response;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetFileVerificationResponseTest {

    static Map<String, Object> transfer(String name, Map<String, Object> verification) {
        Map<String, Object> t = new HashMap<>();
        t.put("fileName", name);
        t.put("targetPath", "receiveFile/x/NewNode-141");
        t.put("transferred", true);
        t.put("sourceNode", "NewNode-141");
        if (verification != null) {
            t.put("verification", verification);
        }
        return t;
    }

    static Map<String, Object> verified(boolean ok) {
        Map<String, Object> v = new HashMap<>();
        v.put("verified", ok);
        v.put("result", ok ? "VERIFIED" : "NO_CHAIN_RECORD");
        return v;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> fileOf(Map<String, Object> data, int i) {
        return ((List<Map<String, Object>>) data.get("files")).get(i);
    }

    @Test
    @DisplayName("每個檔案的驗證結果出現在 files[].verification，統計以驗證結果為準")
    void verificationInResponse() {
        Map<String, Object> result = new HashMap<>();
        result.put("transfers", List.of(transfer("a.txt", verified(true)), transfer("b.txt", verified(false))));
        result.put("metadataConsistentCount", 0); // 舊的錯誤值不能蓋過驗證結果
        result.put("metadataAvailable", false);

        Map<String, Object> data = ResponseAdapter.transformToFileOperation(result).toMap();

        assertThat(fileOf(data, 0).get("verification")).isEqualTo(verified(true));
        assertThat(fileOf(data, 1).get("verification")).isEqualTo(verified(false));
        assertThat(data.get("verifiedCount")).isEqualTo(1);
        assertThat(data.get("metadataConsistentCount")).isEqualTo(1);
        assertThat(data.get("metadataAvailable")).isEqualTo(true);
    }

    @Test
    @DisplayName("沒有驗證結果時（例如舊版或 broker 端）維持原本的欄位")
    void noVerificationKeepsOldFields() {
        Map<String, Object> result = new HashMap<>();
        result.put("transfers", List.of(transfer("a.txt", null)));
        result.put("metadataConsistentCount", 0);
        result.put("metadataAvailable", false);

        Map<String, Object> data = ResponseAdapter.transformToFileOperation(result).toMap();

        assertThat(fileOf(data, 0)).doesNotContainKey("verification");
        assertThat(data).doesNotContainKey("verifiedCount");
        assertThat(data.get("metadataAvailable")).isEqualTo(false);
    }

    @Test
    @DisplayName("驗證後的 transfers 放回最外層和巢狀 result，轉換時讀得到")
    void attachToNestedResult() {
        Map<String, Object> nested = new HashMap<>();
        nested.put("transfers", List.of(transfer("a.txt", null)));
        Map<String, Object> response = new HashMap<>();
        response.put("transfers", List.of(transfer("a.txt", null)));
        response.put("result", nested);

        List<Map<String, Object>> verifiedTransfers = new ArrayList<>();
        verifiedTransfers.add(transfer("a.txt", verified(true)));
        ResponseAdapter.attachVerifiedTransfers(response, verifiedTransfers);

        assertThat(response.get("transfers")).isSameAs(verifiedTransfers);
        Map<String, Object> data = ResponseAdapter.transformToFileOperation(response).toMap();
        assertThat(fileOf(data, 0).get("verification")).isEqualTo(verified(true));
        assertThat(data.get("verifiedCount")).isEqualTo(1);
        // 原本的巢狀 map 沒有被改（換成複本）
        assertThat(((List<Map<String, Object>>) nested.get("transfers")).get(0)).doesNotContainKey("verification");
    }
}
