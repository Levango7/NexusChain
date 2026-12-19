#!/usr/bin/env python3
from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "ops" / "j4-sandbox-scenario.sh"
BASH = shutil.which("bash")


def posix_arg(path: Path) -> str:
    # 生成器内部 cd 到仓库根；传仓库相对路径可避免 MSYS 绝对路径转换。
    try:
        return path.resolve().relative_to(ROOT.resolve()).as_posix()
    except ValueError:
        return path.resolve().as_posix()


class J4SandboxScenarioTests(unittest.TestCase):
    def setUp(self) -> None:
        (ROOT / "build").mkdir(parents=True, exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(prefix="nexus-j4-scenario-", dir=ROOT / "build")
        self.dir = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def run_script(self, *args: str, env_extra: dict[str, str] | None = None) -> subprocess.CompletedProcess:
        env = dict(__import__("os").environ)
        if env_extra:
            env.update(env_extra)
        return subprocess.run(
            [BASH, posix_arg(SCRIPT), *args],
            cwd=ROOT,
            env=env,
            capture_output=True,
            text=True,
            check=False,
        )

    def test_usage_requires_evidence_dir(self) -> None:
        result = self.run_script()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("用法", result.stdout + result.stderr)

    def test_unreachable_gateway_degrades_gracefully(self) -> None:
        # 网关不可达时：脚本不崩溃（无 unbound variable），产出报告与机器回执，
        # 判 FAIL（HTTP 000）并以非零退出。
        result = self.run_script(
            posix_arg(self.dir / "evidence"),
            env_extra={"NEX_GATEWAY_URL": "http://127.0.0.1:9"},
        )
        combined = result.stdout + result.stderr
        self.assertNotIn("unbound variable", combined)
        self.assertNotIn("No such file or directory", combined)
        self.assertTrue((self.dir / "evidence" / "scenario-report.md").is_file())
        last = result.stdout.strip().splitlines()[-1]
        receipt = json.loads(last)
        self.assertEqual(receipt["action"], "j4-sandbox-scenario")
        self.assertIn("detail", receipt)
        self.assertGreaterEqual(receipt["detail"]["fail"], 1)
        self.assertNotEqual(result.returncode, 0)

    def test_receipt_counts_reconcile_with_report(self) -> None:
        self.run_script(
            posix_arg(self.dir / "evidence"),
            env_extra={"NEX_GATEWAY_URL": "http://127.0.0.1:9"},
        )
        last = subprocess.run(
            [BASH, posix_arg(SCRIPT), posix_arg(self.dir / "evidence")],
            cwd=ROOT,
            env={**__import__("os").environ, "NEX_GATEWAY_URL": "http://127.0.0.1:9"},
            capture_output=True,
            text=True,
            check=False,
        ).stdout.strip().splitlines()[-1]
        receipt = json.loads(last)
        detail = receipt["detail"]
        report = (self.dir / "evidence" / "scenario-report.md").read_text(encoding="utf-8")
        self.assertIn(f"PASS {detail['pass']}", report)
        self.assertIn(f"FAIL {detail['fail']}", report)
        self.assertIn(f"SKIP {detail['skip']}", report)


if __name__ == "__main__":
    unittest.main(verbosity=2)