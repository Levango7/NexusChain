#!/usr/bin/env python3
"""Regression tests for Trivy issue creation and in-run deduplication."""

import contextlib
import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock


MODULE_PATH = Path(__file__).with_name("trivy-to-issues.py")
SPEC = importlib.util.spec_from_file_location("trivy_to_issues", MODULE_PATH)
triage = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(triage)


class TriageIssueCreationTest(unittest.TestCase):
    def test_created_issue_is_appended_and_deduplicates_same_cve(self):
        report = {
            "Results": [
                {
                    "Target": "image-one",
                    "Class": "os-pkgs",
                    "Vulnerabilities": [{
                        "VulnerabilityID": "CVE-2099-0001",
                        "PkgName": "libone",
                        "InstalledVersion": "1",
                        "Severity": "HIGH",
                    }],
                },
                {
                    "Target": "image-two",
                    "Class": "os-pkgs",
                    "Vulnerabilities": [{
                        "VulnerabilityID": "CVE-2099-0001",
                        "PkgName": "libtwo",
                        "InstalledVersion": "1",
                        "Severity": "HIGH",
                    }],
                },
            ]
        }
        existing = []
        with tempfile.TemporaryDirectory() as directory:
            report_path = Path(directory) / "report.json"
            report_path.write_text(json.dumps(report), encoding="utf-8")
            argv = [
                "trivy-to-issues.py",
                "--report", str(report_path),
                "--repo", "example/repository",
            ]
            with (
                mock.patch.object(sys, "argv", argv),
                mock.patch.object(triage, "list_existing_issues", return_value=existing),
                mock.patch.object(triage, "ensure_labels"),
                mock.patch.object(triage, "create_issue", return_value=9001) as create_issue,
                contextlib.redirect_stdout(io.StringIO()),
            ):
                result = triage.main()

        self.assertEqual(result, 0)
        self.assertEqual(create_issue.call_count, 1)
        self.assertEqual(len(existing), 1)
        self.assertEqual(existing[0]["number"], 9001)
        self.assertEqual(
            existing[0]["title"],
            "[Security/HIGH] CVE-2099-0001 — libone",
        )
        self.assertIn("CVE-2099-0001", existing[0]["body"])


class ListExistingIssuesTest(unittest.TestCase):
    def test_dedup_scope_keeps_open_and_closed_not_planned_only(self):
        payload = [
            {"number": 1, "title": "open", "body": "CVE-2099-0001", "state": "OPEN", "stateReason": None},
            {"number": 2, "title": "not planned", "body": "CVE-2099-0002", "state": "CLOSED", "stateReason": "NOT_PLANNED"},
            {"number": 3, "title": "completed", "body": "CVE-2099-0003", "state": "CLOSED", "stateReason": "COMPLETED"},
            {"number": 4, "title": "duplicate", "body": "CVE-2099-0004", "state": "CLOSED", "stateReason": "DUPLICATE"},
        ]
        with mock.patch.object(
            triage, "run_gh", return_value=(0, json.dumps(payload), "")
        ) as run_gh:
            issues = triage.list_existing_issues("example/repository", "upstream-watch")

        self.assertEqual([issue["number"] for issue in issues], [1, 2])
        argv = run_gh.call_args.args[0]
        self.assertEqual(argv[argv.index("--state") + 1], "all")
        self.assertEqual(argv[argv.index("--limit") + 1], "500")
        self.assertIn("stateReason", argv[argv.index("--json") + 1])

    def test_closed_not_planned_issue_deduplicates_next_scan(self):
        existing = [{
            "number": 42,
            "title": "[Security/HIGH] CVE-2099-0005 — libfive",
            "body": "tracked as closed as not planned",
            "state": "CLOSED",
            "stateReason": "NOT_PLANNED",
        }]
        with tempfile.TemporaryDirectory() as directory:
            report_path = Path(directory) / "report.json"
            report_path.write_text(json.dumps(_report("CVE-2099-0005", "libfive")), encoding="utf-8")
            argv = [
                "trivy-to-issues.py",
                "--report", str(report_path),
                "--repo", "example/repository",
            ]
            with (
                mock.patch.object(sys, "argv", argv),
                mock.patch.object(triage, "list_existing_issues", return_value=existing),
                mock.patch.object(triage, "ensure_labels"),
                mock.patch.object(triage, "create_issue") as create_issue,
                contextlib.redirect_stdout(io.StringIO()),
            ):
                result = triage.main()

        self.assertEqual(result, 0)
        create_issue.assert_not_called()


def _baseline(*entries):
    return {"schemaVersion": 1, "entries": list(entries)}


def _report(cve, pkg):
    return {
        "Results": [{
            "Target": "image-one",
            "Class": "os-pkgs",
            "Vulnerabilities": [{
                "VulnerabilityID": cve,
                "PkgName": pkg,
                "InstalledVersion": "1",
                "Severity": "HIGH",
            }],
        }]
    }


class BaselineSuppressionTest(unittest.TestCase):
    """风险接受登记表命中时不得建单 —— 防「关单 → 下一轮扫描重开」死循环。

    实测背景（2026-12-03 一天内）：#547→#811→#815、#809→#812→#816 各重开 3 轮，
    两次关单都写明「此 issue 为扫描重复自动创建」，但生成器一直没修。
    """

    def _run(self, entries, cve="CVE-2099-0002", pkg="libtwo"):
        with tempfile.TemporaryDirectory() as directory:
            report_path = Path(directory) / "report.json"
            report_path.write_text(json.dumps(_report(cve, pkg)), encoding="utf-8")
            baseline_path = Path(directory) / "trivy-baseline.json"
            baseline_path.write_text(json.dumps(_baseline(*entries)), encoding="utf-8")
            argv = [
                "trivy-to-issues.py",
                "--report", str(report_path),
                "--repo", "example/repository",
                "--baseline", str(baseline_path),
            ]
            with (
                mock.patch.object(sys, "argv", argv),
                mock.patch.object(triage, "list_existing_issues", return_value=[]),
                mock.patch.object(triage, "ensure_labels"),
                mock.patch.object(triage, "create_issue", return_value=9002) as create_issue,
                contextlib.redirect_stdout(io.StringIO()),
            ):
                result = triage.main()
        return result, create_issue

    def test_unexpired_baseline_entry_suppresses_issue_creation(self):
        result, create_issue = self._run([{
            "id": "CVE-2099-0002",
            "package": "libtwo",
            "reason": "上游无修复版",
            "expires": "2099-01-01",
        }])
        self.assertEqual(result, 0)
        create_issue.assert_not_called()

    def test_expired_baseline_entry_still_files_issue(self):
        # 到期即失效：不能因为登记表里有历史条目就永久静默。
        result, create_issue = self._run([{
            "id": "CVE-2099-0002",
            "package": "libtwo",
            "reason": "上游无修复版",
            "expires": "2000-01-01",
        }])
        self.assertEqual(result, 0)
        self.assertEqual(create_issue.call_count, 1)

    def test_same_cve_on_other_package_is_not_suppressed(self):
        # 二元组匹配：A 包的豁免不得抑制 B 包里的同一条 CVE。
        result, create_issue = self._run([{
            "id": "CVE-2099-0002",
            "package": "libother",
            "reason": "上游无修复版",
            "expires": "2099-01-01",
        }])
        self.assertEqual(result, 0)
        self.assertEqual(create_issue.call_count, 1)


if __name__ == "__main__":
    unittest.main()
