package org.gslab.status;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GovPageTest {

    @Test
    @DisplayName("提案、投票：要有 X-HiBA-Gov 標頭，Host 要是 localhost（擋跨網站請求與 DNS rebinding）")
    void browserSafe() {
        assertThat(NodeStatusHttp.browserSafe("1", "localhost:8092")).isTrue();
        assertThat(NodeStatusHttp.browserSafe("1", "localhost:18092")).isTrue(); // SSH 通道
        assertThat(NodeStatusHttp.browserSafe("1", "127.0.0.1:8092")).isTrue();
        assertThat(NodeStatusHttp.browserSafe("1", "[::1]:8092")).isTrue();
        assertThat(NodeStatusHttp.browserSafe("1", "LOCALHOST")).isTrue();

        assertThat(NodeStatusHttp.browserSafe(null, "localhost:8092")).isFalse();
        assertThat(NodeStatusHttp.browserSafe(" ", "localhost:8092")).isFalse();
        assertThat(NodeStatusHttp.browserSafe("1", null)).isFalse();
        assertThat(NodeStatusHttp.browserSafe("1", "evil.example:8092")).isFalse();
        assertThat(NodeStatusHttp.browserSafe("1", "localhost.evil.example")).isFalse();
        assertThat(NodeStatusHttp.browserSafe("1", "192.168.1.173:8092")).isFalse();
        assertThat(NodeStatusHttp.browserSafe("1", "[::1].evil")).isFalse();
    }

    @Test
    @DisplayName("gov.html 打包在 jar 裡，投票請求會帶 X-HiBA-Gov 標頭")
    void pageInJar() throws Exception {
        try (InputStream in = NodeStatusHttp.class.getResourceAsStream("/web/gov.html")) {
            assertThat(in).isNotNull();
            String html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(html).contains("\"" + NodeStatusHttp.GOV_HEADER + "\": \"1\"");
            assertThat(html).contains("/api/gov/propose");
        }
    }
}
