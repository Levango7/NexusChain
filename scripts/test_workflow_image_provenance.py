#!/usr/bin/env python3
"""镜像构建 provenance 标签回归（stdlib unittest）。

所有 docker/build-push-action 的发布路径（master 重试 3 段、release dryrun/正式）
必须写入标准 OCI 标签 `org.opencontainers.image.revision=${{ github.sha }}` 和
`org.opencontainers.image.source=...`，否则后续 bundle 无法按源码 commit 核对镜像。
"""
from __future__ import annotations

import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent
REVISION = 'org.opencontainers.image.revision=${{ github.sha }}'
SOURCE = 'org.opencontainers.image.source=${{ github.server_url }}/${{ github.repository }}'


def build_push_blocks(text: str) -> list[str]:
    """按 YAML 缩进收集每个 build-push-action 步骤的块（不依赖 PyYAML）。"""
    lines = text.splitlines()
    blocks = []
    for index, line in enumerate(lines):
        if 'uses: docker/build-push-action@' not in line:
            continue
        indent = len(line) - len(line.lstrip())
        # `uses:` 与 `with:` 同缩进，不能用 uses 的缩进当终止边界；
        # 往上找本 step 的 `- name:` 行，用它的缩进判下一步开始。
        step_indent = None
        for previous in reversed(lines[:index]):
            stripped = previous.lstrip()
            if stripped.startswith('- ') and len(previous) - len(stripped) < indent:
                step_indent = len(previous) - len(stripped)
                break
        if step_indent is None:
            continue
        body = []
        for follow in lines[index + 1:]:
            if not follow.strip():
                continue
            if len(follow) - len(follow.lstrip()) <= step_indent:
                break
            body.append(follow)
        blocks.append('\n'.join(body))
    return blocks


def missing_labels(text: str) -> list[int]:
    """返回缺 revision 或 source 标签的 build-push-action 序号（从 1 开始）。"""
    return [index for index, block in enumerate(build_push_blocks(text), 1)
            if REVISION not in block or SOURCE not in block]


class WorkflowImageProvenanceTests(unittest.TestCase):
    def test_all_published_image_build_blocks_carry_revision_and_source(self):
        ci = (ROOT / '.github/workflows/ci.yml').read_text(encoding='utf-8')
        release = (ROOT / '.github/workflows/release.yml').read_text(encoding='utf-8')
        self.assertEqual(3, len(build_push_blocks(ci)))
        self.assertEqual(2, len(build_push_blocks(release)))
        self.assertEqual([], missing_labels(ci))
        self.assertEqual([], missing_labels(release))

    def test_missing_labels_are_detected(self):
        sample = """\
      - name: build
        uses: docker/build-push-action@v7
        with:
          push: true
          tags: example:latest
"""
        self.assertEqual([1], missing_labels(sample))

    def test_labels_must_use_github_sha(self):
        sample = """\
      - name: build
        uses: docker/build-push-action@v7
        with:
          labels: |
            org.opencontainers.image.revision=${{ github.ref_name }}
            org.opencontainers.image.source=${{ github.server_url }}/${{ github.repository }}
"""
        self.assertEqual([1], missing_labels(sample))


if __name__ == '__main__':
    unittest.main(verbosity=2)
