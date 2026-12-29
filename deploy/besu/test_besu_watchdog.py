#!/usr/bin/env python3
"""besu_watchdog.py 的測試（不需要 Besu 或 Docker）：python3 test_besu_watchdog.py"""
import json, os, tempfile, unittest
from unittest import mock

import besu_watchdog as w

VALID = {"block": 10, "blockTime": 1000, "validators": 5, "online": 5, "isValidator": True}


class Pure(unittest.TestCase):
    def test_keccak(self):
        self.assertEqual(w.keccak256(b"").hex(), "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470")
        self.assertEqual(w.keccak256(b"abc").hex(), "4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45")
        self.assertEqual(len({w.keccak256(b"a" * n) for n in (134, 135, 136, 137, 272)}), 5)

    def test_quorum(self):
        self.assertEqual([w.quorum(n) for n in (1, 3, 4, 5, 6, 7)], [1, 2, 3, 4, 4, 5])

    def test_judge(self):
        self.assertEqual(w.judge(VALID, 1660, 600), "ok")
        self.assertEqual(w.judge(VALID, 1661, 600), "halted")
        self.assertEqual(w.judge({**VALID, "online": 4}, 9999, 600), "halted")
        self.assertEqual(w.judge({**VALID, "online": 3}, 9999, 600), "halted-no-quorum")

    def test_slows_down(self):
        s = {"triedBlock": 10, "tries": w.FAST_TRIES}
        self.assertFalse(w.may_restart(s, 10, 1800 * 7 + 300))
        self.assertTrue(w.may_restart(s, 10, 1800 * 7))
        self.assertTrue(w.may_restart(s, 11, 1800 * 7 + 300))


class Run(unittest.TestCase):
    """用假的時鐘跑完整流程，看有沒有呼叫 docker restart。"""
    def go(self, snaps, start=30000 * 10, dry=False, state=None):
        clock, calls, it = [start], [], iter(snaps)

        def snap():
            s = next(it)
            if isinstance(s, Exception):
                raise s
            return dict(s)
        with tempfile.TemporaryDirectory() as d, \
             mock.patch.multiple(w, HERE=d, STATE=d + "/s.json", LOG=d + "/l.log", snapshot=snap,
                                 empty_period=lambda: 600, container=lambda: "besu-node"), \
             mock.patch.object(w.time, "time", lambda: clock[0]), \
             mock.patch.object(w.time, "sleep", lambda n: clock.__setitem__(0, clock[0] + n)), \
             mock.patch.object(w.subprocess, "run", lambda a, **k: calls.append((clock[0] - start, a)) or mock.Mock(returncode=0)):
            if state:
                w.save(state)
            w.run(dry)
            return calls, w.load(), open(d + "/l.log", encoding="utf-8").read() if os.path.exists(d + "/l.log") else ""

    def test_restarts_at_the_same_second(self):
        for late in (0, 1, 5):
            calls, state, _ = self.go([VALID, VALID], start=300000 + late)
            self.assertEqual(calls, [(50 - late, ["docker", "restart", "-t", "15", "besu-node"])])
            self.assertEqual(state["tries"], 1)

    def test_leaves_it_alone(self):
        fresh = {**VALID, "blockTime": 300000 - 100}
        for snaps in ([fresh], [{**VALID, "online": 3}], [{**VALID, "isValidator": False}], [OSError("down")],
                      [VALID, {**VALID, "block": 11, "blockTime": 300030}], [VALID, {**VALID, "online": 3}], [VALID, OSError("x")]):
            self.assertEqual(self.go(snaps)[0], [], snaps)

    def test_late_start_waits_for_next_slot(self):
        self.assertEqual(self.go([VALID, VALID], start=300000 + 45)[0], [])

    def test_dry_run(self):
        calls, state, log = self.go([VALID, VALID], dry=True)
        self.assertEqual(calls, [])
        self.assertNotIn("tries", state)
        self.assertIn("試跑", log)

    def test_recovery_clears_tries(self):
        _, state, log = self.go([{**VALID, "block": 11, "blockTime": 299990}], state={"tries": 2, "triedBlock": 10, "verdict": "halted"})
        self.assertNotIn("tries", state)
        self.assertIn("ok", log)

    def test_tries_add_up(self):
        self.assertEqual(self.go([VALID, VALID], state={"tries": 2, "triedBlock": 10})[1]["tries"], 3)


if __name__ == "__main__":
    unittest.main()
