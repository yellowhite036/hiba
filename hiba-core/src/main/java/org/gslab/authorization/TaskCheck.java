package org.gslab.authorization;

import org.gslab.authorization.ValidatorRegistryClient.ValidatorSet;

/**
 * Validator 簽章前的一項檢查（可插拔）。每台 Validator 用同樣的檢查、同樣的鏈上資料，必須得到同樣的結論，
 * 簽章才能形成共識，所以檢查只能依據憑證內容、鏈上資料與本機設定，不能依據會因時因地不同的判斷
 * （本機設定只能讓這台比較嚴，不能比較鬆）。
 */
@FunctionalInterface
public interface TaskCheck {

    /**
     * @param cert 要審核的授權請求（提出者的 TPM 簽章尚未驗證，由 "requester" 檢查負責）
     * @param set  目前的鏈上 Validator 名單
     */
    Decision check(AuthorizationCertificate cert, ValidatorSet set);
}
