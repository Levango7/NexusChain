package org.nexus.gateway.openapi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAPI 静态索引（I-OPENAPI@1）。
 *
 * <p>不启动 Spring 上下文、不依赖 springdoc：直接反射扫描 {@code org.nexus.gateway} 下
 * 全部 {@code @Controller} / {@code @RestController}，按类级 + 方法级合并后的
 * {@code @RequestMapping} 拼接路径，生成 {@code docs/openapi-generated.yaml} 的最小索引。</p>
 *
 * <p>默认只断言两件事：索引路径数不低于 {@link #MIN_EXPECTED_PATHS}，且人工维护的设计侧
 * 契约 {@code docs/openapi-v2.yaml} 的 paths 全部出现在索引中（差集为空）。</p>
 *
 * <p>写文件仅在 {@code -Dopenapi.export=true} 或环境变量 {@code OPENAPI_EXPORT=true} 时发生
 * （Gradle 不会把手写 {@code -D} 转发进 test JVM，故环境变量作为兜底）。</p>
 */
@DisplayName("OpenAPI 静态索引（I-OPENAPI@1）")
class OpenApiStaticIndexTest {

    private static final String BASE_PACKAGE = "org.nexus.gateway";
    /** 实测唯一路径 291 条（2026-11-27）；取 280 为下限：仍能拦住整包漏扫，又不因少量端点下线就误红。 */
    private static final int MIN_EXPECTED_PATHS = 280;
    private static final String EXPORT_PROPERTY = "openapi.export";
    private static final String EXPORT_ENV = "OPENAPI_EXPORT";
    private static final Path GENERATED_DOC = Paths.get("docs", "openapi-generated.yaml");
    private static final Path MANUAL_CONTRACT = Paths.get("docs", "openapi-v2.yaml");
    private static final List<String> IGNORED_PREFIXES = List.of("/v3/api-docs", "/swagger-ui");
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{[^/}]+}");
    private static final Pattern BUILD_GRADLE_VERSION = Pattern.compile("(?m)^\\s*version\\s*=\\s*'([^']+)'");

    /** 生成文件头：说明产生方式与精度边界，避免被误当作完整 API 契约。 */
    private static final String HEADER = """
            # ===== 自动生成文件，请勿手工编辑 =====
            #
            # 生成方式：nexus-gateway 测试 OpenApiStaticIndexTest 静态提取控制器注解
            #   （ClassPathScanningCandidateComponentProvider + @RequestMapping 合并注解），
            #   不启动 Spring 上下文，不依赖 springdoc。重新生成：
            #     OPENAPI_EXPORT=true ./gradlew :nexus-gateway:test --tests "*OpenApiStaticIndexTest"
            #
            # 精度边界：仅路径索引（paths[path][httpMethod] -> operationId/tags），
            #   不含请求参数、requestBody、响应 schema、安全方案等细节。
            #   完整 schema 需先把 springdoc 升级到 Boot 4 兼容版本，再由运行时 /v3/api-docs 导出
            #   （当前 springdoc 2.6.0 与本项目 Spring Boot 4.0.8 不兼容，/v3/api-docs 返回 500）。
            #
            # 人工维护的设计侧契约见 docs/openapi-v2.yaml，本文件不回写该文件。
            #
            # 已知缺口：4 个 @Profile("sandbox") 控制器未被静态扫描命中——
            #   /api/v1/sandbox、/api/sandbox/health、/api/sandbox/config-check、
            #   /api/sandbox/callback-simulator。它们仅在 sandbox profile 下加载，
            #   生产契约不受影响；如需纳入，须先修扫描器对 @Profile 类的候选判定。
            #
            """;

    @Test
    @DisplayName("生成索引覆盖全部控制器映射且包含人工契约的全部路径")
    void generatedIndexCoversAllControllerMappings() throws Exception {
        Map<String, Map<String, Map<String, Object>>> index = extractIndex();
        assertTrue(index.size() >= MIN_EXPECTED_PATHS,
                "静态索引路径数不足：实际 " + index.size() + "，要求 >= " + MIN_EXPECTED_PATHS);

        Set<String> missingFromIndex = new TreeSet<>(manualContractPaths());
        missingFromIndex.removeAll(index.keySet());
        assertTrue(missingFromIndex.isEmpty(),
                () -> "docs/openapi-v2.yaml 中以下路径未出现在静态索引中：\n" + joinLines(missingFromIndex));

        if (exportEnabled()) {
            writeGeneratedDoc(index);
            System.out.printf("OpenAPI 静态索引已生成：paths=%d，文件=%s%n", index.size(), GENERATED_DOC);
        }
    }

    private static Map<String, Map<String, Map<String, Object>>> extractIndex() {
        Map<String, Map<String, Map<String, Object>>> index = new TreeMap<>();
        for (BeanDefinition candidate : scanner().findCandidateComponents(BASE_PACKAGE)) {
            Class<?> controller = loadClass(candidate.getBeanClassName());
            if (controller == null || !isProductionController(controller)) {
                continue;
            }
            String tag = controller.getSimpleName();
            List<String> basePaths = pathsOf(
                    AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class));
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                Set<String> httpMethods = httpMethods(mapping);
                if (httpMethods.isEmpty()) {
                    // 未限定 HTTP 方法的 @RequestMapping 无法落成合法 OpenAPI operation，跳过。
                    continue;
                }
                Map<String, Object> operation = new LinkedHashMap<>();
                operation.put("operationId", tag + "." + method.getName());
                operation.put("tags", List.of(tag));
                for (String basePath : basePaths) {
                    for (String path : pathsOf(mapping)) {
                        String normalized = normalize(basePath + path);
                        if (isIgnored(normalized)) {
                            continue;
                        }
                        Map<String, Map<String, Object>> operations =
                                index.computeIfAbsent(normalized, key -> new TreeMap<>());
                        for (String httpMethod : httpMethods) {
                            operations.put(httpMethod.toLowerCase(Locale.ROOT), operation);
                        }
                    }
                }
            }
        }
        return index;
    }

    /** 只纳入主源码集的类：排除 {@code classes/java/test} 输出与嵌套测试类。 */
    private static boolean isProductionController(Class<?> controller) {
        if (controller.getName().contains("$")) {
            return false;
        }
        var codeSource = controller.getProtectionDomain().getCodeSource();
        if (codeSource == null) {
            return true;
        }
        String location = codeSource.getLocation().getPath().replace('\\', '/');
        return !location.contains("/classes/java/test");
    }

    private static ClassPathScanningCandidateComponentProvider scanner() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        // @RestController 的元注解是 @Controller，单个过滤器即可覆盖两者。
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class, true, true));
        return scanner;
    }

    private static List<String> pathsOf(RequestMapping mapping) {
        if (mapping == null) {
            return List.of("");
        }
        String[] values = mapping.path();
        List<String> paths = new ArrayList<>(values.length);
        for (String value : values) {
            paths.add(value == null || value.isEmpty() ? "" : value);
        }
        return paths.isEmpty() ? List.of("") : paths;
    }

    private static Set<String> httpMethods(RequestMapping mapping) {
        Set<String> methods = new TreeSet<>();
        for (RequestMethod requestMethod : mapping.method()) {
            methods.add(requestMethod.name());
        }
        return methods;
    }

    /** {@code {id}} / {@code {paymentId}} 等路径变量统一为 {@code {p}}，并规整斜杠。 */
    private static String normalize(String path) {
        String normalized = PATH_VARIABLE.matcher(path).replaceAll("{p}");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return normalized.replaceAll("/{2,}", "/");
    }

    private static boolean isIgnored(String path) {
        for (String prefix : IGNORED_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> manualContractPaths() throws Exception {
        Path contract = projectRoot().resolve(MANUAL_CONTRACT);
        if (!Files.exists(contract)) {
            return Set.of();
        }
        Map<String, Object> doc = new Yaml().load(Files.readString(contract, StandardCharsets.UTF_8));
        Object paths = doc == null ? null : doc.get("paths");
        Set<String> result = new TreeSet<>();
        if (paths instanceof Map<?, ?> pathMap) {
            for (Object key : pathMap.keySet()) {
                String path = normalize(String.valueOf(key));
                if (!isIgnored(path)) {
                    result.add(path);
                }
            }
        }
        return result;
    }

    private static void writeGeneratedDoc(Map<String, Map<String, Map<String, Object>>> index) throws Exception {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("openapi", "3.1.0");
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("title", "NexusChain Gateway API (generated index)");
        info.put("version", projectVersion());
        doc.put("info", info);
        doc.put("x-generated-by", "static-annotation-extraction");
        doc.put("paths", index);

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setIndent(2);
        String body = new Yaml(options).dump(doc).replace("\r\n", "\n");
        Files.writeString(projectRoot().resolve(GENERATED_DOC), HEADER + body, StandardCharsets.UTF_8);
    }

    /**
     * 项目版本号：优先 {@code gradle.properties} 的 {@code version}，缺失时回退根
     * {@code build.gradle} 的单点版本声明（根项目 version 是唯一真源，gradle.properties 目前没有 version 键）。
     */
    private static String projectVersion() throws Exception {
        Path root = projectRoot();
        Path gradleProperties = root.resolve("gradle.properties");
        if (Files.exists(gradleProperties)) {
            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(gradleProperties)) {
                properties.load(in);
            }
            String version = properties.getProperty("version");
            if (version != null && !version.isBlank()) {
                return version;
            }
        }
        Matcher matcher = BUILD_GRADLE_VERSION.matcher(Files.readString(root.resolve("build.gradle"), StandardCharsets.UTF_8));
        return matcher.find() ? matcher.group(1) : "0.0.0";
    }

    private static boolean exportEnabled() {
        return Boolean.getBoolean(EXPORT_PROPERTY) || "true".equalsIgnoreCase(System.getenv(EXPORT_ENV));
    }

    /** 从 test 工作目录（模块目录）向上定位仓库根，兼容从模块或从根目录触发构建。 */
    private static Path projectRoot() {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 4 && current != null; depth++) {
            if (Files.isDirectory(current.resolve("docs")) && Files.exists(current.resolve("gradle.properties"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法从 " + System.getProperty("user.dir") + " 定位仓库根目录");
    }

    private static Class<?> loadClass(String className) {
        try {
            return Class.forName(className, false, OpenApiStaticIndexTest.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }

    private static String joinLines(Set<String> paths) {
        StringBuilder message = new StringBuilder();
        int shown = 0;
        for (String path : paths) {
            if (shown++ >= 50) {
                message.append("...（共 ").append(paths.size()).append(" 条）\n");
                break;
            }
            message.append("  - ").append(path).append('\n');
        }
        return message.toString();
    }
}