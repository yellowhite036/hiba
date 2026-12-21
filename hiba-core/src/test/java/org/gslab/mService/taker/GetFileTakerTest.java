package org.gslab.mService.taker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GetFileTakerTest {

    static getFileTaker taker(String fileName) {
        getFileTaker t = new getFileTaker();
        Map<String, Object> req = new HashMap<>();
        req.put("fileName", fileName);
        t.setRequestInformation(req);
        return t;
    }

    static Map<String, Object> res(String... files) {
        return new HashMap<>(Map.of("fileName", List.of(files)));
    }

    @Test
    @DisplayName("這一層有這個檔才能處理")
    void tier() {
        assertThat(taker("a.txt").checkCanHandleRequest(false, res("a.txt", "b.txt"))).isTrue();
        assertThat(taker("c.txt").checkCanHandleRequest(false, res("a.txt"))).isFalse();
    }

    @Test
    @DisplayName("broker 自己發起：檔案只在下層節點要派下去；這台自己有就在本機執行")
    void needsDispatch() {
        assertThat(taker("file_11_1.txt").needsDispatch(res("file_173_1.txt"))).isTrue();
        assertThat(taker("file_173_1.txt").needsDispatch(res("file_173_1.txt"))).isFalse();
        assertThat(taker("file_11_1.txt").needsDispatch(new HashMap<>())).isTrue();
    }

    @Test
    @DisplayName("沒有檔名時不派（交給原本的錯誤處理）")
    void noFileName() {
        assertThat(taker(null).needsDispatch(res("a.txt"))).isFalse();
        assertThat(taker("").needsDispatch(res("a.txt"))).isFalse();
    }
}
