package org.gslab.authorization;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.gslab.tpm.blockchain.Web3BlockchainService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;

class InitiatorRolesTest {

    @Test
    @DisplayName("自己的角色或「所有 TPM 設備」的角色，有一個就可以；都查不到才是無法確認")
    void either() {
        Optional<Boolean> yes = Optional.of(true);
        Optional<Boolean> no = Optional.of(false);
        Optional<Boolean> unknown = Optional.empty();
        assertThat(InitiatorRoles.either(() -> yes, () -> unknown)).contains(true);
        assertThat(InitiatorRoles.either(() -> no, () -> yes)).contains(true);
        assertThat(InitiatorRoles.either(() -> unknown, () -> yes)).contains(true);
        assertThat(InitiatorRoles.either(() -> no, () -> no)).contains(false);
        assertThat(InitiatorRoles.either(() -> no, () -> unknown)).isEmpty();
        assertThat(InitiatorRoles.either(() -> unknown, () -> no)).isEmpty();
    }

    @Test
    @DisplayName("鏈上：登記 \"*\" 後，沒有個別角色的設備也可以發起該服務")
    @SuppressWarnings("rawtypes")
    void allDevicesOnChain() {
        Set<String> grants = new HashSet<>(Set.of("EK205|getFile"));
        Web3BlockchainService chain = mock(Web3BlockchainService.class);
        when(chain.callView(anyString(), any(Function.class))).thenAnswer(inv -> {
            Function f = inv.getArgument(1);
            String ek = ((Utf8String) f.getInputParameters().get(0)).getValue();
            String svc = ((Utf8String) f.getInputParameters().get(1)).getValue();
            boolean ok = grants.contains(ek + "|" + svc) || grants.contains(ek + "|*");
            return Optional.of(List.<Type>of(new Bool(ok)));
        });

        InitiatorRoles roles = InitiatorRoles.onChain(chain, "0x00000000000000000000000000000000000000b2");
        assertThat(roles.allowed("EK205", "getFile")).contains(true);
        assertThat(roles.allowed("EK12", "getFile")).contains(false);

        grants.add("*|getFile");
        InitiatorRoles fresh = InitiatorRoles.onChain(chain, "0x00000000000000000000000000000000000000b2");
        assertThat(fresh.allowed("EK12", "getFile")).contains(true);
        assertThat(fresh.allowed("EK12", "trainDeepModel")).contains(false);
    }
}
