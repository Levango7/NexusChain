/*
 * Copyright (c) [2018]
 * This file is part of the java-nexuscore
 *
 * The java-nexuscore is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The java-nexuscore is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with the java-nexuscore. If not, see <http://www.gnu.org/licenses/>.
 */

package org.nexus.keystore.wallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.nexus.keystore.util.JsonUtils;

/**
 * 历史 keystore 文本的读取规范化。
 *
 * <p>本仓库落盘的 keystore 文件沿用历史格式：{@code crypto} 与
 * {@code crypto.cipherparams} 都是<b>字符串化的 JSON 文本</b>（见
 * {@link KeystoreAction#generateKeystore(String)} 的序列化注释）。而 Gson / Jackson
 * 在反序列化 {@link Keystore} 时要求同名字段是<b>嵌套对象</b>，于是
 * {@code KeystoreAction.generateKeystore} 写出的文件反而读不回来
 * （2026-12-17 全栈演练实证：{@code obtainPrikey} 恒返回空串，signing 报
 * 「no_signing_key」）。</p>
 *
 * <p>写侧保持历史字节不变（既有 keystore 文件兼容性优先），读侧统一先经本类
 * 规范化：把字符串化的 {@code crypto} / {@code cipherparams} 展开为嵌套对象，
 * 已是标准嵌套形状的输入原样返回（幂等）。</p>
 */
public final class KeystoreJson {

    private static final String FIELD_CRYPTO = "crypto";
    private static final String FIELD_CIPHERPARAMS = "cipherparams";

    private KeystoreJson() {
    }

    /**
     * 规范化 keystore JSON 文本。
     *
     * @param raw 原始 keystore 文本（可为 null）
     * @return 规范化后的文本；无法解析或无需改动时返回原文本（保持调用方原有的
     *         错误语义，不在此处吞掉解析失败）
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        JsonNode root = tryParse(raw);
        if (!(root instanceof ObjectNode)) {
            return raw;
        }
        ObjectNode ks = (ObjectNode) root;
        JsonNode crypto = ks.get(FIELD_CRYPTO);
        if (crypto == null || !crypto.isTextual()) {
            return raw;
        }
        JsonNode cryptoNode = tryParse(crypto.asText());
        if (!(cryptoNode instanceof ObjectNode)) {
            return raw;
        }
        ObjectNode cryptoObject = (ObjectNode) cryptoNode;
        JsonNode cipherparams = cryptoObject.get(FIELD_CIPHERPARAMS);
        if (cipherparams != null && cipherparams.isTextual()) {
            JsonNode cp = tryParse(cipherparams.asText());
            if (cp instanceof ObjectNode) {
                cryptoObject.set(FIELD_CIPHERPARAMS, cp);
            }
        }
        ks.set(FIELD_CRYPTO, cryptoObject);
        return ks.toString();
    }

    private static JsonNode tryParse(String text) {
        try {
            return JsonUtils.MAPPER.readTree(text);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}
