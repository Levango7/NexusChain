package org.nexus.controller;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫：core 未启用编译参数 {@code -parameters}（{@code application} 插件 + 自建 fatJar，
 * 非 Spring Boot Gradle 插件），Spring 6.1+ 反射取不到参数名 ⇒ 所有 {@code @PathVariable} /
 * {@code @RequestParam} 必须显式写名字，否则运行时 400
 * "Name for argument of type [java.lang.String] not specified ... '-parameters' flag"。
 *
 * <p>v11 冷加载实测（2027-01-01）：gateway 轮询
 * {@code GET /rpc/v1/transaction/{txHash}/status} 从 401 变成 400 即此因
 * （PaymentRpcController 三处 + ValidatorRpcController 一处未写显式名）。</p>
 */
class RpcControllerParameterNameTest {

    @Test
    void allRequestBindingAnnotationsDeclareExplicitNames() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));

        List<String> violations = new ArrayList<>();
        for (var bd : scanner.findCandidateComponents("org.nexus.controller")) {
            Class<?> cls = Class.forName(bd.getBeanClassName());
            for (Method m : cls.getDeclaredMethods()) {
                for (Parameter p : m.getParameters()) {
                    PathVariable pv = p.getAnnotation(PathVariable.class);
                    if (pv != null && pv.value().isEmpty() && pv.name().isEmpty() && !p.isNamePresent()) {
                        violations.add(cls.getSimpleName() + "#" + m.getName()
                                + " @PathVariable " + p.getType().getSimpleName());
                    }
                    RequestParam rp = p.getAnnotation(RequestParam.class);
                    if (rp != null && rp.value().isEmpty() && rp.name().isEmpty() && !p.isNamePresent()) {
                        violations.add(cls.getSimpleName() + "#" + m.getName()
                                + " @RequestParam " + p.getType().getSimpleName());
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "core 控制器存在未写显式参数名的 @PathVariable/@RequestParam"
                        + "（core 无 -parameters，Spring 6.1+ 运行时 400）：" + violations);
    }
}
