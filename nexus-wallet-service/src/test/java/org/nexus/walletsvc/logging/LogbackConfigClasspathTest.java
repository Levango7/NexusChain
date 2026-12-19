package org.nexus.walletsvc.logging;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * logback 配置与本模块运行时 classpath 的一致性守卫。
 *
 * <p>背景（2026-12-18 prod 启动阻断项）：{@code logback-spring.xml} 的
 * {@code <springProfile name="prod">} 分支里 JSON_FILE appender 用
 * {@code net.logstash.logback.encoder.LogstashEncoder}，但本模块 build.gradle
 * 未声明 logstash-logback-encoder ⇒ 以 prod profile 启动时 logback 初始化直接
 * {@code ClassNotFoundException}，应用在 Spring 上下文创建前就退出
 * （dev/sandbox 走 CONSOLE 分支永远察觉不到）。nexus-bridge 此前踩过同型缺陷（L3 #21）。</p>
 *
 * <p>本测试把「配置里写到的每个 class 都能在本模块 classpath 加载」变成断言：
 * 依赖被移除或配置新增了未引入的实现类，都会在单测阶段失败，而不是等到生产容器
 * crash-loop。</p>
 */
class LogbackConfigClasspathTest {

    @Test
    void allClassesReferencedByLogbackConfigAreLoadable() throws Exception {
        final String resource = "logback-spring.xml";
        try (InputStream in = this.getClass().getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, resource + " 不在 classpath 中");

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder().parse(in);

            List<String> missing = new ArrayList<>();
            NodeList all = doc.getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) {
                Element el = (Element) all.item(i);
                String className = el.getAttribute("class");
                if (className == null || className.isBlank()) {
                    continue;
                }
                try {
                    Class.forName(className);
                } catch (ClassNotFoundException e) {
                    missing.add(el.getTagName() + " class=\"" + className + "\"");
                }
            }

            assertTrue(missing.isEmpty(),
                    "logback-spring.xml 引用了本模块 classpath 中不存在的类（prod 档将启动失败）：" + missing);
        }
    }
}
