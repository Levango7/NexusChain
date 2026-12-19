#!/usr/bin/env python3
"""trivy-baseline-gate.py 的 fixture 回归测试（不依赖 trivy 二进制）。

fixture 中的 Trivy 报告取自 2026-11-05 master 实扫产物
（run 41997420165 → trivy-staleness-raw），字段结构与真实 trivy -f json 一致；
新增/修复版场景在此结构上补字段。运行：

  python3 scripts/security/test_trivy_baseline_gate.py

任一条用例失败即退出码 1。
"""

from __future__ import annotations

import json
import hashlib
import os
import re
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
GATE = os.path.join(HERE, "trivy-baseline-gate.py")
FIXTURES = os.path.join(HERE, "fixtures")
TODAY = "2026-11-06"


def run(report: str, baseline: str, today: str = TODAY, extra: list[str] | None = None) -> subprocess.CompletedProcess:
    return subprocess.run(
        [
            sys.executable,
            GATE,
            "--baseline",
            os.path.join(FIXTURES, baseline),
            "--report",
            os.path.join(FIXTURES, report),
            "--today",
            today,
            *(extra or []),
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
    )


CASES = [
    (
        "已知项不红",
        "report-known-only.json",
        "baseline-known.json",
        0,
        ["[PASS]", "基线命中 1 条"],
    ),
    (
        "新增项精确红（只报新增那条）",
        "report-known-plus-new.json",
        "baseline-known.json",
        1,
        ["[NEW] CVE-2026-999001", "[FAIL] 门禁判红：新增 1 条"],
    ),
    (
        "到期项精确红",
        "report-known-only.json",
        "baseline-expired.json",
        1,
        ["[EXPIRED] CVE-2026-113351", "已于 2026-10-01 到期"],
    ),
    (
        "无到期日被拒收",
        "report-known-only.json",
        "baseline-no-expiry.json",
        2,
        ["缺少 expires", "[REJECT]"],
    ),
    (
        "有修复版却登记普通豁免被拒",
        "report-known-plus-new.json",
        "baseline-fixable.json",
        1,
        ["[POLICY] CVE-2026-999001", "禁止按普通基线豁免"],
    ),
    (
        "not-applicable 但该二元组报出修复版 → 策略违规判红",
        "report-fixable-only.json",
        "baseline-fix-exception.json",
        1,
        ["[POLICY] CVE-2026-999001", "fixable=not-applicable 也不适用"],
    ),
    (
        "MEDIUM 不判红",
        "report-medium-only.json",
        "baseline-known.json",
        0,
        ["[PASS]", "命中 0 条"],
    ),
    (
        "到期日不按 addedAt+90 → 拒收（确定性算法）",
        "report-known-only.json",
        "baseline-horizon-too-far.json",
        2,
        ["addedAt=2026-11-06 + 90 天 = 2027-02-04", "不一致", "[REJECT]"],
    ),
    (
        "① not-applicable 恰为 addedAt+90 边界放行（与运行日无关）",
        "report-no-fix-only.json",
        "baseline-fix-exception-exact90.json",
        0,
        ["[PASS]", "基线命中 1 条"],
    ),
    (
        "② not-applicable 为 addedAt+91 → 退出码 2 拒收",
        "report-no-fix-only.json",
        "baseline-fix-exception-over90.json",
        2,
        ["addedAt=2026-11-06 + 90 天 = 2027-02-04", "不一致", "[REJECT]"],
    ),
    (
        "③ 运行日 = 2026-12-01，同一条目结论不变（仍通过）",
        "report-known-only.json",
        "baseline-known.json",
        0,
        ["[PASS]", "基线命中 1 条"],
        "2026-12-01",
    ),
    (
        "跨闰年：addedAt=2024-02-29 + 90 天 = 2024-05-29",
        "report-clean-empty.json",
        "baseline-leap-year.json",
        0,
        ["[PASS]"],
    ),
    (
        "跨月末：addedAt=2026-01-31 + 90 天 = 2026-05-01",
        "report-clean-empty.json",
        "baseline-month-end.json",
        0,
        ["[PASS]"],
    ),
    (
        "① 同 CVE 不同包：未登记的包必须 NEW 判红（不再跨包豁免）",
        "report-guava-two-pkgs.json",
        "baseline-guava-shaded-only.json",
        1,
        ["[NEW] CVE-2026-777777 / com.google.guava:guava", "[FAIL] 门禁判红：新增 1 条"],
    ),
    (
        "③ 同一 (CVE, 包) 正常命中 → 绿",
        "report-guava-shaded-only.json",
        "baseline-guava-shaded-only.json",
        0,
        ["[PASS]", "基线命中 1 条"],
    ),
    (
        "④ fixable=none 命中必须在日志打印 [NOFIX]（不可静默通过）",
        "report-no-fix-only.json",
        "baseline-nofix.json",
        0,
        ["[NOFIX] CVE-2026-999001 / libssl3t64", "含无修复版登记 1 条", "[PASS]"],
    ),
    (
        "⑤ fixable=none 的 expires 若为 addedAt+91 → 退出码 2",
        "report-no-fix-only.json",
        "baseline-nofix-over90.json",
        2,
        ["addedAt=2026-11-06 + 90 天 = 2027-02-04", "不一致", "[REJECT]"],
    ),
    (
        "⑥ fixable=none 但该二元组报出 FixedVersion → 必须判红（nofix 不能当后门）",
        "report-fixable-only.json",
        "baseline-nofix.json",
        1,
        ["[POLICY] CVE-2026-999001 / libssl3t64", "禁止按普通基线豁免"],
    ),
    (
        "④ 同 CVE 两个包都已登记 → 各自独立判定（有修复版的那个仍判红）",
        "report-guava-two-pkgs.json",
        "baseline-guava-both.json",
        1,
        [
            "[POLICY] CVE-2026-777777 / com.google.guava:guava",
            "禁止按普通基线豁免",
            "有修复版却登记豁免 1 条",
        ],
    ),
    (
        "② package 为通配 * → 退出码 2",
        "report-known-only.json",
        "baseline-wildcard-package.json",
        2,
        ["含通配符", "[REJECT]"],
    ),
    (
        "② package 为空 → 退出码 2",
        "report-known-only.json",
        "baseline-empty-package.json",
        2,
        ["缺少字段 package", "[REJECT]"],
    ),
    (
        "干净报告（Results 为空数组）不误判红",
        "report-clean-empty.json",
        "baseline-known.json",
        0,
        ["[PASS]", "命中 0 条"],
    ),
    (
        "干净报告（Trivy 省略 Results 键）不误判红",
        "report-clean-omitted.json",
        "baseline-known.json",
        0,
        ["[PASS]", "命中 0 条"],
    ),
    (
        "结构不可识别的报告被拒收",
        "report-unrecognizable.json",
        "baseline-known.json",
        2,
        ["报告结构不可识别", "[REJECT]"],
    ),
    (
        "报告缺失拒收",
        "does-not-exist.json",
        "baseline-known.json",
        2,
        ["报告不可读"],
    ),
    (
        "stale 超过 90 天给出复核提示（不判红）",
        "report-clean-empty.json",
        "baseline-stale-aged.json",
        0,
        ["[STALE-AGED]", "已 158 天未命中", "[PASS]"],
    ),
    (
        "⑤ shaded_vendored 四件套齐全 → 绿 + [SHADED]（有修复版但来自内嵌副本）",
        "report-guava-fixed-only.json",
        "baseline-shaded-vendored.json",
        0,
        [
            "[SHADED] CVE-2026-777777 / com.google.guava:guava",
            "有修复版 33.7.2",
            "nacos-client-3.1.1.jar",
            "33.3.1-android",
            "到期 2027-02-04",
            "[PASS]",
            "shaded_vendored 例外 1 条",
        ],
    ),
    (
        "⑤ shaded_vendored 缺 jar_sha256 → 退出码 2",
        "report-guava-fixed-only.json",
        "baseline-shaded-missing-sha.json",
        2,
        ["缺少字段：jar_sha256", "[REJECT]"],
    ),
    (
        "⑤ shaded_vendored 但 package 为通配 * → 退出码 2",
        "report-guava-fixed-only.json",
        "baseline-shaded-wildcard-package.json",
        2,
        ["含通配符", "[REJECT]"],
    ),
    (
        "⑤ shaded_vendored 到期 → 判红（不再放行）",
        "report-guava-fixed-only.json",
        "baseline-shaded-expired.json",
        1,
        ["[EXPIRED] CVE-2026-777777", "已于 2026-10-30 到期", "到期 1 条"],
    ),
    (
        "⑤ 同 CVE 换包仍是 [NEW]（shaded 例外不跨包）",
        "report-guava-two-pkgs.json",
        "baseline-shaded-vendored.json",
        1,
        ["[NEW] CVE-2026-777777 / nacos-client", "[SHADED] CVE-2026-777777 / com.google.guava:guava"],
    ),
]

# (名称, 报告, 基线, 不允许出现的片段)
ABSENT_CASES = [
    (
        "stale 不足 90 天不出复核提示",
        "report-clean-empty.json",
        "baseline-stale-fresh.json",
        ["[STALE-AGED]"],
    ),
]


def check_nofix_pass_consistency(output: str) -> str:
    """[PASS] 里报的「无修复版登记 N 条」必须等于本次实际打印的 [NOFIX] 行数。

    这一行的意义是「没被静默放过」；若它自己数错，就是新的假绿。
    返回空串表示一致（或不涉及 nofix）；否则返回问题描述。
    """
    printed = sum(1 for line in output.splitlines() if line.startswith("[NOFIX] CVE-"))
    match = re.search(r"含无修复版登记 (\d+) 条", output)
    if not match:
        return ""
    reported = int(match.group(1))
    if reported != printed:
        return f"[PASS] 报 {reported} 条，实际打印 [NOFIX] {printed} 行（口径不一致）"
    return ""


def check_summary_json() -> tuple[bool, str]:
    """--summary-json 要与文本结论一致（下游 issue 分诊依赖它）。"""
    with tempfile.TemporaryDirectory() as tmp:
        out = os.path.join(tmp, "summary.json")
        result = run(
            "report-known-plus-new.json",
            "baseline-known.json",
            extra=["--summary-json", out],
        )
        if result.returncode != 1:
            return False, f"期望退出码 1，实际 {result.returncode}"
        try:
            with open(out, encoding="utf-8") as f:
                summary = json.load(f)
        except (OSError, json.JSONDecodeError) as e:
            return False, f"summary JSON 不可读：{e}"
        if summary["counts"]["new"] != 1:
            return False, f"counts.new 应为 1，实际 {summary['counts']['new']}"
        if [item["id"] for item in summary["new"]] != ["CVE-2026-999001"]:
            return False, f"new 列表不符：{summary['new']}"
        if summary["errors"]:
            return False, f"errors 应为空：{summary['errors']}"
        return True, ""


def _write_db(dirpath: str, updated_at: str, db_bytes: bytes) -> None:
    """造一份假的 Trivy DB 目录（metadata.json + trivy.db）。"""
    os.makedirs(dirpath)
    meta = {
        "Version": 2,
        "UpdatedAt": updated_at,
        "NextUpdate": "2026-11-07T12:55:02.577403513Z",
    }
    with open(os.path.join(dirpath, "metadata.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f)
    with open(os.path.join(dirpath, "trivy.db"), "wb") as f:
        f.write(db_bytes)


def _fingerprint_of(db_dir: str) -> dict:
    meta = json.load(open(os.path.join(db_dir, "metadata.json"), encoding="utf-8"))
    sha = hashlib.sha256(open(os.path.join(db_dir, "trivy.db"), "rb").read()).hexdigest()
    return {**meta, "dbSha256": sha}


def check_db_identity() -> tuple[bool, str]:
    """硬不变量：门禁报的「基于哪份库」必须与刷新步那份库逐项一致。

    重点是「报告来自 A 库、metadata.json / trivy.db 却是 B 库」必须判红：
    这条证据行一旦允许漂移，就等于给人一个假的审计依据。
    """
    problems: list[str] = []
    with tempfile.TemporaryDirectory() as tmp:
        a = os.path.join(tmp, "A")
        b = os.path.join(tmp, "B")
        a_same_meta = os.path.join(tmp, "A-same-meta")
        _write_db(a, "2026-11-06T12:55:02.577403+00:00", b"db-A")
        _write_db(b, "2026-11-06T06:50:38.697107077Z", b"db-B")
        _write_db(a_same_meta, "2026-11-06T12:55:02.577403+00:00", b"db-A-tampered")

        fp_a = os.path.join(tmp, "fp-A.json")
        with open(fp_a, "w", encoding="utf-8") as f:
            json.dump(_fingerprint_of(a), f)

        ok_result = run(
            "report-known-only.json", "baseline-known.json",
            extra=["--db-dir", a, "--db-fingerprint", fp_a],
        )
        if ok_result.returncode != 0:
            problems.append(f"同源库应绿，实际退出码 {ok_result.returncode}")
        if "sha256=" not in ok_result.stdout or "已与刷新步指纹交叉校验" not in ok_result.stdout:
            problems.append("同源库未打印带 sha256 的 [DB] 行")

        mismatch_meta = run(
            "report-known-only.json", "baseline-known.json",
            extra=["--db-dir", b, "--db-fingerprint", fp_a],
        )
        if mismatch_meta.returncode != 2:
            problems.append(f"A 指纹 + B 库应判红（退出码 2），实际 {mismatch_meta.returncode}")
        if "[DB][FAIL]" not in mismatch_meta.stdout or "UpdatedAt" not in mismatch_meta.stdout:
            problems.append("A 指纹 + B 库未给出 [DB][FAIL] 的字段级证据")

        mismatch_sha = run(
            "report-known-only.json", "baseline-known.json",
            extra=["--db-dir", a_same_meta, "--db-fingerprint", fp_a],
        )
        if mismatch_sha.returncode != 2:
            problems.append(f"metadata 相同但 DB 文件被换应判红，实际 {mismatch_sha.returncode}")
        if "DB 文件指纹不一致" not in mismatch_sha.stdout:
            problems.append("DB 文件被换时未报「DB 文件指纹不一致」")

        half_only = run(
            "report-known-only.json", "baseline-known.json",
            extra=["--db-fingerprint", fp_a],
        )
        if half_only.returncode != 2:
            problems.append(f"只给指纹不给 --db-dir 应拒收，实际 {half_only.returncode}")

    return (not problems), "；".join(problems)


def check_anchor_shared_window() -> tuple[bool, str]:
    """防自续锚点 × 共享窗回归（板 20261115-1620 裁决）：

    1) 同一 CVE 的第二个包，**沿用锚点**（addedAt=首次出现日、expires=首次出现日+90）
       必须放行（共享同一窗口）；
    2) 同一第二个包按「今天」重登记必须拒收（退出码 2），且错误信息给出正确形式
       （防"静默不可达"把合法需求误读成 blocker）；
    3) 同一元组整体改日期续期必须拒收（防自续核心）。

    注：锚点比对基于相对路径（config/trivy-baseline.json）与进程 CWD——本用例把
    cwd 放进临时 git 仓内才会真正触发锚点检查（否则静默跳过，产生假绿）。
    临时路径全部由字面量拼接、realpath 规范化并做 containment 校验（安全基线）。
    """
    import pathlib

    problems: list[str] = []
    fixture_report = os.path.join(FIXTURES, "report-known-only.json")  # CVE-2026-113351 / libexpat1
    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.realpath(tmp)
        repo = os.path.realpath(os.path.join(root, "repo"))
        if not repo.startswith(root + os.sep):
            return False, "临时仓路径越出临时根（containment 校验失败）"
        cfg_dir = os.path.join(repo, "config")
        baseline_abs = os.path.join(cfg_dir, "trivy-baseline.json")
        if not baseline_abs.startswith(repo + os.sep):
            return False, "基线路径越出临时仓（containment 校验失败）"
        os.makedirs(cfg_dir)

        def git(*args: str, date: str = "2026-09-01") -> None:
            env = {
                **os.environ,
                "GIT_AUTHOR_DATE": f"{date}T12:00:00",
                "GIT_COMMITTER_DATE": f"{date}T12:00:00",
            }
            r = subprocess.run(["git", *args], cwd=repo, env=env, capture_output=True, text=True)
            if r.returncode != 0:
                problems.append(f"git {args[0]} 失败：{r.stderr.strip()[:200]}")

        git("init", "-q")
        git("config", "user.email", "t@t")
        git("config", "user.name", "t")

        def make_entry(pkg: str, added: str, expires: str) -> dict:
            return {
                "id": "CVE-2026-113351", "package": pkg, "scope": "os",
                "reason": "anchor-drill", "fixable": "none",
                "expires": expires, "addedAt": added, "evidence": "anchor-drill",
            }

        def write_baseline(entries: list[dict]) -> None:
            if not baseline_abs.startswith(repo + os.sep):
                problems.append("写前 containment 校验失败")
                return
            pathlib.Path(baseline_abs).write_text(
                json.dumps({"schemaVersion": 1, "entries": entries}, ensure_ascii=False),
                encoding="utf-8",
            )

        def run_gate_at(cwd: str) -> subprocess.CompletedProcess:
            return subprocess.run(
                [sys.executable, GATE, "--baseline", "config/trivy-baseline.json",
                 "--report", fixture_report, "--today", "2026-11-06"],
                cwd=cwd, capture_output=True, text=True, encoding="utf-8",
            )

        def run_gate() -> subprocess.CompletedProcess:
            return run_gate_at(repo)

        # commit1（2026-09-01）：CVE-2026-113351 在 libexpat1 上首次登记
        write_baseline([make_entry("libexpat1", "2026-09-01", "2026-11-30")])
        git("add", "-A")
        git("commit", "-q", "-m", "c1")

        # 用例 1：第二个包沿用锚点 → 放行（工作树未提交也已可测：锚点来自 CVE 历史）
        write_baseline([
            make_entry("libexpat1", "2026-09-01", "2026-11-30"),
            make_entry("pkg-second", "2026-09-01", "2026-11-30"),
        ])
        r = run_gate()
        if r.returncode != 0 or "不一致" in (r.stdout + r.stderr):
            problems.append(f"共享窗第二包应放行，实际退出码 {r.returncode}")

        # 用例 2：第二个包按今天重登记 → 拒收，且带正确形式引导
        write_baseline([
            make_entry("libexpat1", "2026-09-01", "2026-11-30"),
            make_entry("pkg-second", "2026-11-06", "2027-02-04"),
        ])
        r = run_gate()
        out = r.stdout + r.stderr
        if r.returncode != 2 or "不一致" not in out:
            problems.append(f"重登记第二包应判红（退出码 2），实际 {r.returncode}")
        if "共享" not in out or "沿用" not in out:
            problems.append("拒收信息未给出共享窗正确形式（引导缺失）")

        # 用例 3：同一元组整体改日期续期 → 拒收
        write_baseline([make_entry("libexpat1", "2026-11-06", "2027-02-04")])
        r = run_gate()
        if r.returncode != 2 or "不一致" not in (r.stdout + r.stderr):
            problems.append(f"改日期续期应判红（退出码 2），实际 {r.returncode}")

        # 用例 4（R2，nex 2026-11-15）：未来日 addedAt → 拒收（防伪造未来提交日期自证）
        write_baseline([make_entry("libexpat1", "2030-01-01", "2030-04-01")])
        r = run_gate()
        if r.returncode != 2 or "不得在未来" not in (r.stdout + r.stderr):
            problems.append(f"未来日 addedAt 应判红（退出码 2），实际 {r.returncode}")

        # 用例 5（R1）：cwd 不在 git 仓内 ⇒ 锚点不可核 ⇒ fail-closed 判红（不再静默跳过）
        nogit = os.path.join(root, "nogit")
        if not nogit.startswith(root + os.sep):
            problems.append("nogit 路径越出临时根")
        else:
            nogit_cfg = os.path.join(nogit, "config")
            os.makedirs(nogit_cfg)
            pathlib.Path(os.path.join(nogit_cfg, "trivy-baseline.json")).write_text(
                json.dumps({"schemaVersion": 1, "entries": [
                    make_entry("libexpat1", "2026-09-01", "2026-11-30")]}, ensure_ascii=False),
                encoding="utf-8",
            )
            r = run_gate_at(nogit)
            if r.returncode != 2 or "锚点不可核" not in (r.stdout + r.stderr):
                problems.append(f"非 git 目录应 fail-closed 判红（退出码 2），实际 {r.returncode}")

        # 用例 6（R3）：浅克隆 ⇒ 锚点不可核 ⇒ fail-closed（CI 须 fetch-depth: 0）
        shallow_repo = os.path.join(root, "shallow")
        if not shallow_repo.startswith(root + os.sep):
            problems.append("shallow 路径越出临时根")
        else:
            clone = subprocess.run(
                ["git", "clone", "--depth", "1", "--quiet",
                 "file:///" + repo.replace("\\", "/"), shallow_repo],
                capture_output=True, text=True, cwd=root,
            )
            if clone.returncode != 0:
                problems.append(f"浅克隆构造失败：{clone.stderr.strip()[:200]}")
            else:
                sh_cfg = os.path.join(shallow_repo, "config")
                pathlib.Path(os.path.join(sh_cfg, "trivy-baseline.json")).write_text(
                    json.dumps({"schemaVersion": 1, "entries": [
                        make_entry("libexpat1", "2026-09-01", "2026-11-30")]}, ensure_ascii=False),
                    encoding="utf-8",
                )
                r = run_gate_at(shallow_repo)
                if r.returncode != 2 or "浅克隆" not in (r.stdout + r.stderr):
                    problems.append(f"浅克隆应 fail-closed 判红（退出码 2），实际 {r.returncode}")

    return (not problems), "；".join(problems)


def check_pending_base_rebuild() -> tuple[bool, str]:
    """pending_base_rebuild 有界例外（14 天）—— 三处独立约束逐条回归。

    该 kind 是「上游已发修复版、但尚无包含该修复版的已发布基础镜像」的唯一通道，
    因此在 trivy-baseline-gate.py 里被三处独立约束同时卡住：
      :260-264  fixable 必须为 upstream-fixed（否则与普通「加基线」无异）
      :268-271  evidence 必填（证明当前确实没有可用的已发布镜像）
      :329-335  有效期 14 天而非 90 天（有界，到期必须重新取证）
    本用例逐条钉住，防止任一处被静默放宽 —— #719 之后这是唯一没有专例的分支。

    基线写在临时目录（不是 config/trivy-baseline.json）⇒ 按 :310 的判定，
    防自续锚点不生效，本用例因此不依赖 git 历史，可离线跑。
    """
    import datetime as dt
    import pathlib

    problems: list[str] = []
    fixture_report = os.path.join(FIXTURES, "report-known-only.json")  # CVE-2026-113351 / libexpat1（无修复版）
    added = dt.date(2026, 10, 30)
    good_expires = (added + dt.timedelta(days=14)).isoformat()   # 2026-11-13
    over_expires = (added + dt.timedelta(days=90)).isoformat()   # 2027-01-28

    def entry(**over) -> dict:
        base = {
            "id": "CVE-2026-113351",
            "package": "libexpat1",
            "scope": "os",
            "kind": "pending_base_rebuild",
            "reason": "上游已发 2.7.2，但基础镜像尚未重建，暂无包含该修复版的已发布镜像",
            "fixable": "upstream-fixed",
            "expires": good_expires,
            "addedAt": added.isoformat(),
            "evidence": "debian:12-slim 2026-10-28 构建版内 libexpat1 仍为 2.5.0-1+deb12u1（< 2.7.2）",
        }
        base.update(over)
        return base

    with tempfile.TemporaryDirectory() as tmp:
        root = os.path.realpath(tmp)
        baseline_abs = os.path.realpath(os.path.join(root, "baseline.json"))
        if not baseline_abs.startswith(root + os.sep):
            return False, "临时基线路径越出临时根（containment 校验失败）"

        def run_case(entries: list[dict]) -> subprocess.CompletedProcess:
            pathlib.Path(baseline_abs).write_text(
                json.dumps({"schemaVersion": 1, "entries": entries}, ensure_ascii=False),
                encoding="utf-8",
            )
            return subprocess.run(
                [sys.executable, GATE, "--baseline", baseline_abs,
                 "--report", fixture_report, "--today", "2026-11-06"],
                capture_output=True, text=True, encoding="utf-8",
            )

        # 1) 合规条目必须放行 —— 否则这个 kind 事实上不可用，会逼人退回普通基线
        r = run_case([entry()])
        if r.returncode != 0:
            problems.append(
                f"合规 pending_base_rebuild 应放行（退出码 0），实际 {r.returncode}："
                f"{(r.stdout + r.stderr).strip()[:300]}"
            )

        # 2) 有效期按 90 天算 ⇒ 拒收，且提示必须落在 14 天（有界窗口）
        r = run_case([entry(expires=over_expires)])
        out = r.stdout + r.stderr
        if r.returncode != 2 or "14 天" not in out:
            problems.append(
                f"pending_base_rebuild 用 90 天有效期应判红（退出码 2）并提示 14 天，实际 {r.returncode}"
            )

        # 3) fixable 不是 upstream-fixed ⇒ 拒收（防把它当成普通「加基线」通道）
        r = run_case([entry(fixable="none")])
        if r.returncode != 2 or "upstream-fixed" not in (r.stdout + r.stderr):
            problems.append(
                f"fixable=none 应判红（退出码 2）并提示 upstream-fixed，实际 {r.returncode}"
            )

        # 4) evidence 为空 ⇒ 拒收（没有证据就不该存在这条豁免）
        r = run_case([entry(evidence="")])
        if r.returncode != 2 or "evidence" not in (r.stdout + r.stderr):
            problems.append(
                f"缺 evidence 应判红（退出码 2），实际 {r.returncode}"
            )

    return (not problems), "；".join(problems)


def check_first_seen_utc() -> tuple[bool, str]:
    """本地次日、UTC 当日也必须得到同一个首次出现日，不能把提交判成未来。"""
    import importlib.util
    import pathlib

    with tempfile.TemporaryDirectory() as tmp:
        repo = os.path.realpath(tmp)
        subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
        subprocess.run(["git", "config", "user.email", "t@t"], cwd=repo, check=True)
        subprocess.run(["git", "config", "user.name", "t"], cwd=repo, check=True)
        config_dir = os.path.join(repo, "config")
        os.makedirs(config_dir)
        baseline = os.path.join(config_dir, "trivy-baseline.json")
        pathlib.Path(baseline).write_text(
            json.dumps({"schemaVersion": 1, "entries": [{"id": "CVE-2026-124709"}]}),
            encoding="utf-8",
        )
        env = {
            **os.environ,
            "GIT_AUTHOR_DATE": "2026-11-22T02:00:00+08:00",
            "GIT_COMMITTER_DATE": "2026-11-22T02:00:00+08:00",
        }
        subprocess.run(["git", "add", "-A"], cwd=repo, env=env, check=True)
        subprocess.run(["git", "commit", "-q", "-m", "utc-boundary"], cwd=repo, env=env, check=True)

        spec = importlib.util.spec_from_file_location("baseline_gate", GATE)
        if spec is None or spec.loader is None:
            return False, "无法加载 baseline gate 模块"
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        previous_cwd = os.getcwd()
        try:
            os.chdir(repo)
            local_seen, utc_seen, error = module._first_seen_date(baseline, "CVE-2026-124709")
        finally:
            os.chdir(previous_cwd)
        if error or local_seen != "2026-11-22" or utc_seen != "2026-11-21":
            return False, f"UTC 归一化失败：local={local_seen}, utc={utc_seen}, error={error}"
    return True, ""


def main() -> int:
    failures = 0
    total = 0
    for case in CASES:
        total += 1
        name, report, baseline, expected_code, expected_snippets, *rest = case
        today = rest[0] if rest else TODAY
        result = run(report, baseline, today)
        output = result.stdout + result.stderr
        missing = [s for s in expected_snippets if s not in output]
        consistency_error = check_nofix_pass_consistency(output)
        ok = result.returncode == expected_code and not missing and not consistency_error
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {name}（期望退出码 {expected_code}，实际 {result.returncode}）")
        if not ok:
            failures += 1
            if missing:
                print(f"  缺少输出片段：{missing}")
            if consistency_error:
                print(f"  {consistency_error}")
            print("  --- 实际输出 ---")
            for line in output.splitlines():
                print(f"  {line}")

    for name, report, baseline, absent_snippets in ABSENT_CASES:
        total += 1
        result = run(report, baseline)
        output = result.stdout + result.stderr
        present = [s for s in absent_snippets if s in output]
        ok = result.returncode == 0 and not present
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {name}（期望退出码 0，实际 {result.returncode}）")
        if not ok:
            failures += 1
            if present:
                print(f"  不应出现却出现了：{present}")

    total += 1
    ok, reason = check_summary_json()
    print(f"[{'PASS' if ok else 'FAIL'}] --summary-json 输出与结论一致")
    if not ok:
        failures += 1
        print(f"  {reason}")

    total += 1
    ok, reason = check_db_identity()
    print(f"[{'PASS' if ok else 'FAIL'}] DB 身份绑定（报告/指纹/实际库不一致必须判红）")
    if not ok:
        failures += 1
        print(f"  {reason}")

    total += 1
    ok, reason = check_pending_base_rebuild()
    print(f"[{'PASS' if ok else 'FAIL'}] pending_base_rebuild 有界例外（14 天 / fixable=upstream-fixed / evidence 必填）")
    if not ok:
        failures += 1
        print(f"  {reason}")

    total += 1
    ok, reason = check_anchor_shared_window()
    print(f"[{'PASS' if ok else 'FAIL'}] 防自续锚点 × 共享窗（第二包沿用锚点放行 / 重登记拒收且带引导 / 改日期续期拒收）")
    if not ok:
        failures += 1
        print(f"  {reason}")

    total += 1
    ok, reason = check_first_seen_utc()
    print(f"[{'PASS' if ok else 'FAIL'}] 首次出现日按 UTC 归一化（本地次日=UTC 当日，不误判未来）")
    if not ok:
        failures += 1
        print(f"  {reason}")

    print()
    print(f"结果：{total - failures}/{total} 通过")
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
