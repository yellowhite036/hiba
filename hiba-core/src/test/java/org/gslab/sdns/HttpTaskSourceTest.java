package org.gslab.sdns;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 8092 送任務的入口只接受本機連線 */
class HttpTaskSourceTest {

    @Test
    @DisplayName("本機（127.0.0.1、127.x、::1）→ 接受")
    void acceptsLoopback() throws Exception {
        assertThat(HttpRequestHandler.isLocalCaller(new InetSocketAddress("127.0.0.1", 50000))).isTrue();
        assertThat(HttpRequestHandler.isLocalCaller(new InetSocketAddress("127.0.1.1", 50000))).isTrue();
        assertThat(HttpRequestHandler.isLocalCaller(
                        new InetSocketAddress(InetAddress.getByName("::1"), 50000)))
                .isTrue();
    }

    @Test
    @DisplayName("區網、公網、本機自己的對外 IP → 拒絕")
    void rejectsOtherHosts() {
        assertThat(HttpRequestHandler.isLocalCaller(new InetSocketAddress("192.168.1.223", 50000))).isFalse();
        assertThat(HttpRequestHandler.isLocalCaller(new InetSocketAddress("10.10.2.11", 50000))).isFalse();
        assertThat(HttpRequestHandler.isLocalCaller(new InetSocketAddress("27.242.96.10", 50000))).isFalse();
    }

    @Test
    @DisplayName("沒有位址、無法解析、非 IP 的連線（例如內部的 EmbeddedChannel）→ 拒絕")
    void rejectsUnknownAddresses() {
        assertThat(HttpRequestHandler.isLocalCaller(null)).isFalse();
        assertThat(HttpRequestHandler.isLocalCaller(InetSocketAddress.createUnresolved("localhost", 50000)))
                .isFalse();
        assertThat(HttpRequestHandler.isLocalCaller(new EmbeddedChannel().remoteAddress())).isFalse();
    }
}
