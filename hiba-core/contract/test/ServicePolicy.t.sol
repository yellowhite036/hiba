// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

import "../ServicePolicy.sol";

/// forge 的 cheatcode（不依賴 forge-std）
interface VmP {
    function prank(address) external;
    function expectRevert(bytes calldata) external;
}

contract ServicePolicyTest {
    VmP constant vm = VmP(address(uint160(uint256(keccak256("hevm cheat code")))));
    address constant GOV = address(0xA11CE);

    ServicePolicy p;

    function setUp() public {
        string[] memory n = new string[](3);
        uint8[] memory l = new uint8[](3);
        (n[0], l[0]) = ("getFile", 1);
        (n[1], l[1]) = ("NTP", 3);
        (n[2], l[2]) = ("BlockchainFileIntegrity", 0);
        p = new ServicePolicy(GOV, n, l);
    }

    function _eq(string memory a, string memory b) private pure returns (bool) {
        return keccak256(bytes(a)) == keccak256(bytes(b));
    }

    function testInitialServicesAndDefaults() public view {
        (uint8 lv, bool listed) = p.levelOf("getFile");
        require(lv == 1 && listed, "getFile L1");
        (lv, listed) = p.levelOf("NTP");
        require(lv == 3 && listed, "NTP L3");
        (lv, listed) = p.levelOf("unknownService");
        require(lv == 3 && !listed, "unlisted is L3");
        require(p.version() == 1, "version 1");
        require(p.reviewTimeout() == 600, "10 minutes");
        (uint256 v, string[] memory names, uint8[] memory levels) = p.getServices();
        require(v == 1 && names.length == 3 && levels.length == 3, "3 services");
        require(_eq(names[2], "BlockchainFileIntegrity") && levels[2] == 0, "order kept");
    }

    function testRequiredSignatures() public view {
        // 5 台：過半數 3、BFT 4
        require(p.requiredSignatures(0, 5) == 3, "L0 3/5");
        require(p.requiredSignatures(1, 5) == 3, "L1 3/5");
        require(p.requiredSignatures(2, 5) == 4, "L2 4/5");
        require(p.requiredSignatures(3, 5) == 4, "L3 4/5");
        // 4 台：BFT 3；1 台：1
        require(p.requiredSignatures(2, 4) == 3, "L2 3/4");
        require(p.requiredSignatures(3, 1) == 1, "L3 1/1");
        (, uint8[] memory num, uint8[] memory den, uint8[] memory rev, uint256 t) = p.getRules();
        require(num[3] == 2 && den[3] == 3 && rev[3] == 1 && rev[2] == 0 && t == 600, "rules");
    }

    function testOnlyGovernance() public {
        string[] memory n = new string[](1);
        uint8[] memory l = new uint8[](1);
        (n[0], l[0]) = ("getFile", 0);
        vm.expectRevert(bytes("only governance"));
        p.setServices(n, l);
        vm.expectRevert(bytes("only governance"));
        p.removeService("getFile");
        vm.expectRevert(bytes("only governance"));
        p.setRule(1, 1, 2, 0);
        vm.expectRevert(bytes("only governance"));
        p.setReviewTimeout(900);
        vm.expectRevert(bytes("only governance"));
        p.setGovernance(address(this));
    }

    function testSetAndRemoveServices() public {
        string[] memory n = new string[](2);
        uint8[] memory l = new uint8[](2);
        (n[0], l[0]) = ("getFile", 2);
        (n[1], l[1]) = ("trainDeepModel", 2);
        vm.prank(GOV);
        p.setServices(n, l);
        (uint8 lv, ) = p.levelOf("getFile");
        require(lv == 2, "getFile now L2");
        (lv, ) = p.levelOf("trainDeepModel");
        require(lv == 2, "new service");
        require(p.version() == 2, "version bumped once per call");

        vm.prank(GOV);
        p.removeService("getFile");
        bool listed;
        (lv, listed) = p.levelOf("getFile");
        require(lv == 3 && !listed, "removed is L3");
        (, string[] memory names, ) = p.getServices();
        require(names.length == 3, "3 left");
        // 移到空位的服務仍查得到，也還能再移除
        (lv, listed) = p.levelOf("trainDeepModel");
        require(lv == 2 && listed, "moved entry intact");
        vm.prank(GOV);
        p.removeService("trainDeepModel");
        vm.prank(GOV);
        vm.expectRevert(bytes("service not listed"));
        p.removeService("getFile");
    }

    function testBadInput() public {
        string[] memory n = new string[](1);
        uint8[] memory l = new uint8[](1);
        (n[0], l[0]) = ("x", 4);
        vm.prank(GOV);
        vm.expectRevert(bytes("level must be 0-3"));
        p.setServices(n, l);
        (n[0], l[0]) = ("", 1);
        vm.prank(GOV);
        vm.expectRevert(bytes("service name must be 1-64 bytes"));
        p.setServices(n, l);
        vm.prank(GOV);
        vm.expectRevert(bytes("need 0 <= num < den"));
        p.setRule(1, 2, 2, 0);
        vm.prank(GOV);
        vm.expectRevert(bytes("review timeout must be 60 s to 7 days"));
        p.setReviewTimeout(10);
    }

    function testRulesStayOrdered() public {
        // L3 不能比 L2 鬆
        vm.prank(GOV);
        vm.expectRevert(bytes("stricter than the level below is required"));
        p.setRule(3, 1, 2, 1);
        vm.prank(GOV);
        vm.expectRevert(bytes("level 3 needs at least 1 reviewer"));
        p.setRule(3, 2, 3, 0);
        // L2 和 L1 一樣是允許的（不比較鬆）
        vm.prank(GOV);
        p.setRule(2, 1, 2, 0);
        vm.prank(GOV);
        p.setRule(2, 2, 3, 0);
        // L1 不能比 L2 嚴
        vm.prank(GOV);
        vm.expectRevert(bytes("cannot be stricter than the level above"));
        p.setRule(1, 3, 4, 0);
        // 加嚴 L3：3/4 且 2 人核准
        vm.prank(GOV);
        p.setRule(3, 3, 4, 2);
        require(p.requiredSignatures(3, 5) == 4, "floor(15/4)+1 = 4");
        require(p.requiredSignatures(3, 8) == 7, "floor(24/4)+1 = 7");
        vm.prank(GOV);
        p.setReviewTimeout(1800);
        require(p.reviewTimeout() == 1800 && p.version() == 5, "timeout and version");
    }
}
