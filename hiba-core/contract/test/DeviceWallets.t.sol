// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

import "../HiBAGovernance.sol";
import "../DeviceWallets.sol";
import "../ValidatorRegistry.sol";

/// forge 的 cheatcode（不依賴 forge-std）
interface CheatsDW {
    function warp(uint256) external;
    function prank(address) external;
    function expectRevert(bytes calldata) external;
}

/// TPMDeviceRegistry 的替身：owner／admins／isDeviceActive／getRegisteredDevices
contract MockDeviceRegistry {
    address public owner;
    mapping(address => bool) public admins;
    string[] private devices;
    mapping(string => bool) private active;

    constructor(address owner_) {
        owner = owner_;
    }

    function add(string memory ek) external {
        devices.push(ek);
        active[ek] = true;
    }

    function setActive(string memory ek, bool on) external {
        active[ek] = on;
    }

    function isDeviceActive(string calldata ek) external view returns (bool) {
        return active[ek];
    }

    function getRegisteredDevices(uint256 offset, uint256 limit)
        external
        view
        returns (string[] memory list, uint256 total)
    {
        total = devices.length;
        if (offset >= total || limit == 0) {
            return (new string[](0), total);
        }
        uint256 end = offset + limit > total ? total : offset + limit;
        list = new string[](end - offset);
        for (uint256 i = offset; i < end; i++) {
            list[i - offset] = devices[i];
        }
    }
}

/**
 * 整合測試：真的 HiBAGovernance + DeviceWallets + ValidatorRegistry（交給治理合約後）。
 * 管理員（本測試合約）＝登記設備、第一次綁定錢包的那把私鑰。
 */
contract DeviceWalletsTest {
    CheatsDW constant vm = CheatsDW(address(uint160(uint256(keccak256("hevm cheat code")))));

    MockDeviceRegistry devs;
    DeviceWallets wallets;
    ValidatorRegistry vr;
    HiBAGovernance gov;

    address constant RECOVERY = address(0xBEEF);
    address constant OUTSIDER = address(0xBAD);
    address constant NEW_WALLET = address(0xC0FFEE);
    address[5] voters = [address(0xA1), address(0xA2), address(0xA3), address(0xA4), address(0xA5)];
    string[5] eks = ["EK1", "EK2", "EK3", "EK4", "EK5"];

    function setUp() public {
        vm.warp(1_000_000);
        devs = new MockDeviceRegistry(address(this));
        for (uint256 i = 0; i < 5; i++) {
            devs.add(eks[i]);
        }
        wallets = new DeviceWallets(address(devs));
        for (uint256 i = 0; i < 5; i++) {
            wallets.bind(eks[i], voters[i]);
        }
        vr = new ValidatorRegistry(address(devs));
        gov = new HiBAGovernance(address(vr), address(wallets), RECOVERY, 7 days, 7 days);
        wallets.setGovernance(address(gov));
        vr.transferOwnership(address(gov));
    }

    // ------------------------------------------------------------ helpers

    function _pass(address target, bytes memory data) private returns (uint256 id) {
        vm.prank(voters[0]);
        id = gov.propose(target, data, "t");
        vm.prank(voters[1]);
        gov.approve(id);
        vm.prank(voters[2]);
        gov.approve(id);
        gov.execute(id);
    }

    function _validatorCount() private view returns (uint256) {
        (, , string[] memory list, , ) = vr.getValidatorSet();
        return list.length;
    }

    // ------------------------------------------------------------ 第一次綁定：管理員

    function test_adminFirstBind() public {
        devs.add("EK6");
        wallets.bind("EK6", address(0xA6));
        require(keccak256(bytes(wallets.getDeviceOfWallet(address(0xA6)))) == keccak256("EK6"), "bound");
        require(wallets.getWalletOfDevice("EK6") == address(0xA6), "reverse");
        require(wallets.boundDeviceCount() == 6, "listed");
    }

    function test_adminCannotRebindBoundDevice() public {
        vm.expectRevert(bytes("device already has a wallet; rebinding needs a governance vote"));
        wallets.bind("EK1", NEW_WALLET);
    }

    function test_adminCannotCallRebindOrUnbind() public {
        vm.expectRevert(bytes("only governance"));
        wallets.rebind("EK1", NEW_WALLET);
        vm.expectRevert(bytes("only governance"));
        wallets.unbind("EK1");
    }

    function test_outsiderCannotBind() public {
        devs.add("EK6");
        vm.prank(OUTSIDER);
        vm.expectRevert(bytes("only the device registry admin"));
        wallets.bind("EK6", address(0xA6));
    }

    function test_bindNeedsActiveDeviceAndFreeWallet() public {
        vm.expectRevert(bytes("device is revoked or not registered"));
        wallets.bind("NOPE", address(0xA6));
        devs.add("EK6");
        vm.expectRevert(bytes("wallet is already bound to a device"));
        wallets.bind("EK6", voters[0]);
    }

    function test_governanceSetOnlyOnceByDeployer() public {
        vm.expectRevert(bytes("only governance"));
        wallets.setGovernance(OUTSIDER);
        // 治理合約自己可以換（例如換新版治理合約）
        _pass(address(wallets), abi.encodeWithSignature("setGovernance(address)", address(0x1234)));
        require(wallets.governance() == address(0x1234), "moved");
    }

    // ------------------------------------------------------------ 改綁、解除：投票

    function test_rebindByVote() public {
        // EK5 先對一個提案投票，改綁後新錢包不能再投同一個提案（一個 EK 一票）
        vm.prank(voters[0]);
        uint256 other = gov.propose(address(vr), abi.encodeWithSignature("setDefaultDomain(string)", "x"), "o");
        vm.prank(voters[4]);
        gov.approve(other);

        _pass(address(wallets), abi.encodeWithSignature("rebind(string,address)", "EK5", NEW_WALLET));
        require(wallets.getWalletOfDevice("EK5") == NEW_WALLET, "rebound");
        require(bytes(wallets.getDeviceOfWallet(voters[4])).length == 0, "old wallet cleared");
        require(bytes(gov.voterEkOf(voters[4])).length == 0, "old wallet cannot vote");
        require(keccak256(bytes(gov.voterEkOf(NEW_WALLET))) == keccak256("EK5"), "new wallet votes");

        vm.prank(NEW_WALLET);
        vm.expectRevert(bytes("already voted"));
        gov.approve(other);
    }

    function test_rebindToWalletOfAnotherDeviceFails() public {
        vm.prank(voters[0]);
        uint256 id = gov.propose(address(wallets), abi.encodeWithSignature("rebind(string,address)", "EK5", voters[1]), "t");
        vm.prank(voters[1]);
        gov.approve(id);
        vm.prank(voters[2]);
        gov.approve(id);
        vm.expectRevert(bytes("wallet is already bound to a device"));
        gov.execute(id);
    }

    function test_unbindByVote() public {
        _pass(address(wallets), abi.encodeWithSignature("unbind(string)", "EK4"));
        require(wallets.getWalletOfDevice("EK4") == address(0), "unbound");
        // 解除後管理員可以再做「第一次綁定」
        wallets.bind("EK4", NEW_WALLET);
        require(wallets.getWalletOfDevice("EK4") == NEW_WALLET, "bound again");
    }

    // ------------------------------------------------------------ ValidatorRegistry 交給治理合約

    function test_adminKeyLosesValidatorControl() public {
        require(vr.owner() == address(gov), "owner is governance");
        require(!vr.admins(address(this)), "old admin removed");
        vm.expectRevert(bytes("Only admin"));
        vr.suspendValidator("EK5");
    }

    function test_suspendAndResumeByVote() public {
        require(_validatorCount() == 5, "5 validators");
        _pass(address(vr), abi.encodeWithSignature("suspendValidator(string)", "EK5"));
        require(_validatorCount() == 4, "suspended");
        require(bytes(gov.voterEkOf(voters[4])).length == 0, "suspended device cannot vote");
        // 名單變了：新提案以 4 台計算，過半數 3
        vm.prank(voters[0]);
        uint256 id = gov.propose(address(vr), abi.encodeWithSignature("resumeValidator(string)", "EK5"), "r");
        (, uint256 n, uint256 required, , , , , ) = gov.getProposalState(id);
        require(n == 4 && required == 3, "4 voters, need 3");
        vm.prank(voters[1]);
        gov.approve(id);
        vm.prank(voters[2]);
        gov.approve(id);
        gov.execute(id);
        require(_validatorCount() == 5, "resumed");
    }

    function test_domainByVote() public {
        _pass(address(vr), abi.encodeWithSignature("setDomain(string,string)", "EK1", "site-b"));
        (string memory d, , , , ) = vr.getValidator("EK1");
        require(keccak256(bytes(d)) == keccak256("site-b"), "domain");
    }

    function test_suspendMakesPendingProposalsStale() public {
        vm.prank(voters[0]);
        uint256 pending = gov.propose(address(vr), abi.encodeWithSignature("setDefaultDomain(string)", "x"), "p");
        _pass(address(vr), abi.encodeWithSignature("suspendValidator(string)", "EK5"));
        (uint8 st, , , , , , , ) = gov.getProposalState(pending);
        require(st == 4, "stale");
    }

    function test_recoveryKeyCanResumeAfterDelay() public {
        _pass(address(vr), abi.encodeWithSignature("suspendValidator(string)", "EK5"));
        vm.prank(RECOVERY);
        uint256 id = gov.proposeRecovery(address(vr), abi.encodeWithSignature("resumeValidator(string)", "EK5"), "rec");
        vm.expectRevert(bytes("recovery delay not over"));
        gov.execute(id);
        vm.warp(block.timestamp + 7 days);
        gov.execute(id);
        require(_validatorCount() == 5, "resumed by recovery");
    }

    function test_recoveryVetoedByMajority() public {
        vm.prank(RECOVERY);
        uint256 id = gov.proposeRecovery(address(vr), abi.encodeWithSignature("suspendValidator(string)", "EK1"), "bad");
        vm.prank(voters[1]);
        gov.reject(id);
        vm.prank(voters[2]);
        gov.reject(id);
        vm.prank(voters[3]);
        gov.reject(id);
        (uint8 st, , , , , , , ) = gov.getProposalState(id);
        require(st == 2, "vetoed");
        vm.warp(block.timestamp + 7 days);
        vm.expectRevert(bytes("proposal is not pending"));
        gov.execute(id);
        require(_validatorCount() == 5, "nothing suspended");
    }
}
