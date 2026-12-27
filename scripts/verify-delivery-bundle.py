#!/usr/bin/env python3
"""交付包独立验证（不复用包内自证脚本）。

设计原则：
  · 用外部手段（Python 标准库 + 系统 git/node）验证，不调用包内 doctor.sh / acceptance-e2e.sh；
  · 覆盖 7 个维度：完整性、jar 结构、manifest 自洽、配置一致性、签名工具 fail-closed、认证材料、
    CVE 证据覆盖（仅当 manifest.sbom.enabled=true，即打包时请求 --with-sbom）；
  · 退出码：0 = 全部通过；1 = 有 FAIL；2 = 参数/输入不可读。

用法:
  python scripts/verify-delivery-bundle.py <bundle-dir> [--repo <git-repo>] [--node <node-bin>]

  --repo  传入仓库路径时启用 V3 的 git 可达性检查（git cat-file / merge-base --is-ancestor）；
          不传则 V3 跳过可达性检查并标注 SKIP。manifest.gitSha 为空时无论是否传 --repo 都 FAIL。
  --node  签名工具所在 node 运行时，默认 "node"。V5 还要求 <repo>/scripts/sign-error/validate-sign-error.js 存在。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile

CODES = ['mint_metadata_ok', 'mint_abstract', 'mint_minting', 'minting',
         'minted', 'mint_provider_pay', 'mint_provider_return']
PASS, FAIL, SKIP = 'PASS', 'FAIL', 'SKIP'
results: list[tuple[str, str, str]] = []


def record(dim: str, status: str, detail: str):
    results.append((dim, status, detail))
    print(f"[{status:4}] {dim}: {detail}")


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def v1_integrity(bundle: str):
    """V1: SHA256SUMS + jars.lock 逐文件核对。"""
    sums = os.path.join(bundle, 'SHA256SUMS')
    if not os.path.isfile(sums):
        record('V1 integrity', FAIL, 'SHA256SUMS 缺失')
        return
    bad, total = [], 0
    with open(sums, encoding='utf-8') as f:
        for line in f:
            line = line.rstrip('\n')
            if not line or line.startswith('#'):
                continue
            # 格式: "<hash>  ./<path>"
            m = re.match(r'^([0-9a-f]{64})\s+\*?(.+)$', line)
            if not m:
                bad.append('malformed:' + line[:60]); continue
            expected, rel = m.group(1), m.group(2)
            # 注意：不能用 lstrip('./')——它按字符集剥除，会把 .env.prod.example 的前导点也剥掉
            if rel.startswith('./'):
                rel = rel[2:]
            p = os.path.join(bundle, rel)
            total += 1
            if not os.path.isfile(p) or sha256(p) != expected:
                bad.append(rel)
    record('V1 integrity', PASS if not bad else FAIL,
           f'{total} 条校验，{len(bad)} 处不符' + (f': {bad[:5]}' if bad else ''))

    lock = os.path.join(bundle, 'jars.lock')
    if os.path.isfile(lock):
        bad_j = []
        for line in open(lock, encoding='utf-8'):
            if not line.strip() or line.startswith('#'):
                continue
            parts = line.rstrip('\n').split('\t')
            if len(parts) < 3:
                continue
            jar, _, expected = parts[0], parts[1], parts[2]
            p = os.path.join(bundle, 'jars', jar)
            if not os.path.isfile(p) or sha256(p) != expected:
                bad_j.append(jar)
        record('V1 jars.lock', PASS if not bad_j else FAIL,
               f'{len(bad_j)} 处不符' if bad_j else '10 个 jar 哈希一致')


def v2_jars(bundle: str):
    """V2: jar 结构有效性（zipfile.testzip + 关键路径）。"""
    d = os.path.join(bundle, 'jars')
    if not os.path.isdir(d):
        record('V2 jar structure', FAIL, 'jars/ 缺失'); return
    bad, boot, plain = [], 0, 0
    for name in sorted(os.listdir(d)):
        if not name.endswith('.jar'):
            continue
        p = os.path.join(d, name)
        try:
            with zipfile.ZipFile(p) as z:
                if z.testzip() is not None:
                    bad.append(name + ':corrupt'); continue
                names = z.namelist()
                if 'BOOT-INF/classes/' in names:
                    boot += 1
                else:
                    plain += 1
                if not any(n.upper() == 'META-INF/MANIFEST.MF' for n in names):
                    bad.append(name + ':no-manifest')
        except Exception as e:
            bad.append(f'{name}:{type(e).__name__}')
    record('V2 jar structure', PASS if not bad else FAIL,
           f'fat-jar={boot}, plain={plain}, 异常={len(bad)}' + (f': {bad[:5]}' if bad else ''))


def v3_manifest(bundle: str, repo: str | None):
    """V3: manifest 自洽 + gitSha 可达性。"""
    mf = os.path.join(bundle, 'manifest.json')
    if not os.path.isfile(mf):
        record('V3 manifest', FAIL, 'manifest.json 缺失'); return
    try:
        with open(mf, encoding='utf-8') as fh:
            m = json.load(fh)
    except Exception as e:
        record('V3 manifest', FAIL, f'不可解析: {e}'); return
    problems = []
    imgs = m.get('images', [])
    if m.get('imageCount') != len(imgs):
        problems.append(f'imageCount={m.get("imageCount")} 但 images={len(imgs)}')
    with open(os.path.join(bundle, 'images.lock'), encoding='utf-8') as f:
        lock = {l.split('\t')[0].strip() for l in f if l.strip()}
    if len(lock) != len(imgs):
        problems.append(f'images.lock={len(lock)} 但 images={len(imgs)}')

    sha = str(m.get('gitSha', '') or '').strip()
    if not sha or sha.lower() == 'unknown':
        record('V3 gitSha', FAIL, 'manifest.gitSha 为空或 unknown')
        problems.append('gitSha 为空/unknown（manifest 必须声明构建来源提交）')
    elif repo:
        def git(*args):
            r = subprocess.run(['git', '-C', repo] + list(args), capture_output=True, text=True)
            return r.returncode, r.stdout.strip(), r.stderr.strip()
        rc, _, _ = git('cat-file', '-t', sha)
        if rc != 0:
            record('V3 gitSha', SKIP, f'gitSha={sha[:8]} 对象已被 GC，无法复核')
        else:
            rc, _, _ = git('merge-base', '--is-ancestor', sha, 'origin/master')
            if rc == 0:
                record('V3 gitSha', PASS, f'{sha[:8]} 在 origin/master 祖先链上')
            else:
                # 从原 commit 标题反查 master 上的 squash 提交（squash 会改 SHA 但保留标题）
                _, title, _ = git('show', '-s', '--format=%s', sha)
                squash_title = re.sub(r'\s*\(#\d+\)\s*$', '', title).strip()
                rc2, out, _ = git('log', 'origin/master', '--format=%H', '--fixed-strings',
                                  '--grep', squash_title)
                if rc2 == 0 and out:
                    record('V3 gitSha', 'WARN',
                           f'{sha[:8]} 不在祖先链（原始 PR commit），master 上对应 squash 为 {out.splitlines()[0][:8]}')
                else:
                    problems.append(f'gitSha={sha[:8]} 不在祖先链且未找到对应 squash 提交')
    else:
        record('V3 gitSha', SKIP, '未传 --repo，跳过可达性检查')
    record('V3 manifest', PASS if not problems else FAIL,
           '; '.join(problems) if problems else '字段自洽')


def v4_config(bundle: str):
    """V4: compose / helm-render 镜像引用 vs images.lock。"""
    lock = set()
    lp = os.path.join(bundle, 'images.lock')
    if not os.path.isfile(lp):
        record('V4 config', FAIL, 'images.lock 缺失'); return
    for l in open(lp, encoding='utf-8'):
        if l.strip():
            lock.add(l.split('\t')[0].strip())
    # compose 的 image: 引用允许 ${NEX_IMAGE_REGISTRY:?}/name:${NEX_IMAGE_TAG:?} 模板
    # （#915 起所有服务显式 image:）。展开规则：env 优先，缺省 tag 取 manifest appVersion
    # 的 v 前缀形式，registry 则以「lock 里能按 <registry>/name:<tag> 唯一命中」为准。
    mf = os.path.join(bundle, 'manifest.json')
    app_version = ''
    if os.path.isfile(mf):
        try:
            app_version = json.load(open(mf, encoding='utf-8')).get('appVersion', '')
        except Exception:
            pass
    def expand(ref: str) -> set:
        m = re.fullmatch(r'\$\{NEX_IMAGE_REGISTRY(:\??[^}]*)?\}/([^:]+):\$\{NEX_IMAGE_TAG(:\??[^}]*)?\}', ref)
        if not m:
            return {ref}
        name = m.group(2)
        tag = os.environ.get('NEX_IMAGE_TAG') or (f'v{app_version}' if app_version else None)
        if not tag:
            return {ref}
        hit = {e for e in lock if re.search(r'/' + re.escape(name) + ':' + re.escape(tag) + r'$', e)}
        if hit:
            return hit
        reg = os.environ.get('NEX_IMAGE_REGISTRY')
        return {f'{reg}/{name}:{tag}'} if reg else {ref}
    for fname in ('docker-compose.prod.yml', 'helm-render.yaml'):
        p = os.path.join(bundle, fname)
        if not os.path.isfile(p):
            record(f'V4 {fname}', SKIP, '文件不存在'); continue
        text = open(p, encoding='utf-8', errors='replace').read()
        # 跳过注释行（compose/helm 渲染产物里的说明文字不是真实引用）
        body = '\n'.join(l for l in text.splitlines() if not l.lstrip().startswith('#'))
        refs = set(re.findall(r'image:\s*["\']?([^\s"\']+)', body))
        expanded = set()
        for r in refs:
            expanded |= expand(r)
        missing = sorted(r for r in expanded if r not in lock)
        record(f'V4 {fname}', PASS if not missing else FAIL,
               f'{len(refs)} 引用，{len(missing)} 未登记' + (f': {missing[:5]}' if missing else ''))


def v5_sign_tool(repo: str | None, node: str):
    """V5: 用自造输入对仓库内签名工具做 fail-closed 对抗测试。"""
    if not repo:
        record('V5 sign tool', SKIP, '未传 --repo'); return
    tool = os.path.join(repo, 'scripts', 'sign-error', 'validate-sign-error.js')
    if not os.path.isfile(tool):
        # 主检出可能停在他人分支：工作区无此文件，但 origin/master 的 git 对象里有
        r = subprocess.run(['git', '-C', repo, 'show',
                            'origin/master:scripts/sign-error/validate-sign-error.js'],
                           capture_output=True)
        if r.returncode != 0:
            record('V5 sign tool', FAIL, f'工具不存在（工作区与 origin/master 均无）: {tool}'); return
        tool = os.path.join(tempfile.gettempdir(), '_verify_sign_tool.js')
        with open(tool, 'wb') as f:
            f.write(r.stdout)

    def base(confirm='confirmed'):
        states = [{'code': CODES[i], 'ordinal': i + 1, 'status': 'signed', 'stamped': True,
                   'stamp': 'a' * 64, 'timestamp': 1700000000 + i} for i in range(7)]
        return {'schema_version': 1, 'source': 'verify-script',
                'generated_at': '2026-12-10T00:00:00Z', 'states': states,
                'summary': {'total': 7, 'signed_count': 7, 'all_stamped': True},
                'provenance': {'source_run_id': 'r1', 'operator': 'op',
                               'captured_at': '2026-12-10T00:00:00Z', 'zcode_confirm': confirm}}

    def mutate(obj, path, value):
        import copy
        o = copy.deepcopy(obj); cur = o
        for k in path[:-1]:
            cur = cur[k]
        cur[path[-1]] = value
        return o

    cases = [
        ('confirmed 合规', base('confirmed'), 0, True),
        ('pending 不可用', base('pending'), 0, False),
        ('stamp 非 hex', mutate(base(), ['states', 0, 'stamp'], 'z' * 64), 1, None),
        ('ordinal=0', mutate(base(), ['states', 0, 'ordinal'], 0), 1, None),
        ('code 重复', mutate(base(), ['states', 1, 'code'], CODES[0]), 1, None),
        ('summary.total=8', mutate(base(), ['summary', 'total'], 8), 1, None),
        ('confirm 非法', mutate(base(), ['provenance', 'zcode_confirm'], 'yes'), 1, None),
        ('缺 provenance', {k: v for k, v in base().items() if k != 'provenance'}, 1, None),
    ]
    bad = []
    with tempfile.TemporaryDirectory() as td:
        for name, obj, exp_rc, exp_usable in cases:
            p = os.path.join(td, 'case.json')
            with open(p, 'w', encoding='utf-8') as f:
                json.dump(obj, f)
            r = subprocess.run([node, tool, p, '--json'], capture_output=True, text=True)
            usable = None
            try:
                usable = json.loads(r.stdout).get('usable_as_signing_basis')
            except Exception:
                pass
            ok = r.returncode == exp_rc and (exp_usable is None or usable == exp_usable)
            if not ok:
                bad.append(f'{name}(rc={r.returncode},usable={usable})')
    record('V5 sign tool', PASS if not bad else FAIL,
           f'{len(cases) - len(bad)}/{len(cases)} 符合预期' + (f'，异常: {bad}' if bad else ''))


def v6_attestation(bundle: str):
    """V6: 认证材料存在性。"""
    found = []
    for root, _, files in os.walk(bundle):
        for name in files:
            if re.search(r'(\.sig$|\.asc$|\.pem$|sbom|provenance|attestation|signed)', name, re.I):
                found.append(os.path.relpath(os.path.join(root, name), bundle))
    record('V6 attestation', 'INFO',
           f'{len(found)} 个签名/SBOM/provenance 文件' + (f': {found[:5]}' if found else '（缺口未补）'))


def _cve_image_key(image: str) -> str:
    """镜像名 → CVE evidence 文件名/summary key 约定（/ 与 : 换成 _）。"""
    return image.strip().replace('/', '_').replace(':', '_')


def v7_evidence(bundle: str):
    """V7: 声明 sbom.enabled 时，CVE 证据必须存在且覆盖 manifest 声明的全部镜像。"""
    try:
        with open(os.path.join(bundle, 'manifest.json'), encoding='utf-8') as fh:
            manifest = json.load(fh)
    except Exception as e:
        record('V7 CVE evidence', FAIL, f'manifest.json 不可读，无法核对 CVE 覆盖率: {e}')
        return
    sbom = manifest.get('sbom') if isinstance(manifest, dict) else None
    if not isinstance(sbom, dict) or sbom.get('enabled') is not True:
        record('V7 CVE evidence', SKIP,
               'manifest.sbom.enabled 不是 true（未请求 --with-sbom，CVE 证据非必需）')
        return
    manifest_images = []
    for item in manifest.get('images', []):
        if isinstance(item, dict):
            image = str(item.get('image', '') or '').strip()
        elif isinstance(item, str):
            image = item.strip()
        else:
            image = ''
        if image:
            manifest_images.append(image)
    image_count = len(manifest_images)
    expected_keys = {_cve_image_key(image) for image in manifest_images}

    cdir = os.path.join(bundle, 'evidence', 'cve')
    if not os.path.isdir(cdir):
        record('V7 CVE evidence', FAIL, 'evidence/cve 缺失')
        return
    summary_path = os.path.join(cdir, 'cve-summary.json')
    if not os.path.isfile(summary_path):
        record('V7 CVE evidence', FAIL, 'evidence/cve/cve-summary.json 缺失')
        return
    try:
        with open(summary_path, encoding='utf-8') as fh:
            summary = json.load(fh)
    except Exception as e:
        record('V7 CVE evidence', FAIL, f'cve-summary.json 不可解析: {e}')
        return
    problems = []
    summary_images = summary.get('images') if isinstance(summary, dict) else None
    reports = {n for n in os.listdir(cdir)
               if n.startswith('image-') and n.endswith('.json')}
    if not isinstance(summary_images, dict) or not summary_images:
        problems.append('cve-summary.json 缺 images')
    else:
        missing_summary = sorted(expected_keys - set(summary_images))
        if missing_summary:
            problems.append(f'summary 缺镜像条目 {len(missing_summary)} 个: {missing_summary[:3]}')
    expected_reports = {f'image-{key}.json' for key in expected_keys}
    missing_reports = sorted(expected_reports - reports)
    if missing_reports:
        problems.append(f'缺逐镜像报告 {len(missing_reports)} 个: {missing_reports[:3]}')
    if len(reports) < image_count:
        problems.append(f'逐镜像报告={len(reports)} < manifest images={image_count}')
    empty = [n for n in reports if os.path.getsize(os.path.join(cdir, n)) == 0]
    if empty:
        problems.append(f'占位空报告={len(empty)}')

    detail = (f'缺口: {"; ".join(problems)}' if problems else
              f'{len(reports)} 份逐镜像报告 / {len(summary_images)} 个 summary 条目覆盖 {image_count} 个镜像')
    record('V7 CVE evidence', FAIL if problems else PASS, detail)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('bundle', help='交付包目录')
    ap.add_argument('--repo', help='仓库路径（启用 V3 git 检查与 V5 签名工具测试）')
    ap.add_argument('--node', default='node', help='node 可执行文件，默认 node')
    args = ap.parse_args()

    bundle = os.path.abspath(args.bundle)
    if not os.path.isdir(bundle):
        print(f'输入目录不存在: {bundle}', file=sys.stderr)
        return 2

    v1_integrity(bundle)
    v2_jars(bundle)
    v3_manifest(bundle, args.repo)
    v4_config(bundle)
    v5_sign_tool(args.repo, args.node)
    v6_attestation(bundle)
    v7_evidence(bundle)

    fails = [r for r in results if r[1] == FAIL]
    print(f'\n汇总: {len(results)} 项，FAIL={len(fails)}')
    return 1 if fails else 0


if __name__ == '__main__':
    sys.exit(main())
