package org.gslab.tpm;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * 印出這台裝置註冊用的識別資料，並確認 TPM 真的能簽章（Windows 安裝與檢查用）。
 * <pre>java -cp hiba-core-0.0.1.jar org.gslab.tpm.TpmIdentity</pre>
 * 在 HiBA 目錄執行；Windows 第一次執行會建立 tpm_signing_key.json。不印任何私密資料。
 */
public final class TpmIdentity {
    private TpmIdentity() {}

    public static void main(String[] args) {
        int rc = 1;
        try (TPMService tpm = new TPMService()) {
            byte[] data = new byte[32];
            new SecureRandom().nextBytes(data);
            boolean ok = TPMService.verifyWithJavaCrypto(tpm.getSigningPublicKey(), data, tpm.sign(data));
            System.out.println("EK=" + tpm.getEKFingerprint());
            System.out.println(
                    "PUBLIC_KEY=" + Base64.getEncoder().encodeToString(tpm.getSigningPublicKey().getEncoded()));
            System.out.println("SIGN=" + (ok ? "OK" : "FAILED"));
            rc = ok ? 0 : 1;
        } catch (Exception e) {
            System.out.println("ERROR=" + e.getMessage());
        }
        System.exit(rc);
    }
}
