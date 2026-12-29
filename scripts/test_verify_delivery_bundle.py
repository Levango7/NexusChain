#!/usr/bin/env python3
"""交付校验器缺口回归（标准库 unittest，不依赖真实交付包）。

钉住 V3 的“空 gitSha 不能静默 SKIP”、V7 的“CVE 证据必须覆盖全部镜像”
以及 V8 的“第一方镜像 revision 标签一致、缺标签要红”，防止以后改
verify-delivery-bundle.py 时把契约重新弄丢。
"""
from __future__ import annotations

import importlib.util
import io
import json
import os
import shutil
import tarfile
import tempfile
import unittest


HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, 'verify-delivery-bundle.py')


def load_validator():
    spec = importlib.util.spec_from_file_location('verify_delivery_bundle', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def write_json(path, value):
    with open(path, 'w', encoding='utf-8') as fh:
        json.dump(value, fh)


def write_image_tar(path, labels):
    """生成最小 docker-save 结构：manifest.json + config JSON。"""
    config = json.dumps({'created': '2026-12-29T00:00:00Z',
                         'config': {'Labels': labels}}).encode('utf-8')
    docker_manifest = json.dumps([{'Config': 'config.json', 'RepoTags': ['example:1'],
                                   'Layers': []}]).encode('utf-8')
    with tarfile.open(path, 'w') as archive:
        for name, payload in (('manifest.json', docker_manifest), ('config.json', config)):
            info = tarfile.TarInfo(name)
            info.size = len(payload)
            archive.addfile(info, io.BytesIO(payload))


class VerifierContractTests(unittest.TestCase):
    def setUp(self):
        self.mod = load_validator()
        self.mod.results.clear()
        self.tmp = tempfile.TemporaryDirectory()
        self.bundle = self.tmp.name
        write_json(os.path.join(self.bundle, 'manifest.json'), {
            'imageCount': 1,
            'images': [{'image': 'example:1'}],
            'gitSha': '',
            'sbom': {'enabled': True},
        })
        with open(os.path.join(self.bundle, 'images.lock'), 'w', encoding='utf-8') as fh:
            fh.write('example:1\n')

    def tearDown(self):
        self.tmp.cleanup()

    def test_empty_git_sha_fails_even_without_repo(self):
        self.mod.v3_manifest(self.bundle, None)
        statuses = {dim: status for dim, status, _ in self.mod.results}
        self.assertEqual(self.mod.FAIL, statuses.get('V3 gitSha'))
        self.assertEqual(self.mod.FAIL, statuses.get('V3 manifest'))

    def test_unknown_git_sha_fails(self):
        write_json(os.path.join(self.bundle, 'manifest.json'), {
            'imageCount': 1,
            'images': [{'image': 'example:1'}],
            'gitSha': 'unknown',
            'sbom': {'enabled': True},
        })
        self.mod.v3_manifest(self.bundle, None)
        statuses = {dim: status for dim, status, _ in self.mod.results}
        self.assertEqual(self.mod.FAIL, statuses.get('V3 gitSha'))
        self.assertEqual(self.mod.FAIL, statuses.get('V3 manifest'))

    def test_missing_cve_evidence_fails(self):
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

    def test_sbom_not_requested_skips(self):
        write_json(os.path.join(self.bundle, 'manifest.json'), {
            'imageCount': 1, 'images': [{'image': 'example:1'}],
            'gitSha': '', 'sbom': {'enabled': False},
        })
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.SKIP, self.mod.results[-1][1])

    def test_cve_evidence_must_cover_manifest_images(self):
        cve = os.path.join(self.bundle, 'evidence', 'cve')
        os.makedirs(cve)
        write_json(os.path.join(cve, 'cve-summary.json'), {'images': {'example_1': {}}})
        with open(os.path.join(cve, 'image-example_1.json'), 'w', encoding='utf-8') as fh:
            fh.write('{"Results": []}')
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.PASS, self.mod.results[-1][1])

        write_json(os.path.join(cve, 'cve-summary.json'), {'images': {}})
        self.mod.results.clear()
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

    def test_cve_evidence_must_match_image_names(self):
        cve = os.path.join(self.bundle, 'evidence', 'cve')
        os.makedirs(cve)
        write_json(os.path.join(cve, 'cve-summary.json'), {'images': {'other_1': {}}})
        with open(os.path.join(cve, 'image-other_1.json'), 'w', encoding='utf-8') as fh:
            fh.write('{"Results": []}')
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

        # 数量对但 summary 名不对、报告名也不对，均必须失败（不能只数个数）
        write_json(os.path.join(cve, 'cve-summary.json'), {'images': {'example_1': {}}})
        self.mod.results.clear()
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

        with open(os.path.join(cve, 'image-example_1.json'), 'w', encoding='utf-8') as fh:
            fh.write('{"Results": []}')
        write_json(os.path.join(cve, 'cve-summary.json'), {'images': {'other_1': {}}})
        self.mod.results.clear()
        self.mod.v7_evidence(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])


class ImageProvenanceTests(unittest.TestCase):
    IMAGE = 'ghcr.io/levango7/nexuschain/nexus-gateway:v1'

    def setUp(self):
        self.mod = load_validator()
        self.mod.results.clear()
        self.tmp = tempfile.TemporaryDirectory()
        self.bundle = self.tmp.name
        self.sha = 'a' * 40
        os.makedirs(os.path.join(self.bundle, 'images'))
        write_json(os.path.join(self.bundle, 'manifest.json'), {
            'gitSha': self.sha,
            'images': [{'image': self.IMAGE}, {'image': 'busybox:1.36'}],
        })
        self.tar_path = self._tar_path(self.IMAGE)
        write_image_tar(self.tar_path, {'org.opencontainers.image.revision': self.sha})

    def tearDown(self):
        self.tmp.cleanup()

    def _tar_path(self, image):
        return os.path.join(self.bundle, 'images',
                            image.replace('/', '_').replace(':', '_') + '.tar')

    def test_first_party_same_revision_passes(self):
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual(self.mod.PASS, self.mod.results[-1][1])

    def test_missing_revision_label_fails(self):
        write_image_tar(self.tar_path, {})
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

    def test_mixed_revisions_fail(self):
        other = 'ghcr.io/levango7/nexuschain/nexus-bridge:v1'
        write_json(os.path.join(self.bundle, 'manifest.json'), {
            'gitSha': self.sha,
            'images': [{'image': self.IMAGE}, {'image': other}],
        })
        write_image_tar(self._tar_path(other), {
            'org.opencontainers.image.revision': 'b' * 40})
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])
        self.assertIn('偏斜', self.mod.results[-1][2])

    def test_same_but_not_manifest_sha_warns(self):
        write_image_tar(self.tar_path, {'org.opencontainers.image.revision': 'b' * 40})
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual('WARN', self.mod.results[-1][1])

    def test_missing_tar_fails(self):
        os.remove(self.tar_path)
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual(self.mod.FAIL, self.mod.results[-1][1])

    def test_missing_images_dir_skips(self):
        shutil.rmtree(os.path.join(self.bundle, 'images'))
        self.mod.v8_image_provenance(self.bundle)
        self.assertEqual(self.mod.SKIP, self.mod.results[-1][1])


if __name__ == '__main__':
    unittest.main(verbosity=2)
