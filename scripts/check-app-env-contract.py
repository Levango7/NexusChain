#!/usr/bin/env python3
"""application 必需占位符 ↔ docker-compose.prod.yml 环境映射门禁。

背景
    2026-12-25 冷加载实测：api-gateway 的 application.yml 里
    `${NEX_API_KEYS}` / `${NEX_HMAC_SECRET}` 没有默认值，但 prod compose
    未注入 ⇒ 启动即 PlaceholderResolutionException。`check-prod-env.sh`
    只覆盖「compose 的 :? 变量 → .env.prod.example」，不能发现
    「application 必需变量 → compose environment 缺键」。

口径
    只扫描各模块 src/main/resources 下、prod 实际会加载的
    application.yml/.yaml/.properties 与 application-prod.*；
    只看未注释的 **无默认值** `${VAR}` 占位符（`${VAR:default}` 可选）。
    若模块是 docker-compose.prod.yml 的服务，则该 VAR 必须出现在对应
    服务的 environment 键里；不是 prod compose 服务的模块显式 SKIP
    （例如库形态的 nexus-consortium），不静默当成通过。

    本脚本不替代 check-prod-env.sh：
      application 必需 VAR → compose environment   （本脚本）
      compose ${VAR:?} → .env.prod.example          （check-prod-env.sh）

用法
    python scripts/check-app-env-contract.py [--repo <dir>] [--compose <file>]

退出码
    0 = 对 prod compose 服务的必需占位符全部有映射；1 = 有缺失；2 = 输入不可读
"""
from __future__ import annotations

import argparse
import os
import re
from pathlib import Path


REPO_ROOT = Path(__file__).resolve().parent.parent
APP_CONFIG_RE = re.compile(r'^application(?:-prod)?\.(ya?ml|properties)$')
PLACEHOLDER_NAME_RE = re.compile(r'[A-Za-z_][A-Za-z0-9_.-]*')
SKIP_DIRS = {'.git', 'build', '.gradle', 'node_modules', 'target', 'dist'}


def strip_yaml_comment(line: str) -> str:
    """去掉 YAML 行内 # 注释（保留引号内内容）。"""
    in_single = in_double = escaped = False
    for index, char in enumerate(line):
        if in_double:
            if escaped:
                escaped = False
            elif char == '\\':
                escaped = True
            elif char == '"':
                in_double = False
        elif in_single:
            if char == "'":
                in_single = False
        elif char == '"':
            in_double = True
        elif char == "'":
            in_single = True
        elif char == '#' and (index == 0 or line[index - 1].isspace()):
            return line[:index]
    return line


def parse_compose_services(compose_text: str) -> dict[str, set[str]]:
    """解析 compose services.<svc>.environment 的键集合（不依赖 PyYAML）。"""
    envs: dict[str, set[str]] = {}
    in_services = False
    service: str | None = None
    section: str | None = None
    for raw in compose_text.splitlines():
        if not raw.strip() or raw.lstrip().startswith('#'):
            continue
        if raw[:1] not in (' ', '\t'):
            in_services = bool(re.match(r'^services:\s*(?:#.*)?$', raw))
            service = section = None
            continue
        if not in_services:
            continue
        match = re.match(r'^ {2}([A-Za-z0-9_.-]+):\s*(?:#.*)?$', raw)
        if match:
            service = match.group(1)
            section = None
            envs.setdefault(service, set())
            continue
        if service is None:
            continue
        match = re.match(r'^ {4}([A-Za-z0-9_.-]+):', raw)
        if match:
            section = match.group(1)
            continue
        if section != 'environment':
            continue
        if raw.startswith('      - '):
            item = re.match(r'^ {6}-\s+([A-Za-z_][A-Za-z0-9_.-]*)\s*=', raw)
        else:
            item = re.match(r'^ {6}([A-Za-z_][A-Za-z0-9_.-]*)\s*:', raw)
        if item:
            envs[service].add(item.group(1))
    return envs


def _active_config_text(path: Path) -> str:
    """读取实际生效的配置文本；排除整行注释和 YAML 行内注释。"""
    lines = []
    for line in path.read_text(encoding='utf-8').splitlines():
        if path.suffix.lower() == '.properties':
            if line.lstrip().startswith(('#', '!')):
                continue
            lines.append(line)
        else:
            lines.append(strip_yaml_comment(line))
    return '\n'.join(lines)


def find_app_configs(repo: Path) -> list[Path]:
    """返回 prod 会加载的 application 配置（base + prod profile）。"""
    found = []
    for dirpath, dirnames, filenames in os.walk(repo):
        dirnames[:] = [name for name in dirnames if name not in SKIP_DIRS]
        for name in filenames:
            if not APP_CONFIG_RE.match(name):
                continue
            path = Path(dirpath) / name
            rel = path.relative_to(repo).as_posix()
            if 'src/main/resources' not in rel:
                continue
            found.append(path)
    return sorted(found)


def required_placeholders(path: Path) -> list[tuple[str, int]]:
    """返回 (占位符名, 行号) 列表；只收顶层无默认值的 `${VAR}`。

    例：`${NEX_DB_PASSWORD:${DB_PASSWORD}}` 的 DB_PASSWORD 只是回退值，
    不能算「无默认值的必需占位符」——否则会误报缺 compose 映射。
    """
    raw_lines = path.read_text(encoding='utf-8').splitlines()
    result = []
    for number, raw in enumerate(raw_lines, 1):
        if path.suffix.lower() == '.properties':
            if raw.lstrip().startswith(('#', '!')):
                continue
            line = raw
        else:
            line = strip_yaml_comment(raw)
        index = 0
        while True:
            start = line.find('${', index)
            if start < 0:
                break
            depth = 0
            end = -1
            cursor = start
            while cursor < len(line):
                if line.startswith('${', cursor):
                    depth += 1
                    cursor += 2
                    continue
                if line[cursor] == '}':
                    depth -= 1
                    if depth == 0:
                        end = cursor
                        break
                cursor += 1
            if end < 0:
                break
            body = line[start + 2:end]
            if ':' not in body and PLACEHOLDER_NAME_RE.fullmatch(body):
                result.append((body, number))
            index = end + 1
    return result


def scan(repo: Path, compose: Path) -> dict:
    envs = parse_compose_services(compose.read_text(encoding='utf-8'))
    required = {}
    for path in find_app_configs(repo):
        rel = path.relative_to(repo).as_posix()
        module = rel.split('/', 1)[0]
        for var, line in required_placeholders(path):
            required.setdefault((module, var), f'{rel}:{line}')

    errors = []
    checked = []
    skipped: dict[str, list[str]] = {}
    for (module, var), location in sorted(required.items()):
        if module not in envs:
            skipped.setdefault(module, []).append(var)
            continue
        checked.append((module, var, location))
        if var not in envs[module]:
            errors.append((module, var, location))
    return {'errors': errors, 'checked': checked, 'skipped': skipped}


def main() -> int:
    parser = argparse.ArgumentParser(description='应用必需占位符 ↔ prod compose 环境映射门禁')
    parser.add_argument('--repo', default=str(REPO_ROOT))
    parser.add_argument('--compose', default=None)
    args = parser.parse_args()
    repo = Path(args.repo).resolve()
    compose = Path(args.compose).resolve() if args.compose else repo / 'docker-compose.prod.yml'
    if not repo.is_dir() or not compose.is_file():
        print(f'ERROR: 找不到输入（repo={repo}, compose={compose}）')
        return 2
    try:
        result = scan(repo, compose)
    except (OSError, UnicodeError) as exc:
        print(f'ERROR: 读取输入失败：{exc}')
        return 2

    print('=== application 必需占位符 ↔ prod compose 环境映射 ===')
    for module, var, where in result['checked']:
        print(f'  OK  {module}: {var}  ({where})')
    for module, variables in sorted(result['skipped'].items()):
        print(f'  SKIP {module}: {", ".join(variables)}（不是 %s 的服务）' % compose.name)
    if result['errors']:
        print()
        print(f'❌ 有 {len(result["errors"])} 个必需占位符未在对应 compose 服务中注入：')
        for module, var, where in result['errors']:
            print(f'  - {module}: {var} 来自 {where}')
        print()
        print('修复：在 %s 的对应服务 environment 中映射该键（并确认 .env.prod.example 有来源）；'
              '不要用空默认值把缺失悄悄吞掉。' % compose)
        return 1
    print(f'OK: {len(result["checked"])} 个必需占位符均有 prod compose environment 映射')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
