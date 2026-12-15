package org.gslab.governance;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GovernanceClientTest {

    static final String GOV = "0x00000000000000000000000000000000000000a1";
    static final String REG = "0x00000000000000000000000000000000000000b2";
    static final String EK = "7C55477C424BC1EE301D06A0124A0000";

    @TempDir
    Path tmp;

    @Test
    @DisplayName("設定：預設沒有位址＝不啟用；env.json 可以覆寫；不合法的位址當作沒設定")
    void config() throws Exception {
        GovernanceConfig none = GovernanceConfig.load(tmp.resolve("missing.json"));
        assertThat(none.governanceEnabled()).isEqualTo(!GovernanceConfig.DEFAULT_GOVERNANCE.isEmpty());

        Path env = tmp.resolve("env.json");
        Files.writeString(env, "{\"Governance\":{\"address\":\"" + GOV + "\",\"initiatorRegistry\":\"nope\"}}");
        GovernanceConfig c = GovernanceConfig.load(env);
        assertThat(c.getGovernance()).isEqualTo(GOV);
        assertThat(c.rolesEnabled()).isFalse();
    }

    @Test
    @DisplayName("交易資料：grant/revoke 編碼後可以還原成看得懂的描述")
    void callData() {
        String grant = GovernanceClient.grantData(EK, "getFile");
        // 函式選擇子要和合約一致（cast sig "grant(string,string)" / "revoke(string,string)"）
        assertThat(grant).startsWith("0x9ef7f448");
        assertThat(GovernanceClient.revokeData(EK, "*")).startsWith("0x10b40f85");
        assertThat(GovernanceClient.describeCall(grant)).isEqualTo("grant initiator " + EK + " service getFile");
        assertThat(GovernanceClient.describeCall(GovernanceClient.revokeData(EK, "*")))
                .isEqualTo("revoke initiator " + EK + " service *");
        assertThat(GovernanceClient.describeCall("0xdeadbeef00")).isNull();
        assertThat(GovernanceClient.describeCall(GovernanceClient.grantData("*", "getFile")))
                .isEqualTo("grant all TPM devices service getFile");
    }

    @Test
    @DisplayName("交易資料：Validator 名單、投票錢包、換治理合約的呼叫都能還原成描述")
    void validatorAndWalletCalls() {
        String w = "0x00000000000000000000000000000000000000c3";
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("suspendValidator", new Utf8String(EK))))
                .isEqualTo("suspend Validator " + EK);
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("resumeValidator", new Utf8String(EK))))
                .isEqualTo("resume Validator " + EK);
        assertThat(GovernanceClient.describeCall(
                GovernanceClient.encode("setDomain", new Utf8String(EK), new Utf8String("site-b"))))
                .isEqualTo("move Validator " + EK + " to domain site-b");
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("setDefaultDomain", new Utf8String("default"))))
                .isEqualTo("set default domain default");
        assertThat(GovernanceClient.describeCall(
                GovernanceClient.encode("setRepresentative", new Utf8String(EK), new Bool(false))))
                .isEqualTo("unmark Validator " + EK + " as representative");
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("setRepresentativeAbove", new Uint256(9))))
                .isEqualTo("use representatives when a domain has more than 9 Validators");
        assertThat(GovernanceClient.describeCall(
                GovernanceClient.encode("rebind", new Utf8String(EK), new Address(w))))
                .isEqualTo("rebind voting wallet of " + EK + " to " + w);
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("unbind", new Utf8String(EK))))
                .isEqualTo("unbind voting wallet of " + EK);
        assertThat(GovernanceClient.describeCall(GovernanceClient.encode("setGovernance", new Address(GOV))))
                .isEqualTo("hand over to governance contract " + GOV);
        // 選擇子要和合約一致（cast sig）
        assertThat(GovernanceClient.encode("suspendValidator", new Utf8String(EK)))
                .startsWith(GovernanceClient.selector(GovernanceClient.SUSPEND_SIG));
        // 截斷的資料不認得
        assertThat(GovernanceClient.describeCall(GovernanceClient.selector(GovernanceClient.REBIND_SIG) + "00")).isNull();
    }

    @Test
    @DisplayName("合約錯誤訊息：Error(string) 解碼")
    void revertReason() {
        // Error("already voted")
        String data = "0x08c379a0"
                + "0000000000000000000000000000000000000000000000000000000000000020"
                + "000000000000000000000000000000000000000000000000000000000000000d"
                + "616c726561647920766f74656400000000000000000000000000000000000000";
        assertThat(GovernanceClient.decodeRevert(data)).isEqualTo("already voted");
        assertThat(GovernanceClient.decodeRevert("\"" + data + "\"")).isEqualTo("already voted");
        assertThat(GovernanceClient.decodeRevert("0x1234")).isNull();
        assertThat(GovernanceClient.decodeRevert(null)).isNull();
    }

    @Test
    @DisplayName("API：沒有設定合約 404；提案、投票只接受本機；參數錯誤回 409")
    void api() {
        GovernanceClient off = new GovernanceClient(null, new GovernanceConfig("", ""));
        assertThat(off.api("GET", "/api/gov", "", true).status()).isEqualTo(404);

        GovernanceClient gov = new GovernanceClient(null, new GovernanceConfig(GOV, REG));
        assertThat(gov.api("POST", "/api/gov/3/approve", "", false).status()).isEqualTo(403);
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"grantInitiator\"}", false).status())
                .isEqualTo(403);
        assertThat(gov.api("DELETE", "/api/gov/3", "", true).status()).isEqualTo(405);
        assertThat(gov.api("POST", "/api/gov/3/destroy", "", true).status()).isEqualTo(404);

        GovernanceClient.Reply bad = gov.api("POST", "/api/gov/propose", "{\"action\":\"grantInitiator\",\"ek\":\"xyz\"}", true);
        assertThat(bad.status()).isEqualTo(409);
        assertThat(bad.body().getString("error")).contains("ek");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"selfDestruct\"}", true).status()).isEqualTo(409);

        // 新提案種類：參數錯誤在連鏈之前就擋下
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"suspendValidator\",\"ek\":\"pi\"}", true)
                .body().getString("error")).contains("ek");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"setValidatorDomain\",\"ek\":\"" + EK
                + "\",\"domain\":\"a b\"}", true).body().getString("error")).contains("domain");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"rebindWallet\",\"ek\":\"" + EK
                + "\",\"wallet\":\"0x12\"}", true).body().getString("error")).contains("wallet");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"setRepresentative\",\"ek\":\"" + EK
                + "\"}", true).body().getString("error")).contains("representative");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"setRepresentativeAbove\"}", true)
                .body().getString("error")).contains("n (");
        assertThat(gov.api("POST", "/api/gov/propose", "{\"action\":\"selfDestruct\"}", true)
                .body().getString("error")).contains("suspendValidator");

        GovernanceClient noRoles = new GovernanceClient(null, new GovernanceConfig(GOV, ""));
        assertThat(noRoles.api("POST", "/api/gov/propose", "{\"action\":\"grantInitiator\",\"ek\":\"" + EK
                + "\",\"service\":\"*\"}", true).body().getString("error")).contains("InitiatorRegistry");
    }
}
