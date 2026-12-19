#!/usr/bin/env node
/**
 * validate-sign-error.js 的单元自测。
 *
 * 所有夹具均为 SYNTHETIC UNIT-TEST FIXTURES，不是真实 sign_error.json，
 * 不得作为真实签发依据、不得伪造人云跑值或 Zcode confirm。
 * 用途仅证明校验器的 fail-closed / pending-dry-run / confirmed-usable 逻辑。
 */
const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const VALIDATOR = path.join(__dirname, 'validate-sign-error.js');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'sign-validator-test-'));
let passed = 0;

const CODES = [
  'mint_metadata_ok', 'mint_abstract', 'mint_minting', 'minting',
  'minted', 'mint_provider_pay', 'mint_provider_return',
];
function fixture(confirm = 'pending') {
  return {
    schema_version: 1,
    source: 'synthetic-unit-test',
    generated_at: '2026-12-05T00:00:00Z',
    states: CODES.map((code, i) => ({
      code,
      ordinal: i + 1,
      status: 'signed',
      stamped: true,
      stamp: 'a'.repeat(64),
      timestamp: 1700000000 + i,
    })),
    summary: { signed_count: 7, total: 7, all_stamped: true },
    provenance: {
      source_run_id: 'synthetic-run',
      operator: 'unit-test',
      captured_at: '2026-12-05T00:00:00Z',
      zcode_confirm: confirm,
    },
  };
}
function run(doc, extra = []) {
  const file = path.join(tmp, `case-${passed}-${Math.random().toString(16).slice(2)}.json`);
  if (doc !== null) fs.writeFileSync(file, typeof doc === 'string' ? doc : JSON.stringify(doc));
  const r = spawnSync(process.execPath, [VALIDATOR, doc === null ? file : file, '--json', ...extra], { encoding: 'utf8' });
  return { code: r.status, out: (r.stdout || '') + (r.stderr || '') };
}
function check(name, fn) {
  try { fn(); passed++; console.log('PASS ' + name); }
  catch (e) { console.error('FAIL ' + name + ': ' + e.message); process.exitCode = 1; }
}

check('pending 合成件：结构通过但仅 dry-run', () => {
  const r = run(fixture('pending'));
  assert.strictEqual(r.code, 0, r.out);
  const j = JSON.parse(r.out);
  assert.strictEqual(j.valid, true);
  assert.strictEqual(j.usable_as_signing_basis, false);
  assert.strictEqual(j.mode, 'dry-run-only');
});

check('pending + --require-confirmed：拒绝', () => {
  const r = run(fixture('pending'), ['--require-confirmed']);
  assert.strictEqual(r.code, 1, r.out);
});

check('confirmed 合成件：仅自测 usable=true', () => {
  const r = run(fixture('confirmed'));
  assert.strictEqual(r.code, 0, r.out);
  assert.strictEqual(JSON.parse(r.out).usable_as_signing_basis, true);
});

check('缺 states：fail-closed', () => {
  const d = fixture(); delete d.states;
  assert.strictEqual(run(d).code, 1);
});

check('未知 schema_version：fail-closed', () => {
  const d = fixture(); d.schema_version = 2;
  assert.strictEqual(run(d).code, 1);
});

check('states 非 7 条：fail-closed', () => {
  const d = fixture(); d.states.pop();
  assert.strictEqual(run(d).code, 1);
});

check('ordinal 重复：fail-closed', () => {
  const d = fixture(); d.states[1].ordinal = 1;
  assert.strictEqual(run(d).code, 1);
});

check('stamped=false：fail-closed', () => {
  const d = fixture(); d.states[0].stamped = false;
  assert.strictEqual(run(d).code, 1);
});

check('stamp 非 64 hex：fail-closed', () => {
  const d = fixture(); d.states[0].stamp = 'xyz';
  assert.strictEqual(run(d).code, 1);
});

check('summary 与 states 不自洽：fail-closed', () => {
  const d = fixture(); d.summary.total = 6;
  assert.strictEqual(run(d).code, 1);
});

check('zcode_confirm 非枚举：fail-closed', () => {
  const d = fixture('yes');
  assert.strictEqual(run(d).code, 1);
});

check('非法 JSON：fail-closed', () => {
  assert.strictEqual(run('{not json').code, 1);
});

check('不存在文件：IO 错误 exit 2', () => {
  const r = spawnSync(process.execPath, [VALIDATOR, path.join(tmp, 'no-such.json')], { encoding: 'utf8' });
  assert.strictEqual(r.status, 2);
});

check('--report：生成红acted报告且不含 stamp 明文', () => {
  const rp = path.join(tmp, 'report.json');
  const r = run(fixture('pending'), ['--report', rp]);
  assert.strictEqual(r.code, 0, r.out);
  const text = fs.readFileSync(rp, 'utf8');
  const j = JSON.parse(text);
  assert.strictEqual(j.schema, 'sign-error-validation-report/v1');
  assert.strictEqual(j.usable_as_signing_basis, false);
  assert.strictEqual(j.mode, 'dry-run-only');
  assert.strictEqual(j.states.length, 7);
  assert.strictEqual(j.states[0].stamp, undefined);
  assert.ok(!text.includes('a'.repeat(64)), '报告不得包含 stamp 明文');
  assert.strictEqual(j.provenance.source_run_id, 'synthetic-run');
  assert.strictEqual(j.sign4susps_present, false);
  assert.ok(j.input.sha256 && j.input.sha256.length === 64);
});

check('--report 缺输出路径：exit 2', () => {
  const r = spawnSync(process.execPath, [VALIDATOR, path.join(tmp, 'case-0-x.json'), '--report'], { encoding: 'utf8' });
  assert.strictEqual(r.status, 2);
});

function writeCodes(name, value) {
  const p = path.join(tmp, name);
  fs.writeFileSync(p, typeof value === 'string' ? value : JSON.stringify(value));
  return p;
}

check('--codes 外部状态集合：匹配时可用，且不沿用草稿候选', () => {
  const custom = ['s1', 's2', 's3', 's4', 's5', 's6', 's7'];
  const d = fixture('pending');
  d.states = custom.map((code, i) => ({ ...d.states[i], code }));
  const cp = writeCodes('custom-codes.json', { codes: custom });
  const r = run(d, ['--codes', cp]);
  assert.strictEqual(r.code, 0, r.out);
  const j = JSON.parse(r.out);
  assert.strictEqual(j.valid, true);
  assert.ok(j.codeset_source.startsWith('external:'));
});

check('--codes 外部状态集合：不匹配即 fail-closed', () => {
  const cp = writeCodes('other-codes.json', ['x1', 'x2', 'x3', 'x4', 'x5', 'x6', 'x7']);
  assert.strictEqual(run(fixture('pending'), ['--codes', cp]).code, 1);
});

check('--codes 非 7 个状态：exit 2', () => {
  const cp = writeCodes('short-codes.json', ['a', 'b']);
  assert.strictEqual(run(fixture('pending'), ['--codes', cp]).code, 2);
});

check('--codes 重复状态：exit 2', () => {
  const cp = writeCodes('dup-codes.json', ['a', 'a', 'b', 'c', 'd', 'e', 'f']);
  assert.strictEqual(run(fixture('pending'), ['--codes', cp]).code, 2);
});

check('--codes 非法 JSON：exit 2', () => {
  const cp = writeCodes('bad-codes.json', '{not json');
  assert.strictEqual(run(fixture('pending'), ['--codes', cp]).code, 2);
});

check('--codes 缺路径：exit 2', () => {
  const r = spawnSync(process.execPath, [VALIDATOR, path.join(tmp, 'case-0-x.json'), '--codes'], { encoding: 'utf8' });
  assert.strictEqual(r.status, 2);
});

console.log(`\n${passed} checks passed（synthetic fixtures only）`);
if (process.exitCode) process.exit(1);
