package org.gslab.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;

class JarSignatureTest {

    @TempDir
    Path dir;

    private Path jar(String name, String content) throws Exception {
        Path p = dir.resolve(name);
        Files.writeString(p, content);
        return p;
    }

    private static Credentials newKey() throws Exception {
        return Credentials.create(Keys.createEcKeyPair());
    }

    @Test
    @DisplayName("管理員私鑰簽的 jar 驗證通過；內容被改、簽署者不在名單都不通過")
    void signAndVerify() throws Exception {
        Credentials admin = newKey();
        List<String> trusted = List.of(admin.getAddress());
        Path j = jar("hiba-core-0.0.1.jar", "jar bytes v1");
        JSONObject sig = JarSignature.sign(j, admin, 1_000);

        JarSignature.Result ok = JarSignature.verify(j, sig, null, trusted);
        assertThat(ok.ok()).as(ok.reason()).isTrue();
        assertThat(ok.signer()).isEqualToIgnoringCase(admin.getAddress());
        assertThat(sig.getString("format")).isEqualTo(JarSignature.FORMAT);

        Files.writeString(j, "jar bytes v1 + backdoor");
        assertThat(JarSignature.verify(j, sig, null, trusted).reason()).contains("does not match");

        Path j2 = jar("other.jar", "jar bytes v2");
        JSONObject bySomeoneElse = JarSignature.sign(j2, newKey(), 2_000);
        assertThat(JarSignature.verify(j2, bySomeoneElse, null, trusted).reason()).contains("not a trusted release key");
    }

    @Test
    @DisplayName("簽章時間不比目前安裝版新就拒絕（防止換回舊版）；回復要重新簽")
    void downgrade() throws Exception {
        Credentials admin = newKey();
        List<String> trusted = List.of(admin.getAddress());
        Path j = jar("hiba-core-0.0.1.jar", "old but signed");
        JSONObject oldSig = JarSignature.sign(j, admin, 1_000);
        JSONObject installed = new JSONObject().put("signedAt", 5_000);

        assertThat(JarSignature.verify(j, oldSig, installed, trusted).reason()).contains("downgrade");
        assertThat(JarSignature.verify(j, JarSignature.sign(j, admin, 5_000), installed, trusted).ok()).isFalse();
        assertThat(JarSignature.verify(j, JarSignature.sign(j, admin, 6_000), installed, trusted).ok()).isTrue();
    }

    @Test
    @DisplayName("竄改簽章欄位（時間、雜湊、簽章長度、格式）都不通過")
    void tamperedFields() throws Exception {
        Credentials admin = newKey();
        List<String> trusted = List.of(admin.getAddress());
        Path j = jar("hiba-core-0.0.1.jar", "content");
        JSONObject sig = JarSignature.sign(j, admin, 1_000);

        JSONObject later = new JSONObject(sig.toString()).put("signedAt", 9_999_999);
        assertThat(JarSignature.verify(j, later, null, trusted).ok()).isFalse(); // 改時間＝簽章對不上，簽署者變成別的位址

        JSONObject shortSig = new JSONObject(sig.toString()).put("signature", "0x1234");
        assertThat(JarSignature.verify(j, shortSig, null, trusted).reason()).contains("65 bytes");

        JSONObject other = new JSONObject(sig.toString()).put("format", "SOMETHING-ELSE");
        assertThat(JarSignature.verify(j, other, null, trusted).reason()).contains("format");

        JSONObject missing = new JSONObject(sig.toString());
        missing.remove("sha256");
        assertThat(JarSignature.verify(j, missing, null, trusted).reason()).contains("malformed");
    }

    @Test
    @DisplayName("指令列：sign 寫出簽章檔、verify 結束碼；私鑰格式錯誤時不印出內容")
    void commandLine() throws Exception {
        Credentials admin = newKey();
        Path key = dir.resolve("admin.key");
        String hex = String.format("%64s", admin.getEcKeyPair().getPrivateKey().toString(16)).replace(' ', '0');
        Files.writeString(key, hex + "\n");
        Path j = jar("hiba-core-0.0.1.jar", "cli");
        Path out = dir.resolve("hiba-core-0.0.1.jar.sig");

        assertThat(JarSignature.run(new String[] {"sign", j.toString(), key.toString(), out.toString()})).isEqualTo(0);
        assertThat(new JSONObject(Files.readString(out)).getString("signer")).isEqualToIgnoringCase(admin.getAddress());
        // 測試金鑰不在正式名單 → verify 不通過（結束碼 1）
        assertThat(JarSignature.run(new String[] {"verify", j.toString(), out.toString()})).isEqualTo(1);
        assertThat(JarSignature.run(new String[] {"verify", j.toString(), dir.resolve("none.sig").toString()})).isEqualTo(1);
        assertThat(JarSignature.run(new String[] {"bogus"})).isEqualTo(2);

        Path badKey = dir.resolve("bad.key");
        Files.writeString(badKey, "secret-but-not-hex");
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        java.io.PrintStream old = System.out;
        System.setOut(new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            assertThat(JarSignature.run(new String[] {"sign", j.toString(), badKey.toString(), out.toString()})).isEqualTo(1);
        } finally {
            System.setOut(old);
        }
        assertThat(buf.toString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("secret");
    }

    @Test
    @DisplayName("正式發版金鑰是離線管理員私鑰的位址")
    void trustedSigner() {
        assertThat(JarSignature.TRUSTED_SIGNERS).containsExactly("0xd98f37c898e311c40842e7ae00603c375d41bac5");
    }
}
