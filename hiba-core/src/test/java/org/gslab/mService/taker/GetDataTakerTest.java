package org.gslab.mService.taker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.gslab.Taker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetDataTakerTest {

    static getDataTaker taker(String source, String query) {
        getDataTaker t = new getDataTaker();
        Map<String, Object> req = new HashMap<>();
        req.put("source", source);
        req.put("query", query);
        t.setRequestInformation(req);
        return t;
    }

    static Map<String, Object> res(String... items) {
        return new HashMap<>(Map.of("dataSource", List.of(items)));
    }

    @Test
    @DisplayName("這一層有「來源/查詢」才能處理；只有來源、沒有這個查詢不算")
    void tier() {
        assertThat(taker("mes", "lots").checkCanHandleRequest(false, res("qms/ncrs", "mes/lots"))).isTrue();
        assertThat(taker("mes", "lots").checkCanHandleRequest(false, res("mes/stations"))).isFalse();
        assertThat(taker("mes", null).checkCanHandleRequest(false, res("mes/lots"))).isFalse();
    }

    @Test
    @DisplayName("broker 自己發起：查詢在下層節點要派下去；這台自己有就在本機執行")
    void needsDispatch() {
        assertThat(taker("mes", "lots").needsDispatch(res("qms/ncrs"))).isTrue();
        assertThat(taker("qms", "ncrs").needsDispatch(res("qms/ncrs"))).isFalse();
        assertThat(taker("mes", "lots").needsDispatch(new HashMap<>())).isTrue();
    }

    @Test
    @DisplayName("其他服務預設不派（維持在本機執行）")
    void defaultIsLocal() {
        Taker other = new Taker() {
            @Override
            public boolean checkCanHandleRequest(boolean hasBroker, Map<String, Object> resourceInThisTier) {
                return true;
            }
        };
        assertThat(other.needsDispatch(Map.of())).isFalse();
    }
}
