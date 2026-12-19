import unittest
from unittest.mock import patch

import bench_android_cpu as cpu


def output(path="armv8", count=51):
    reply = "bestmove e2e4 ponder c7c5\n"
    return (
        f"info string ChessPilot CPU {path}\n"
        + reply * count
        + "Total time (ms) : 1200\nNodes searched  : 170203\nNodes/second    : 141835\n"
    )


class AndroidBenchTest(unittest.TestCase):
    def test_package_variants_probe_real_executables(self):
        root = "/data/app/~~key==/com.chessassist-code=="
        binary = root + "/lib/arm64/libstockfish.so"
        for pm, package in [
            ("package:" + root + "/base.apk\npackage:" + root + "/split_config.apk\n", ""),
            ("", "  legacyNativeLibraryDir=" + root + "/lib\n"),
            ("", "  nativeLibraryDir=" + root + "/lib/arm64\n"),
        ]:
            with self.subTest(package=package), patch.object(cpu, "shell", side_effect=[pm, package, binary + "\n"]) as shell:
                self.assertEqual(binary, cpu.find_binary(["adb"]))
                self.assertIn(binary, shell.call_args.args[1])

    def test_no_guesses_if_not_installed(self):
        with patch.object(cpu, "shell", return_value=""), self.assertRaisesRegex(RuntimeError, "ARM64"):
            cpu.find_binary(["adb"])

    def test_complete_bench_matches_across_cpu_paths(self):
        baseline = cpu.parse_bench(output(), True)
        auto = cpu.parse_bench(output("armv8-dotprod").replace("\n", "\r\n"), False)
        cpu.verify([baseline, auto])
        self.assertEqual(51, auto["positions"])
        self.assertEqual(170203, auto["nodes"])
        self.assertEqual("armv8-dotprod", auto["cpu"])

    def test_reject_wrong_path_truncation_or_incomplete_output(self):
        for invalid in (output("armv8-dotprod"), output("other"), output(count=50), output()[:-25]):
            with self.subTest(size=len(invalid)), self.assertRaises(RuntimeError):
                cpu.parse_bench(invalid, True)

    def test_reject_different_nodes_moves_or_ponder(self):
        baseline = cpu.parse_bench(output(), True)
        for before, after in (("170203", "170204"), ("e2e4", "d2d4"), ("c7c5", "e7e5"), ("141835", "0")):
            other = cpu.parse_bench(output().replace(before, after, 1), False)
            with self.subTest(before=before), self.assertRaises(RuntimeError):
                cpu.verify([baseline, other])


if __name__ == "__main__":
    unittest.main()
