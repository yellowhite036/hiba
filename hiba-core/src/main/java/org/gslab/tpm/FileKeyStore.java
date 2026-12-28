package org.gslab.tpm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import org.gslab.tpm.exception.TPMConnectionException;
import org.gslab.util.PrivateFile;
import org.json.JSONObject;
import tss.Tpm;
import tss.tpm.*;

/**
 * Windows 用的 TPM 金鑰處理（不依賴 tpm2-tools，也不寫入 TPM 的持久化區）。
 *
 * <p>
 * Linux 節點把簽章金鑰持久化在 0x81000001，但 Windows 把這個 handle 留給系統自己的 SRK
 * （BitLocker、Windows Hello 等會用到），所以這裡<b>絕不寫入或清除任何持久化 handle</b>：
 * 簽章金鑰由 TPM 在 SRK 底下產生，私鑰以 TPM 加密後的形式存成檔案，只有同一顆 TPM 能載入。
 * </p>
 */
final class FileKeyStore {
    static final String FILE_NAME = "tpm_signing_key.json";
    private static final int SRK_HANDLE = 0x81000001;
    private static final int EK_HANDLE = 0x81010001;

    record SigningKey(TPM_HANDLE handle, TPMT_PUBLIC publicArea) {}

    private FileKeyStore() {}

    /** 載入檔案裡的簽章金鑰；檔案不存在就產生一把。檔案存在但載入失敗時不會重新產生（那會變成另一台裝置）。 */
    static SigningKey loadOrCreate(Tpm tpm, Path file) throws TPMConnectionException {
        boolean transientParent = false;
        TPM_HANDLE parent = null;
        try {
            parent = systemSrk(tpm);
            if (parent == null) {
                parent = tpm.CreatePrimary(
                                TPM_HANDLE.from(TPM_RH.OWNER), empty(), srkTemplate(), new byte[0], new TPMS_PCR_SELECTION[0])
                        .handle;
                transientParent = true;
            }
            if (!Files.exists(file)) {
                CreateResponse r =
                        tpm.Create(parent, empty(), signingTemplate(), new byte[0], new TPMS_PCR_SELECTION[0]);
                write(file, r.outPublic, r.outPrivate);
            }
            JSONObject o = new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
            TPMT_PUBLIC pub = TPMT_PUBLIC.fromTpm(Base64.getDecoder().decode(o.getString("public")));
            TPM2B_PRIVATE priv = TPM2B_PRIVATE.fromTpm(Base64.getDecoder().decode(o.getString("private")));
            return new SigningKey(tpm.Load(parent, priv, pub), pub);
        } catch (Exception e) {
            throw new TPMConnectionException(
                    "Cannot load the TPM signing key from " + file.toAbsolutePath()
                            + " (it only works with the TPM that created it): " + e.getMessage(),
                    e);
        } finally {
            if (transientParent) {
                tpm.FlushContext(parent);
            }
        }
    }

    /** EK 指紋：和 Linux 節點的 tpm2_createek + openssl 算法相同（公鑰 DER 的 SHA-256，大寫十六進位）。 */
    static String ekFingerprint(Tpm tpm) throws TPMConnectionException {
        try {
            byte[] der = TPMService.convertTPMPublicKeyToJava(ekPublic(tpm)).getEncoded();
            return HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
        } catch (Exception e) {
            throw new TPMConnectionException("Cannot get EK fingerprint: " + e.getMessage(), e);
        }
    }

    private static TPMT_PUBLIC ekPublic(Tpm tpm) {
        TPMT_PUBLIC template = ekTemplate();
        // 系統已經持久化標準 EK 就直接讀（一般使用者也能讀）；屬性或 policy 不同的不是標準 EK，不採用
        TPMT_PUBLIC existing = readPublic(tpm, EK_HANDLE);
        if (existing != null
                && existing.parameters instanceof TPMS_RSA_PARMS p
                && p.keyBits == 2048
                && existing.objectAttributes.toInt() == template.objectAttributes.toInt()
                && Arrays.equals(existing.authPolicy, template.authPolicy)) {
            return existing;
        }
        CreatePrimaryResponse r = tpm.CreatePrimary(
                TPM_HANDLE.from(TPM_RH.ENDORSEMENT), empty(), template, new byte[0], new TPMS_PCR_SELECTION[0]);
        tpm.FlushContext(r.handle);
        return r.outPublic;
    }

    /** Windows 的 SRK；不是儲存金鑰（例如 Linux 節點放在同一個 handle 的簽章金鑰）就回 null。 */
    private static TPM_HANDLE systemSrk(Tpm tpm) {
        TPMT_PUBLIC p = readPublic(tpm, SRK_HANDLE);
        return p != null
                        && p.objectAttributes.hasAttr(TPMA_OBJECT.restricted)
                        && p.objectAttributes.hasAttr(TPMA_OBJECT.decrypt)
                ? TPM_HANDLE.from(SRK_HANDLE)
                : null;
    }

    private static TPMT_PUBLIC readPublic(Tpm tpm, int handle) {
        try {
            return tpm.ReadPublic(TPM_HANDLE.from(handle)).outPublic;
        } catch (RuntimeException e) {
            return null; // 沒有這個 handle
        }
    }

    private static void write(Path file, TPMT_PUBLIC pub, TPM2B_PRIVATE priv) throws IOException {
        JSONObject o = new JSONObject()
                .put("public", Base64.getEncoder().encodeToString(pub.toTpm()))
                .put("private", Base64.getEncoder().encodeToString(priv.toTpm()));
        PrivateFile.create(file, o.toString(2) + "\n"); // 絕不覆蓋現有金鑰
    }

    private static TPMS_SENSITIVE_CREATE empty() {
        return new TPMS_SENSITIVE_CREATE(new byte[0], new byte[0]);
    }

    private static TPMT_PUBLIC srkTemplate() {
        return new TPMT_PUBLIC(
                TPM_ALG_ID.SHA256,
                new TPMA_OBJECT(
                        TPMA_OBJECT.restricted,
                        TPMA_OBJECT.decrypt,
                        TPMA_OBJECT.fixedTPM,
                        TPMA_OBJECT.fixedParent,
                        TPMA_OBJECT.sensitiveDataOrigin,
                        TPMA_OBJECT.userWithAuth,
                        TPMA_OBJECT.noDA),
                new byte[0],
                storageParms(),
                new TPM2B_PUBLIC_KEY_RSA(new byte[256]));
    }

    private static TPMT_PUBLIC signingTemplate() {
        return new TPMT_PUBLIC(
                TPM_ALG_ID.SHA256,
                new TPMA_OBJECT(
                        TPMA_OBJECT.sign,
                        TPMA_OBJECT.fixedTPM,
                        TPMA_OBJECT.fixedParent,
                        TPMA_OBJECT.sensitiveDataOrigin,
                        TPMA_OBJECT.userWithAuth,
                        TPMA_OBJECT.noDA),
                new byte[0],
                new TPMS_RSA_PARMS(
                        new TPMT_SYM_DEF_OBJECT(TPM_ALG_ID.NULL, 0, TPM_ALG_ID.NULL),
                        new TPMS_SCHEME_RSASSA(TPM_ALG_ID.SHA256),
                        2048,
                        0),
                new TPM2B_PUBLIC_KEY_RSA());
    }

    /** TCG EK Credential Profile 的 RSA 2048 範本；unique 必須是 256 個 0，否則會產生不同的 EK。 */
    private static TPMT_PUBLIC ekTemplate() {
        return new TPMT_PUBLIC(
                TPM_ALG_ID.SHA256,
                new TPMA_OBJECT(
                        TPMA_OBJECT.restricted,
                        TPMA_OBJECT.decrypt,
                        TPMA_OBJECT.fixedTPM,
                        TPMA_OBJECT.fixedParent,
                        TPMA_OBJECT.adminWithPolicy,
                        TPMA_OBJECT.sensitiveDataOrigin),
                TPMService.EK_POLICY_DIGEST,
                storageParms(),
                new TPM2B_PUBLIC_KEY_RSA(new byte[256]));
    }

    private static TPMS_RSA_PARMS storageParms() {
        return new TPMS_RSA_PARMS(
                new TPMT_SYM_DEF_OBJECT(TPM_ALG_ID.AES, 128, TPM_ALG_ID.CFB), new TPMS_NULL_ASYM_SCHEME(), 2048, 0);
    }
}
