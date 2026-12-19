#!/usr/bin/env node
/**
 * 生成托管钱包审批所需的 BFF 凭证，打印可直接粘贴到 `.env` 的片段。
 *
 * 用法（在 nexus-explorer/backend 下）：
 *   node scripts/init-wallet-credentials.mjs
 *   JWT_SECRET=<现有密钥> node scripts/init-wallet-credentials.mjs
 *
 * 说明：
 * - `WALLET_JWT_SECRET` 不单独生成，直接复用部署里已有的 `JWT_SECRET`
 *   （gateway/signing/wallet 共用同一把，见 .env.prod.example 与 docker-compose.prod.yml）。
 * - `WALLET_SERVICE_JWT` 是 BFF 调只读端点用的服务身份 JWT（roles=OPERATOR，24h）。
 * - `WALLET_OPERATOR_TOKEN` 是值班审批人在受控终端输入的引导令牌，泄露后请重新生成本脚本输出并轮换。
 */
import { createHmac, randomBytes } from "node:crypto";

const providedSecret = process.env.JWT_SECRET ?? "";
const secret = providedSecret || randomBytes(36).toString("base64url");
const operatorToken = process.env.WALLET_OPERATOR_TOKEN || randomBytes(32).toString("base64url");

const encode = (value) => Buffer.from(JSON.stringify(value)).toString("base64url");
const now = Math.floor(Date.now() / 1000);
const header = encode({ alg: "HS256", typ: "JWT" });
const payload = encode({
  sub: "nexus-explorer-bff",
  roles: "OPERATOR",
  iat: now,
  exp: now + 24 * 60 * 60,
});
const signature = createHmac("sha256", secret)
  .update(`${header}.${payload}`)
  .digest("base64url");
const serviceJwt = `${header}.${payload}.${signature}`;

console.log(`# 生成时间 ${new Date().toISOString()}`);
if (!providedSecret) {
  console.log("# 未检测到 JWT_SECRET：已生成新值。请写入 .env，并与 gateway/signing/wallet 保持一致。");
}
console.log("");
console.log(`JWT_SECRET=${secret}`);
console.log(`WALLET_OPERATOR_TOKEN=${operatorToken}`);
console.log(`WALLET_SERVICE_JWT=${serviceJwt}`);
console.log("");
console.log("# WALLET_SERVICE_JWT 24 小时后过期：到期前用同一个 JWT_SECRET 重新执行本脚本即可。");
