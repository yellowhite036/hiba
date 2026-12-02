package org.gslab.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.gslab.message_hiba.GetBrokerListResponse;
import org.gslab.mService.multicast.DatagramChannelBuilder;
import org.gslab.sdns.HiBAInitial;
import org.gslab.security.TransferSecurityConfig.Mode;
import org.gslab.tpm.TPMService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 選舉廣播簽章（ElectionAuth）與 broker 清單帶 EK（PeerPins.pinBrokerList、GetBrokerListResponse） */
class ElectionAuthTest {

    static final String EK = "621EB343B8E834135E05E703478D94FACE277B93BEC644FB5CAA0DD23BCEA604";
    static final String OTHER_EK = "7C55477C424BC1EE301D06A0124A29834C26273FEDA964731E90408127FCDFD9";

    KeyPair key;
    TPMService tpm;
    final Map<String, String> bindings = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        key = g.generateKeyPair();
        tpm = mock(TPMService.class);
        when(tpm.getEKFingerprint()).thenReturn(EK);
        when(tpm.sign(any())).thenAnswer(inv -> {
            Signature s = Signature.getInstance(TPMService.SIGNATURE_ALGORITHM);
            s.initSign(key.getPrivate());
            s.update((byte[]) inv.getArgument(0));
            return s.sign();
        });
        ElectionAuth.tpm = () -> tpm;
        ElectionAuth.keyLookup = ek -> EK.equals(ek) ? Optional.of(key.getPublic()) : Optional.empty();
        ElectionAuth.boundEk = bindings::get;
        ElectionAuth.setMode(Mode.LOG);
        ElectionAuth.reset();
        PeerPins.reset();
    }

    @AfterEach
    void tearDown() {
        ElectionAuth.tpm = () -> HiBAInitial.tpmService;
        ElectionAuth.keyLookup = ChannelTls::publicKeyOf;
        ElectionAuth.boundEk = name -> NodeIdentityBinding.get().boundEk(name);
        ElectionAuth.setMode(null);
        ElectionAuth.reset();
        PeerPins.reset();
    }

    private static Map<String, Object> beacon() {
        Map<String, Object> m = new HashMap<>();
        m.put("mode", "brokerBroadcast");
        m.put("nodeName", "NewNode-173");
        m.put("ip", "192.168.1.173");
        m.put("score", String.valueOf(0.8734f));
        m.put("mandatory", "false");
        return m;
    }

    /** 和實際送出、收到一樣：Map.toString() → 位元組 → converToMap */
    private static Map<String, Object> overTheWire(Map<String, Object> sent) {
        byte[] bytes = sent.toString().getBytes(StandardCharsets.UTF_8);
        assertThat(bytes.length).isLessThan(1024); // 接收緩衝區 1024 bytes
        return DatagramChannelBuilder.converToMap(new String(bytes, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("簽好的廣播經過字串格式後仍能驗證，簽章不含「,」「=」")
    void signedBroadcastSurvivesTheWireFormat() {
        Map<String, Object> sent = ElectionAuth.sign(beacon());
        assertThat(sent).containsKeys("ek", "ts", "sig");
        assertThat(sent.get("sig").toString()).doesNotContain(",", "=", " ");
        Map<String, Object> received = overTheWire(sent);
        assertThat(ElectionAuth.verify(received, System.currentTimeMillis())).isNull();
        assertThat(beacon()).doesNotContainKey("sig"); // 不改原本的 Map
    }

    @Test
    @DisplayName("改了內容（分數、位址）→ 簽章不符")
    void tamperedFieldsAreRejected() {
        Map<String, Object> received = overTheWire(ElectionAuth.sign(beacon()));
        received.put("score", "99.0");
        assertThat(ElectionAuth.verify(received, System.currentTimeMillis())).contains("signature is invalid");

        Map<String, Object> moved = overTheWire(ElectionAuth.sign(beacon()));
        moved.put("ip", "192.168.1.66");
        assertThat(ElectionAuth.verify(moved, System.currentTimeMillis())).contains("signature is invalid");
    }

    @Test
    @DisplayName("沒有簽章、EK 未登記、太舊、名稱綁的是別的 EK → 不通過")
    void otherFailures() throws Exception {
        long now = System.currentTimeMillis();
        assertThat(ElectionAuth.verify(beacon(), now)).isEqualTo("unsigned broadcast");

        Map<String, Object> signed = overTheWire(ElectionAuth.sign(beacon()));
        assertThat(ElectionAuth.verify(signed, now + ElectionAuth.MAX_AGE_MS + 5_000)).contains("old");

        when(tpm.getEKFingerprint()).thenReturn(OTHER_EK); // 未登記的設備
        ElectionAuth.reset();
        Map<String, Object> unregistered = overTheWire(ElectionAuth.sign(beacon()));
        assertThat(ElectionAuth.verify(unregistered, now)).contains("not registered");

        when(tpm.getEKFingerprint()).thenReturn(EK);
        ElectionAuth.reset();
        bindings.put("NewNode-173", OTHER_EK);
        Map<String, Object> wrongName = overTheWire(ElectionAuth.sign(beacon()));
        assertThat(ElectionAuth.verify(wrongName, now)).contains("is bound to EK");
    }

    @Test
    @DisplayName("模式：off／log 照常處理，enforce 不處理沒通過的")
    void modes() {
        Map<String, Object> unsigned = beacon();
        Map<String, Object> signed = overTheWire(ElectionAuth.sign(beacon()));

        ElectionAuth.setMode(Mode.LOG);
        assertThat(ElectionAuth.admit(unsigned, "192.168.1.173")).isTrue();
        ElectionAuth.setMode(Mode.ENFORCE);
        assertThat(ElectionAuth.admit(unsigned, "192.168.1.173")).isFalse();
        assertThat(ElectionAuth.admit(signed, "192.168.1.173")).isTrue();
        ElectionAuth.setMode(Mode.OFF);
        assertThat(ElectionAuth.admit(unsigned, "192.168.1.173")).isTrue();
        assertThat(ElectionAuth.sign(beacon())).doesNotContainKey("sig"); // off 不簽
    }

    @Test
    @DisplayName("同樣內容連續送時沿用簽章，不用每次叫 TPM")
    void signatureIsReused() throws Exception {
        Map<String, Object> a = ElectionAuth.sign(beacon());
        Map<String, Object> b = ElectionAuth.sign(beacon());
        ElectionAuth.sign(beacon());
        assertThat(b.get("sig")).isEqualTo(a.get("sig"));
        verify(tpm, times(1)).sign(any());

        Map<String, Object> other = beacon();
        other.put("mode", "init");
        ElectionAuth.sign(other);
        ElectionAuth.sign(beacon()); // 兩種廣播輪流送
        verify(tpm, times(2)).sign(any());
    }

    @Test
    @DisplayName("沒有 TPM 時照常送出（不簽）")
    void noTpm() {
        ElectionAuth.tpm = () -> null;
        assertThat(ElectionAuth.sign(beacon())).isEqualTo(beacon());
    }

    // ---------------------------------------------------------------- broker 清單

    @Test
    @DisplayName("broker 清單的 EK：連到清單上的位址時預期那個 EK，每次取得清單整份換掉，過期不用")
    void brokerListPins() {
        long now = System.currentTimeMillis();
        PeerPins.pinBrokerList(Map.of("10.10.2.11", OTHER_EK, "192.168.1.173", EK), now);
        assertThat(PeerPins.brokerListEk("192.168.1.173", now)).isEqualTo(EK);
        assertThat(PeerPins.expectedEk(new InetSocketAddress("10.10.2.11", 8091))).isEqualTo(OTHER_EK);
        assertThat(PeerPins.check(new InetSocketAddress("192.168.1.173", 8091), OTHER_EK)).contains("expected EK");
        assertThat(PeerPins.check(new InetSocketAddress("192.168.1.173", 8091), EK)).isNull();

        PeerPins.pinBrokerList(Map.of(), now); // 舊版 accounting server：沒有 EK，不改變
        assertThat(PeerPins.brokerListEk("192.168.1.173", now)).isEqualTo(EK);

        PeerPins.pinBrokerList(Map.of("192.168.1.173", EK, "bad", "short"), now);
        assertThat(PeerPins.brokerListEk("10.10.2.11", now)).isNull(); // 不在新清單
        assertThat(PeerPins.brokerListEk("bad", now)).isNull(); // EK 太短不採用
        assertThat(PeerPins.brokerListEk("192.168.1.173", now + PeerPins.BROKER_PIN_TTL_MS + 1)).isNull();
    }

    @Test
    @DisplayName("GetBrokerListResponse：EK 經序列化保留；serialVersionUID 固定（新舊版可互讀）")
    void brokerListResponseSerialization() throws Exception {
        GetBrokerListResponse r =
                new GetBrokerListResponse(new ArrayList<>(List.of("192.168.1.173")), Map.of("192.168.1.173", EK));
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
            oos.writeObject(r);
        }
        GetBrokerListResponse back;
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()))) {
            back = (GetBrokerListResponse) ois.readObject();
        }
        assertThat(back.getBrokerList()).containsExactly("192.168.1.173");
        assertThat(back.getBrokerEks()).containsEntry("192.168.1.173", EK);
        assertThat(java.io.ObjectStreamClass.lookup(GetBrokerListResponse.class).getSerialVersionUID())
                .isEqualTo(-8821368594654994162L);
        assertThat(new GetBrokerListResponse(new ArrayList<>()).getBrokerEks()).isEmpty();
    }
}
