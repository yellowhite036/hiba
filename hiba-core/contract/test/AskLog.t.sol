// SPDX-License-Identifier: MIT
pragma solidity ^0.8.19;

import "../AskLog.sol";

interface VmA {
    function prank(address) external;
    function expectRevert(bytes calldata) external;
}

contract FakeDirectory {
    address public deviceRegistry;
    mapping(address => string) public getDeviceOfWallet;
    mapping(string => bool) public isDeviceActive;

    constructor() {
        deviceRegistry = address(this);
    }

    function set(address w, string calldata ek, bool active) external {
        getDeviceOfWallet[w] = ek;
        isDeviceActive[ek] = active;
    }
}

contract AskLogTest {
    VmA constant vm = VmA(address(uint160(uint256(keccak256("hevm cheat code")))));
    address constant A = address(0xA);
    address constant B = address(0xB);
    bytes32 constant ID = bytes32(uint256(1));

    FakeDirectory dir;
    AskLog log;

    function setUp() public {
        dir = new FakeDirectory();
        dir.set(A, "EK-A", true);
        dir.set(B, "EK-B", true);
        log = new AskLog(address(dir));
    }

    function _record(address from, uint8 kind, bytes32 id, bytes32 q) private {
        vm.prank(from);
        log.record(kind, id, "NewNode-A", 0, 123, q, "a", "c");
    }

    function testRecordAndCheck() public {
        require(log.check(A, 1, ID, "NewNode-A", 0, 123, "q", "a", "c") == 0, "nothing yet");
        _record(A, 1, ID, "q");
        require(log.check(A, 1, ID, "NewNode-A", 0, 123, "q", "a", "c") == 1, "same");
        require(log.check(A, 1, ID, "NewNode-A", 0, 123, "changed", "a", "c") == 2, "question changed");
        require(log.check(A, 1, ID, "NewNode-A", 0, 123, "q", "x", "c") == 2, "answer changed");
        require(log.check(A, 1, ID, "NewNode-B", 0, 123, "q", "a", "c") == 2, "peer changed");
        require(log.check(A, 1, ID, "NewNode-A", 0, 124, "q", "a", "c") == 2, "time changed");
        require(log.check(B, 1, ID, "NewNode-A", 0, 123, "q", "a", "c") == 0, "not B's");
        require(log.total() == 1, "total");
    }

    function testCannotOverwrite() public {
        _record(A, 1, ID, "q");
        vm.expectRevert(bytes("already recorded"));
        _record(A, 1, ID, "other");
        _record(A, 0, ID, "q"); // 另一種紀錄、另一台都不衝突
        _record(B, 1, ID, "q");
        require(log.total() == 3, "total");
    }

    function testOnlyActiveDevices() public {
        vm.expectRevert(bytes("not an active device wallet"));
        _record(address(0xC), 1, ID, "q");
        dir.set(A, "EK-A", false);
        vm.expectRevert(bytes("not an active device wallet"));
        _record(A, 1, ID, "q");
    }

    function testLimits() public {
        vm.expectRevert(bytes("invalid kind or outcome"));
        _record(A, 2, ID, "q");
        vm.prank(A);
        vm.expectRevert(bytes("peer too long"));
        log.record(1, ID, "12345678901234567890123456789012345678901234567890123456789012345", 0, 1, "q", "a", "c");
    }
}
