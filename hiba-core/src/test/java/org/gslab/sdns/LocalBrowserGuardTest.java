package org.gslab.sdns;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LocalBrowserGuardTest {

    @Test
    @DisplayName("指令和本機網頁（含 SSH 通道的其他埠）可以送任務")
    void allowsLocal() {
        assertTrue(HttpRequestHandler.isLocalRequest("localhost:8092", null));
        assertTrue(HttpRequestHandler.isLocalRequest(null, null)); // HTTP/1.0 的指令
        assertTrue(HttpRequestHandler.isLocalRequest("127.0.0.1:8092", "http://127.0.0.1:8092"));
        assertTrue(HttpRequestHandler.isLocalRequest("127.0.0.1:18094", "http://127.0.0.1:18094"));
        assertTrue(HttpRequestHandler.isLocalRequest("[::1]:8092", "http://[::1]:8092"));
    }

    @Test
    @DisplayName("別的網站透過這台的瀏覽器送來的不接受")
    void refusesOtherSites() {
        assertFalse(HttpRequestHandler.isLocalRequest("evil.example:8092", "http://evil.example:8092")); // DNS rebinding
        assertFalse(HttpRequestHandler.isLocalRequest("evil.example:8092", null));
        assertFalse(HttpRequestHandler.isLocalRequest("localhost.evil.example", null));
        assertFalse(HttpRequestHandler.isLocalRequest("127.0.0.1:8092", "https://evil.example"));
        assertFalse(HttpRequestHandler.isLocalRequest("127.0.0.1:8092", "null"));
        assertFalse(HttpRequestHandler.isLocalRequest("127.0.0.1:8092", "http://127.0.0.1:3000"));
    }
}
