package org.gslab.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.gslab.model.response.ResponseAdapter;
import org.gslab.model.response.UnifiedError.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NoResourceTest {

    static final Map<String, Object> FILE = Map.of("serviceName", "getFile", "fileName", "timeout_hash.txt");
    static final Map<String, Object> DATA = Map.of("serviceName", "getData", "source", "erp", "query", "nothing");

    static ErrorCode code(String message) {
        // 請求節點產生的失敗結果，nodeName 都是 unknown
        return ResponseAdapter.extractError(new HashMap<>(Map.of("errorMessage", message, "nodeName", "unknown")))
                .getCode();
    }

    @Test
    @DisplayName("broker 說沒有節點有：訊息寫出找不到什麼，代碼不受檔名影響")
    void notFound() {
        String reason = NoResource.brokerReason("192.168.1.173");
        String file = NoResource.registrationError(reason, FILE);
        assertThat(file).isEqualTo("File not found: no online node shares timeout_hash.txt");
        assertThat(code(file)).isEqualTo(ErrorCode.FILE_NOT_FOUND);

        assertThat(NoResource.registrationError(reason, DATA)).isEqualTo("No node in reach provides erp/nothing");
        String other = NoResource.registrationError(reason, Map.of("serviceName", "BlockchainFileProtect"));
        assertThat(other).isEqualTo("No node in reach can handle BlockchainFileProtect");
        assertThat(code(other)).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    }

    @Test
    @DisplayName("其他拒絕原因、舊版 broker 只回位址：維持原本的訊息，不說成找不到")
    void otherReasons() {
        assertThat(NoResource.registrationError("Broker queue is full", FILE))
                .isEqualTo("Registration with broker failed. Broker info: Broker queue is full");
        String old = NoResource.registrationError("192.168.1.173", FILE);
        assertThat(old).isEqualTo("Registration with broker failed. Broker info: 192.168.1.173");
        assertThat(code(old)).isEqualTo(ErrorCode.NODE_UNREACHABLE);
        assertThat(NoResource.registrationError(null, FILE)).startsWith("Registration with broker failed");
    }

    @Test
    @DisplayName("沒有上層：最上層 broker 是找不到；一般節點是還沒連上 broker")
    void noUpstream() {
        assertThat(NoResource.noUpstreamError(true, FILE)).startsWith("File not found");
        String alone = NoResource.noUpstreamError(false, FILE);
        assertThat(alone).startsWith("This node is not connected to a broker");
        assertThat(code(alone)).isEqualTo(ErrorCode.NODE_UNREACHABLE);
    }
}
