#!/usr/bin/env python3
"""application 必需占位符 ↔ prod compose 环境映射门禁回归（stdlib unittest）。"""
from __future__ import annotations

import importlib.util
import os
import tempfile
import unittest
from pathlib import Path


HERE = Path(__file__).resolve().parent
SCRIPT = HERE / 'check-app-env-contract.py'


def load_checker():
    spec = importlib.util.spec_from_file_location('check_app_env_contract', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def write(root: Path, rel: str, text: str) -> None:
    path = root / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding='utf-8')


COMPOSE_OK = """\
services:
  sample-service:
    image: example
    environment:
      - REQUIRED_TOKEN=${REQUIRED_TOKEN:?}
      - OTHER=value
"""


class AppEnvContractTests(unittest.TestCase):
    def setUp(self):
        self.mod = load_checker()
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)
        self.compose = self.repo / 'docker-compose.prod.yml'
        write(self.repo, 'sample-service/src/main/resources/application.yml',
              'auth:\n  token: ${REQUIRED_TOKEN}\n')
        write(self.repo, 'docker-compose.prod.yml', COMPOSE_OK)

    def tearDown(self):
        self.tmp.cleanup()

    def test_required_placeholder_mapped_passes(self):
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual([], result['errors'])
        self.assertEqual([('sample-service', 'REQUIRED_TOKEN',
                           'sample-service/src/main/resources/application.yml:2')],
                         result['checked'])

    def test_missing_compose_environment_key_fails(self):
        write(self.repo, 'docker-compose.prod.yml',
              'services:\n  sample-service:\n    environment:\n      - OTHER=value\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual(['sample-service'], [item[0] for item in result['errors']])
        self.assertEqual('REQUIRED_TOKEN', result['errors'][0][1])

    def test_default_value_and_comments_are_not_required(self):
        write(self.repo, 'sample-service/src/main/resources/application.yml',
              'optional: ${MAYBE:fallback}\n# ${COMMENT_ONLY}\nport: 8080  # ${INLINE_COMMENT}\n')
        write(self.repo, 'docker-compose.prod.yml', 'services:\n  sample-service:\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual([], result['errors'])
        self.assertEqual([], result['checked'])

    def test_dev_profile_is_not_scanned(self):
        write(self.repo, 'sample-service/src/main/resources/application-dev.yml',
              'dev-only: ${DEV_ONLY}\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual([], result['errors'])
        self.assertEqual(1, len(result['checked']))

    def test_prod_profile_is_scanned(self):
        write(self.repo, 'sample-service/src/main/resources/application-prod.yml',
              'prod-only: ${PROD_ONLY}\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual(['PROD_ONLY'], [item[1] for item in result['errors']])

    def test_nested_fallback_is_not_treated_as_required(self):
        write(self.repo, 'sample-service/src/main/resources/application.yml',
              'password: ${REQUIRED_TOKEN:${FALLBACK_TOKEN}}\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual([], result['errors'])
        self.assertEqual([], result['checked'])

    def test_non_compose_module_is_reported_as_skipped(self):
        write(self.repo, 'library-module/src/main/resources/application.yml',
              'password: ${DB_PASSWORD}\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual(['DB_PASSWORD'], result['skipped'].get('library-module'))
        self.assertEqual([], result['errors'])

    def test_dict_style_environment_is_supported(self):
        write(self.repo, 'docker-compose.prod.yml',
              'services:\n  sample-service:\n    environment:\n'
              '      REQUIRE_TOKEN: ${REQUIRE_TOKEN:?}\n')
        write(self.repo, 'sample-service/src/main/resources/application.yml',
              'token: ${REQUIRE_TOKEN}\n')
        result = self.mod.scan(self.repo, self.compose)
        self.assertEqual([], result['errors'])
        self.assertEqual(1, len(result['checked']))


if __name__ == '__main__':
    unittest.main(verbosity=2)
