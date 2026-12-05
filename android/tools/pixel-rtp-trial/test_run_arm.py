from pathlib import Path
import unittest
from unittest.mock import patch

from run_arm import arm_property, check_stream, restore_legacy_policy, run


def stream(n, *, pid=123, ready=1, control=1, eligible=None, phase=1):
    observed = n if eligible is None else eligible
    return {"pid": pid, "lines": [
        f"Shared encoder: generation=2 active=1 failed=0 bitrate=256000 packets={n}",
        f"RTP boundary: ready={ready} eligible={observed} cid=66 media=9",
        "Feeding: resets_since_init=0 primer_remaining=0",
        "Feeding continuity (us): last_media=12000",
        f"Clock: phase={phase}", f"RTP trial: control={control}"]}


class ArmPreflight(unittest.TestCase):
    def test_restore_legacy_policy_only_for_our_command(self):
        state = stream(24)
        cmd = "123:2:10000:A"
        legacy = "log.tag.LibrePodsRtpTrial"
        with patch("run_arm.subprocess.check_output", return_value=cmd) as read, patch("run_arm.subprocess.run") as write:
            restore_legacy_policy("test", "log.tag.LibrePodsRtpArm", cmd, state)
            read.assert_not_called()
            write.assert_not_called()
            for enabled in (0, 1):
                state["lines"][-1] = f"RTP trial: control=1 enabled={enabled}"
                restore_legacy_policy("test", legacy, cmd, state)
                self.assertEqual(write.call_args.args[0][-2:], [legacy, "on" if enabled else "off"])
            write.reset_mock()
            read.return_value = "off"
            restore_legacy_policy("test", legacy, cmd, state)
            write.assert_not_called()

    def test_scoped_command_property_and_older_dump(self):
        state = stream(24)
        self.assertEqual(arm_property(state), "log.tag.LibrePodsRtpTrial")
        for enabled in (0, 1):
            state["lines"][-1] = f"RTP trial: control=1 enabled=0 arm_enabled={enabled}"
            self.assertEqual(arm_property(state), "log.tag.LibrePodsRtpArm")

    def test_scoped_to_steady_encoder(self):
        self.assertEqual(check_stream(stream(24), stream(64)), (123, 2))

    def test_refuses_arm_c_on_an_older_build(self):
        with patch("run_arm.snapshot", return_value=stream(24)), patch("run_arm.subprocess.run") as shell:
            with self.assertRaisesRegex(ValueError, "does not support arm C"):
                run("test", Path("."), "C")
            shell.assert_not_called()

    def test_refuses_inactive_or_changing_inputs(self):
        for overrides in ({"pid": 555}, {"ready": 0}, {"control": 0}, {"eligible": 24}, {"phase": 3}):
            with self.subTest(**overrides), self.assertRaises(ValueError):
                check_stream(stream(24), stream(64, **overrides))
        with self.assertRaises(ValueError):
            check_stream(stream(24), stream(24))
