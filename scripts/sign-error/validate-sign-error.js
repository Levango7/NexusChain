#!/usr/bin/env node
/**
 * validate-sign-error.js — sign_error.json 输入契约校验器（fail-closed）
 *
 * 依据: docs/money-payment-sign-contract.md §4 + #797（外部数据未就位）。
 * 默认 DEFAULT_CODES 只是 draft-candidate 状态集合，不是已确认真实状态名；
 * 到件时须以人云导出实际状态名 + ZCode confirm 为准，不一致即 fail-closed。
 * 本脚本只做契约校验，不生成、不补全、不猜测任何真实签名值/计数/stamp/confirm 状态。
 *
 * 用法:
 *   node validate-sign-error.js <sign_error.json> [--require-confirmed] [--json]
 *
 * 退出码:
 *   0  结构校验通过（--require-confirmed 下还要求 provenance.zcode_confirm === "confirmed"）
 *   1  校验失败 / 不可作为真实签发依据（fail-closed，无降级）
 *   2  用法或 IO 错误
 */
const fs = require('fs');

const args = process.argv.slice(2);
const REQUIRE_CONFIRMED = args.includes('--require-confirmed');
const JSON_OUT = args.includes('--json');
const positional = [];
let reportPath = null;
let codesPath = null;
for (let i = 0; i < args.length; i++) {
  if (args[i] === '--report') {
    reportPath = args[++i];
    if (!reportPath) {
      console.error('--report 需要一个输出路径');
      process.exit(2);
    }
  } else if (args[i] === '--codes') {
    codesPath = args[++i];
    if (!codesPath) {
      console.error('--codes 需要一个状态集合 JSON 文件路径');
      process.exit(2);
    }
  } else if (!args[i].startsWith('--')) {
    positional.push(args[i]);
  }
}
const file = positional[0];

if (!file) {
  console.error('用法: node validate-sign-error.js <sign_error.json> [--require-confirmed] [--json] [--report <path>] [--codes <codes.json>]');
  process.exit(2);
}

const DEFAULT_CODES = [
  'mint_metadata_ok', 'mint_abstract', 'mint_minting', 'minting',
  'minted', 'mint_provider_pay', 'mint_provider_return',
];

let codeSet = DEFAULT_CODES;
let codesetSource = 'default-draft-candidate';
if (codesPath) {
  try {
    const cdoc = JSON.parse(fs.readFileSync(codesPath, 'utf8').replace(/^\uFEFF/, ''));
    const arr = Array.isArray(cdoc) ? cdoc : cdoc.codes;
    if (!Array.isArray(arr) || arr.length !== 7 || new Set(arr).size !== 7 || arr.some(x => typeof x !== 'string' || !x.trim())) {
      throw new Error('codes 必须是 7 个唯一非空字符串（数组或 {codes:[...]}）');
    }
    codeSet = arr;
    codesetSource = 'external:' + codesPath;
  } catch (e) {
    console.error('codes 文件无效: ' + e.message);
    process.exit(2);
  }
}

const errors = [];
const fail = msg => { errors.push(msg); };
const isObj = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const isInt = v => Number.isInteger(v);
const isIso = v => typeof v === 'string' && !Number.isNaN(Date.parse(v)) && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}/.test(v);

let raw;
try {
  raw = fs.readFileSync(file, 'utf8').replace(/^\uFEFF/, '');
} catch (e) {
  console.error('IO 错误: ' + e.message);
  process.exit(2);
}

let doc;
try {
  doc = JSON.parse(raw);
} catch (e) {
  fail('JSON 解析失败: ' + e.message);
  doc = null;
}

if (doc !== null) {
  if (!isObj(doc)) {
    fail('根节点必须是对象');
  } else {
    // 1. schema_version：未知版本一律拒
    if (doc.schema_version !== 1) fail(`schema_version 必须为 1（实际 ${JSON.stringify(doc.schema_version)}）`);

    // 2. 顶层必填
    for (const k of ['source', 'generated_at', 'states', 'summary', 'provenance']) {
      if (!(k in doc)) fail(`缺少必填字段 ${k}`);
    }
    if (typeof doc.source === 'string' && doc.source.length === 0) fail('source 不能为空字符串');
    if ('generated_at' in doc && !isIso(doc.generated_at)) fail('generated_at 必须是 ISO 8601 date-time');

    // 3. states：恰好 7 条，ordinal 1-7 唯一，code 集合符合草稿且不重复
    if (!Array.isArray(doc.states)) {
      fail('states 必须是数组');
    } else {
      if (doc.states.length !== 7) fail(`states 必须恰好 7 条（实际 ${doc.states.length}）`);
      const seenOrd = new Set(), seenCode = new Set();
      doc.states.forEach((s, i) => {
        const at = `states[${i}]`;
        if (!isObj(s)) { fail(`${at} 必须是对象`); return; }
        for (const k of ['code', 'ordinal', 'status', 'stamped', 'stamp', 'timestamp']) {
          if (!(k in s)) fail(`${at} 缺少 ${k}`);
        }
        if ('code' in s) {
          if (typeof s.code !== 'string' || !codeSet.includes(s.code)) fail(`${at}.code 不在当前 7 状态集合内（${codesetSource}）: ${JSON.stringify(s.code)}`);
          else if (seenCode.has(s.code)) fail(`${at}.code 重复: ${s.code}`);
          else seenCode.add(s.code);
        }
        if ('ordinal' in s) {
          if (!isInt(s.ordinal) || s.ordinal < 1 || s.ordinal > 7) fail(`${at}.ordinal 必须是 1-7 整数`);
          else if (seenOrd.has(s.ordinal)) fail(`${at}.ordinal 重复: ${s.ordinal}`);
          else seenOrd.add(s.ordinal);
        }
        if ('status' in s && s.status !== 'signed') fail(`${at}.status 必须为 "signed"`);
        if ('stamped' in s && s.stamped !== true) fail(`${at}.stamped 必须为 true`);
        if ('stamp' in s && !(typeof s.stamp === 'string' && /^[0-9a-fA-F]{64}$/.test(s.stamp))) fail(`${at}.stamp 必须是 64 位 hex`);
        if ('timestamp' in s && !(isInt(s.timestamp) && s.timestamp > 0)) fail(`${at}.timestamp 必须是正整数`);
      });
    }

    // 4. summary 必须与 states 自洽
    if (!isObj(doc.summary)) {
      fail('summary 必须是对象');
    } else {
      for (const k of ['signed_count', 'total', 'all_stamped']) {
        if (!(k in doc.summary)) fail(`summary 缺少 ${k}`);
      }
      if (doc.summary.signed_count !== 7) fail('summary.signed_count 必须为 7');
      if (doc.summary.total !== 7) fail('summary.total 必须为 7');
      if (doc.summary.all_stamped !== true) fail('summary.all_stamped 必须为 true');
      if (Array.isArray(doc.states) && doc.states.length !== doc.summary.total) fail('summary.total 与 states.length 不一致');
    }

    // 5. provenance：confirm 状态只接受 pending / confirmed；未确认只能 dry-run
    if (!isObj(doc.provenance)) {
      fail('provenance 必须是对象');
    } else {
      for (const k of ['source_run_id', 'operator', 'captured_at', 'zcode_confirm']) {
        if (!(k in doc.provenance)) fail(`provenance 缺少 ${k}`);
      }
      if (typeof doc.provenance.source_run_id === 'string' && doc.provenance.source_run_id.length === 0) fail('provenance.source_run_id 不能为空');
      if (typeof doc.provenance.operator === 'string' && doc.provenance.operator.length === 0) fail('provenance.operator 不能为空');
      if ('captured_at' in doc.provenance && !isIso(doc.provenance.captured_at)) fail('provenance.captured_at 必须是 ISO 8601 date-time');
      if ('zcode_confirm' in doc.provenance && !['pending', 'confirmed'].includes(doc.provenance.zcode_confirm)) {
        fail(`provenance.zcode_confirm 只接受 pending/confirmed（实际 ${JSON.stringify(doc.provenance.zcode_confirm)}）`);
      }
    }

    // 6. sign4susps：可选；只校验类型，不解释、不硬编码任何默认值
    if ('sign4susps' in doc && !isObj(doc.sign4susps)) fail('sign4susps 若提供必须是对象');
  }
}

const valid = errors.length === 0;
const confirm = doc && isObj(doc.provenance) ? doc.provenance.zcode_confirm : undefined;
const usable = valid && confirm === 'confirmed';
const result = {
  file,
  codeset_source: codesetSource,
  valid,
  errors,
  zcode_confirm: confirm || null,
  usable_as_signing_basis: usable,
  mode: usable ? 'real-signing-basis' : 'dry-run-only',
  note: valid && !usable ? '未确认或结构不完整：只能进入 dry-run，不得作为真实签发依据。' : undefined,
};

if (JSON_OUT) {
  console.log(JSON.stringify(result, null, 2));
} else {
  console.log(`文件: ${file}`);
  console.log(`结构校验: ${valid ? 'PASS' : 'FAIL'}（${errors.length} 项错误）`);
  for (const e of errors) console.log('  - ' + e);
  console.log(`Zcode confirm: ${confirm || '未知'}`);
  console.log(`可作真实签发依据: ${usable ? 'YES' : 'NO'}  [${result.mode}]`);
  if (result.note) console.log(result.note);
}

if (reportPath) {
  // 红acted 验收报告：只含计数、状态名与来源元数据；不输出 stamp 明文或 sign4susps 取值。
  const report = {
    schema: 'sign-error-validation-report/v1',
    generated_at: new Date().toISOString(),
    input: {
      file,
      sha256: require('crypto').createHash('sha256').update(raw).digest('hex'),
    },
    valid,
    errors,
    codeset_source: codesetSource,
    zcode_confirm: confirm || null,
    usable_as_signing_basis: usable,
    mode: result.mode,
    source: doc && doc.source,
    source_generated_at: doc && doc.generated_at,
    provenance: doc && isObj(doc.provenance) ? {
      source_run_id: doc.provenance.source_run_id,
      operator: doc.provenance.operator,
      captured_at: doc.provenance.captured_at,
      zcode_confirm: doc.provenance.zcode_confirm,
    } : null,
    summary: doc && isObj(doc.summary) ? doc.summary : null,
    states: doc && Array.isArray(doc.states) ? doc.states.map(s => ({
      code: s && s.code,
      ordinal: s && s.ordinal,
      status: s && s.status,
      stamped: s && s.stamped,
      timestamp: s && s.timestamp,
    })) : null,
    sign4susps_present: !!(doc && 'sign4susps' in doc),
  };
  try {
    fs.writeFileSync(reportPath, JSON.stringify(report, null, 2) + '\n', 'utf8');
    if (!JSON_OUT) console.log(`红acted 报告已写入: ${reportPath}`);
  } catch (e) {
    console.error('报告写入失败: ' + e.message);
    process.exit(2);
  }
}

if (!valid) process.exit(1);
if (REQUIRE_CONFIRMED && !usable) {
  if (!JSON_OUT) console.log('--require-confirmed：未确认数据拒绝作为签发依据（fail-closed）。');
  process.exit(1);
}
process.exit(0);
