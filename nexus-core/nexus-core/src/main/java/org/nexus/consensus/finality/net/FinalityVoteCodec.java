package org.nexus.consensus.finality.net;

import org.nexus.consensus.finality.Vote;

import java.nio.charset.StandardCharsets;

/**
 * 最终性投票网络载荷编解码器（ADR-030 M_net 阶段冻结消息格式）。
 *
 * <p>投票消息体统一为 JSON，进入 P2P 前的封装规则：</p>
 * <ul>
 *   <li>载荷前缀 Byte 标记 {@link #MAGIC}（0x5A，占位），后续 protoc 生成后可去除</li>
 *   <li>载荷格式： {@code {"epoch":1,"checkpoint":"hex","validator":"addr",
 *       "sig":"hex","pub":"hex"}}</li>
 *   <li>字节序：signed big-endian（与区块链其余模块统一）</li>
 * </ul>
 *
 * <p>P0-1 审计修复：新增 {@code pub} 字段承载投票者 Ed25519 公钥。接收方依赖该
 * 公钥做逐一验签（SignatureAggregator）与注册表绑定校验（FinalityGadget）；
 * 旧格式（无 pub）解码后公钥为 null，会被 fail-closed 拒绝计票——生产网络
 * 全网升级后旧格式自然消失。</p>
 *
 * <p>未来当 {@code protoc} 工具链可用后，将替换为 proto 文件
 * {@code message FinalityVote} + {@code Code.FINALITY_VOTE = 15} 生成类，
 * 本编解码器保留为回归基线。</p>
 */
public final class FinalityVoteCodec {

    public static final byte MAGIC = 0x5A;

    /**
     * 单张投票编码后的最大字节数（PLAN-067）。
     *
     * <p>正常字段上限：epoch ≤ 20、checkpoint hex 64、validator ≤ 128、
     * sig hex 128、pub hex 64，加 JSON 键名/引号/逗号约 100 ⇒ 正常票远小于
     * 600 字节。取 2048 留 3 倍余量；超过上限的帧在解析前直接丢弃，避免为
     * P2P 允许的近 4MB 攻击帧分配 String/字节数组。</p>
     */
    public static final int MAX_ENCODED_VOTE_BYTES = 2048;

    private FinalityVoteCodec() {}

    public static byte[] encode(Vote vote) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"epoch\":").append(vote.getEpoch());
        sb.append(",\"checkpoint\":\"").append(toHex(vote.getCheckpointHash())).append('"');
        sb.append(",\"validator\":\"").append(escape(vote.getValidatorAddress())).append('"');
        sb.append(",\"sig\":\"").append(toHex(vote.getSignature())).append('"');
        if (vote.getPublicKeyBytes() != null && vote.getPublicKeyBytes().length > 0) {
            sb.append(",\"pub\":\"").append(toHex(vote.getPublicKeyBytes())).append('"');
        }
        sb.append('}');
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[1 + body.length];
        out[0] = MAGIC;
        System.arraycopy(body, 0, out, 1, body.length);
        return out;
    }

    public static Vote decode(byte[] raw) {
        if (raw == null || raw.length < 2
                || raw.length > MAX_ENCODED_VOTE_BYTES
                || raw[0] != MAGIC) {
            return null;
        }
        String json = new String(raw, 1, raw.length - 1, StandardCharsets.UTF_8);
        long epoch = parseLong(json, "\"epoch\":");
        String checkpointHex = parseStr(json, "\"checkpoint\":\"");
        String validator = parseStr(json, "\"validator\":\"");
        String sigHex = parseStr(json, "\"sig\":\"");
        // P0-1 审计修复：解析投票者公钥（旧格式缺失时为 null → 接收方 fail-closed 拒绝）
        String pubHex = parseStr(json, "\"pub\":\"");
        byte[] pubKey = pubHex.isEmpty() ? null : fromHex(pubHex);
        return new Vote(epoch, fromHex(checkpointHex), validator, fromHex(sigHex), pubKey);
    }

    private static long parseLong(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return 0;
        int start = idx + key.length();
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == '-')) end++;
        return Long.parseLong(json.substring(start, end));
    }

    private static String parseStr(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return "";
        int start = idx + key.length();
        int end = json.indexOf('"', start);
        return end < 0 ? "" : json.substring(start, end);
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String toHex(byte[] bytes) {
        if (bytes == null) return "";
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(Character.forDigit((b >> 4) & 0xF, 16))
                               .append(Character.forDigit(b & 0xF, 16));
        return sb.toString();
    }

    private static byte[] fromHex(String hex) {
        if (hex == null || hex.isEmpty()) return new byte[0];
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(hex.charAt(i * 2), 16) << 4)
                    | Character.digit(hex.charAt(i * 2 + 1), 16));
        }
        return out;
    }
}
