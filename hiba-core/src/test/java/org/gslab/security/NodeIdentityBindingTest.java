package org.gslab.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NodeIdentityBindingTest {

    private static final String EK_A = "A".repeat(64);
    private static final String EK_B = "B".repeat(64);
    private static final InetSocketAddress FROM = new InetSocketAddress("127.0.0.1", 1);

    private final NodeIdentityBinding binding = NodeIdentityBinding.get();

    @BeforeEach
    void setUp() {
        binding.reset();
    }

    @AfterEach
    void tearDown() {
        binding.reset();
        ChannelTls.reset();
    }

    @Test
    void firstEkWinsAndSameEkIsAccepted() {
        assertThat(binding.check("NewNode-141", EK_A)).isNull();
        assertThat(binding.check("NewNode-141", EK_A.toLowerCase())).isNull();
        assertThat(binding.boundEk("NewNode-141")).isEqualTo(EK_A);
    }

    @Test
    void otherEkCannotTakeTheName() {
        binding.check("NewNode-141", EK_A);
        assertThat(binding.check("NewNode-141", EK_B)).contains("bound to EK");
        assertThat(binding.boundEk("NewNode-141")).isEqualTo(EK_A); // 綁定不變
    }

    @Test
    void sameEkMayUseAnotherName() {
        binding.check("NewNode-141", EK_A);
        assertThat(binding.check("NewNode-141b", EK_A)).isNull();
    }

    @Test
    void missingNameOrIdentityIsRejected() {
        assertThat(binding.check("", EK_A)).isNotNull();
        assertThat(binding.check("NewNode-141", null)).contains("no verified identity");
        assertThat(binding.boundEk("NewNode-141")).isNull();
    }

    @Test
    void enforceRejectsOtherModesOnlyLog() {
        binding.check("NewNode-141", EK_A);
        ChannelTls.setMode(ChannelTls.Mode.ENFORCE);
        assertThat(binding.admit("NewNode-141", EK_B, "login", FROM)).isFalse();
        assertThat(binding.admit("NewNode-141", EK_A, "login", FROM)).isTrue();
        ChannelTls.setMode(ChannelTls.Mode.PREFER);
        assertThat(binding.admit("NewNode-141", EK_B, "login", FROM)).isTrue();
    }
}
