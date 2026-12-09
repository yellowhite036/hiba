// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

import "../HiBAGovernance.sol";
import "../InitiatorRegistry.sol";

/// forge 的 cheatcode（不依賴 forge-std）
interface Vm {
    function warp(uint256) external;
    function prank(address) external;
    function expectRevert(bytes calldata) external;
}

contract MockValidators {
    string[] public eks;

    function set(string[] memory list) external {
        delete eks;
        for (uint256 i = 0; i < list.length; i++) {
            eks.push(list[i]);
        }
    }

    function getValidatorSet()
        external
        view
        returns (uint256, uint256, string[] memory, string[] memory, string[] memory)
    {
        string[] memory none = new string[](eks.length);
        return (1, eks.length / 2 + 1, eks, none, none);
    }
}

contract MockWallets {
    mapping(address => string) public deviceOf;

    function bind(address wallet, string memory ek) external {
        deviceOf[wallet] = ek;
    }

    function getDeviceOfWallet(address wallet) external view returns (string memory) {
        return deviceOf[wallet];
    }
}

contract Target {
    uint256 public value;

    function setValue(uint256 v) external {
        require(v != 13, "unlucky");
        value = v;
    }
}

contract HiBAGovernanceTest {
    Vm constant vm = Vm(address(uint160(uint256(keccak256("hevm cheat code")))));

    MockValidators vals;
    MockWallets wallets;
    HiBAGovernance gov;
    InitiatorRegistry reg;
    Target target;

    address constant RECOVERY = address(0xBEEF);
    address constant OUTSIDER = address(0xBAD);
    address[5] voters = [address(0xA1), address(0xA2), address(0xA3), address(0xA4), address(0xA5)];
    string[5] eks = ["EK1", "EK2", "EK3", "EK4", "EK5"];

    function setUp() public {
        vm.warp(1_000_000);
        vals = new MockValidators();
        wallets = new MockWallets();
        string[] memory list = new string[](5);
        for (uint256 i = 0; i < 5; i++) {
            list[i] = eks[i];
            wallets.bind(voters[i], eks[i]);
        }
        vals.set(list);
        gov = new HiBAGovernance(address(vals), address(wallets), RECOVERY, 7 days, 7 days);
        reg = new InitiatorRegistry(address(gov));
        target = new Target();
    }

    // ------------------------------------------------------------------ helpers

    function _grantData(string memory ek, string memory service) internal pure returns (bytes memory) {
        return abi.encodeWithSelector(InitiatorRegistry.grant.selector, ek, service);
    }

    function _propose(uint256 voter, address t, bytes memory data) internal returns (uint256) {
        vm.prank(voters[voter]);
        return gov.propose(t, data, "test");
    }

    function _approve(uint256 voter, uint256 id) internal {
        vm.prank(voters[voter]);
        gov.approve(id);
    }

    function _reject(uint256 voter, uint256 id) internal {
        vm.prank(voters[voter]);
        gov.reject(id);
    }

    function _status(uint256 id) internal view returns (uint8 s) {
        (s, , , , , , , ) = gov.getProposalState(id);
    }

    function _eq(uint256 a, uint256 b, string memory what) internal pure {
        require(a == b, what);
    }

    // ------------------------------------------------------------------ 一般提案

    function test_majorityGrantsInitiator() public {
        uint256 id = _propose(0, address(reg), _grantData("EK205", "getFile"));
        (, uint256 n, uint256 req, uint256 yes, , , , ) = gov.getProposalState(id);
        _eq(n, 5, "voters");
        _eq(req, 3, "required = floor(5/2)+1");
        _eq(yes, 1, "proposer counts as approval");

        vm.expectRevert(bytes("not enough approvals"));
        gov.execute(id);

        _approve(1, id);
        _approve(2, id);
        gov.execute(id); // 任何人都可以執行
        _eq(_status(id), gov.EXECUTED(), "executed");
        require(reg.isAllowed("EK205", "getFile"), "granted");
        require(!reg.isAllowed("EK205", "trainDeepModel"), "only that service");
        _eq(reg.version(), 1, "version");

        vm.expectRevert(bytes("proposal is not pending"));
        gov.execute(id);
    }

    function test_wildcardAndRevoke() public {
        uint256 id = _propose(0, address(reg), _grantData("EK12", "*"));
        _approve(1, id);
        _approve(2, id);
        gov.execute(id);
        require(reg.isAllowed("EK12", "anything"), "wildcard");

        uint256 id2 = _propose(3, address(reg), abi.encodeWithSelector(InitiatorRegistry.revoke.selector, "EK12", "*"));
        _approve(4, id2);
        _approve(0, id2);
        gov.execute(id2);
        require(!reg.isAllowed("EK12", "anything"), "revoked");
        _eq(reg.grantCount(), 1, "one entry");
    }

    function test_onlyActiveValidatorsVote() public {
        vm.prank(OUTSIDER);
        vm.expectRevert(bytes("wallet not bound to a device"));
        gov.propose(address(reg), _grantData("X", "*"), "x");

        wallets.bind(OUTSIDER, "EK-not-validator");
        vm.prank(OUTSIDER);
        vm.expectRevert(bytes("not an active validator"));
        gov.propose(address(reg), _grantData("X", "*"), "x");
    }

    function test_noDoubleVote() public {
        uint256 id = _propose(0, address(reg), _grantData("EK205", "getFile"));
        vm.prank(voters[0]);
        vm.expectRevert(bytes("already voted"));
        gov.approve(id);

        // 換一個錢包但綁到同一個 EK：還是同一票
        wallets.bind(address(0xC0), "EK1");
        vm.prank(address(0xC0));
        vm.expectRevert(bytes("already voted"));
        gov.reject(id);
    }

    function test_rejectedWhenItCannotPass() public {
        uint256 id = _propose(0, address(reg), _grantData("EK205", "getFile"));
        _reject(1, id);
        _reject(2, id);
        _eq(_status(id), gov.PENDING(), "2 of 5 against: can still pass");
        _reject(3, id);
        _eq(_status(id), gov.REJECTED(), "3 of 5 against: rejected");
        vm.prank(voters[4]);
        vm.expectRevert(bytes("proposal is not pending"));
        gov.approve(id);
    }

    function test_expires() public {
        uint256 id = _propose(0, address(reg), _grantData("EK205", "getFile"));
        _approve(1, id);
        vm.warp(block.timestamp + 7 days);
        _eq(_status(id), gov.EXPIRED(), "expired");
        vm.prank(voters[2]);
        vm.expectRevert(bytes("proposal expired"));
        gov.approve(id);
    }

    function test_staleWhenValidatorSetChanges() public {
        uint256 id = _propose(0, address(reg), _grantData("EK205", "getFile"));
        _approve(1, id);
        _approve(2, id);
        string[] memory four = new string[](4);
        for (uint256 i = 0; i < 4; i++) {
            four[i] = eks[i];
        }
        vals.set(four); // EK5 停用
        _eq(_status(id), gov.STALE(), "stale");
        vm.expectRevert(bytes("validator set changed; propose again"));
        gov.execute(id);

        // 新提案用新名單：4 台要 3 票
        uint256 id2 = _propose(0, address(reg), _grantData("EK205", "getFile"));
        (, uint256 n, uint256 req, , , , , ) = gov.getProposalState(id2);
        _eq(n, 4, "voters");
        _eq(req, 3, "required");
    }

    function test_failedCallKeepsProposalPending() public {
        uint256 id = _propose(0, address(target), abi.encodeWithSelector(Target.setValue.selector, 13));
        _approve(1, id);
        _approve(2, id);
        vm.expectRevert(bytes("unlucky"));
        gov.execute(id);
        _eq(_status(id), gov.PENDING(), "still pending");
    }

    // ------------------------------------------------------------------ 本合約的設定

    function test_selfSettingsOnlyViaProposal() public {
        vm.prank(RECOVERY);
        vm.expectRevert(bytes("only via an executed proposal"));
        gov.setParams(1 days, 0);

        uint256 id = _propose(0, address(gov), abi.encodeWithSelector(HiBAGovernance.setParams.selector, 2 days, 3 days));
        _approve(1, id);
        _approve(2, id);
        gov.execute(id);
        _eq(gov.proposalLifetime(), 2 days, "lifetime");
        _eq(gov.recoveryDelay(), 3 days, "delay");
    }

    function test_registryOnlyGovernance() public {
        vm.prank(RECOVERY);
        vm.expectRevert(bytes("only governance"));
        reg.grant("EK205", "*");
    }

    // ------------------------------------------------------------------ 復原金鑰

    function test_recoveryWaitsAndCanBeVetoed() public {
        vm.prank(voters[0]);
        vm.expectRevert(bytes("only the recovery key"));
        gov.proposeRecovery(address(reg), _grantData("EKNEW", "*"), "r");

        vm.prank(RECOVERY);
        uint256 id = gov.proposeRecovery(address(reg), _grantData("EKNEW", "*"), "replace dead validators");
        vm.prank(voters[0]);
        vm.expectRevert(bytes("recovery proposals can only be rejected"));
        gov.approve(id);

        vm.expectRevert(bytes("recovery delay not over"));
        gov.execute(id);

        _reject(0, id);
        _reject(1, id); // 2 of 5：還不夠否決
        vm.warp(block.timestamp + 7 days);
        gov.execute(id);
        require(reg.isAllowed("EKNEW", "x"), "recovery executed");
    }

    function test_recoveryVetoedByMajority() public {
        vm.prank(RECOVERY);
        uint256 id = gov.proposeRecovery(address(reg), _grantData("EKNEW", "*"), "r");
        _reject(0, id);
        _reject(1, id);
        _reject(2, id);
        _eq(_status(id), gov.REJECTED(), "vetoed");
        vm.warp(block.timestamp + 8 days);
        vm.expectRevert(bytes("proposal is not pending"));
        gov.execute(id);
    }

    function test_recoveryKeyCanBeRemoved() public {
        uint256 id = _propose(0, address(gov), abi.encodeWithSelector(HiBAGovernance.setRecoveryKey.selector, address(0)));
        _approve(1, id);
        _approve(2, id);
        gov.execute(id);
        vm.prank(RECOVERY);
        vm.expectRevert(bytes("only the recovery key"));
        gov.proposeRecovery(address(reg), _grantData("EKNEW", "*"), "r");
    }

    function test_voterEkOf() public view {
        require(keccak256(bytes(gov.voterEkOf(voters[0]))) == keccak256("EK1"), "voter");
        require(bytes(gov.voterEkOf(OUTSIDER)).length == 0, "outsider");
    }
}
