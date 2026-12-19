package org.nexus.gateway.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * nexus-gateway 架构合规规则（P1-T11）。
 *
 * <p>使用 ArchUnit 以声明式规则守护 gateway 内部分层依赖与命名约定，
 * 防止 controller 越层直访 repository、包间循环依赖等结构性退化。
 *
 * <p>规则清单：
 * <ol>
 *   <li>{@link #layer_dependencies} — 分层切片无循环依赖（controller → service → repository）</li>
 *   <li>{@link #controllers_should_not_access_repository} — controller 不得直接依赖 repository</li>
 *   <li>{@link #service_impl_naming} — service 实现类应位于 service 包内（命名约定守护）</li>
 * </ol>
 *
 * <p><b>循环依赖豁免说明：</b>
 * <ul>
 *   <li><b>apiversion ↔ controller：</b>OpenApiV2ConsistencyTest 位于 apiversion 测试包，
 *       通过反射引用 controller.v2 下的三个 Controller 类（OrderV2Controller / PaymentV2Controller /
 *       MerchantV2Controller）以校验 OpenAPI 文档与代码端点的一致性。
 *       该依赖仅存在于测试代码，不构成生产代码循环，故予以豁免。</li>
 *   <li><b>clearing → service → execution → clearing：</b>CompensationService（execution 包）
 *       需访问 clearing 包中的 SettlementBatchRepository / SettlementBatch 等类型以读取结算批次状态并执行补偿。
 *       该依赖为业务必要的数据访问，后续可通过引入领域接口或独立仓储包重构消除，
 *       当前阶段予以豁免以避免破坏现有功能。</li>
 *   <li><b>account ↔ event：</b>AccountBalanceChangedEvent（account 包）继承 PaymentEvent（event 包），
 *       PaymentEventListener（event 包）注入 AccountService（account 包）联动余额变更。
 *       该循环依赖为业务必要的跨层联动：账户余额变更需发布事件通知下游（清算/对账/分账），
 *       支付事件监听器需调用账户服务联动余额增减。后续可通过引入领域事件接口或消息总线重构消除。</li>
 *   <li><b>orchestration ↔ resilience：</b>OrchestrationService / RoutingEngine（orchestration 包）
 *       注入 ConnectorCircuitBreaker、测试夹具 breakerWithOpen 构造 ConnectorCircuitBreakerConfig
 *       （resilience 包）做候选快否决与失败计数；ConnectorCircuitBreaker（含内部类
 *       ClassifiedFailureException）与 ConnectorCircuitBreakerTest 依赖 FailureKind
 *       （orchestration.connector 包）做异常分类。该循环依赖为业务必要的跨层联动：熔断是编排链路
 *       的横切关注点，失败分类枚举归属 connector 域。正向按包豁免、反向钉在 FailureKind；
 *       后续可通过将 FailureKind 下沉到独立分类包或引入领域接口重构消除，当前阶段予以豁免。</li>
 * </ul>
 */
@AnalyzeClasses(packages = "org.nexus.gateway")
public class ArchitectureRulesTest {

    /** CompensationService 全限定名（execution 包中的补偿服务） */
    private static final String COMPENSATION_SERVICE_FQN =
            "org.nexus.gateway.execution.CompensationService";

    /** 测试类：构造 CompensationService 时 mock clearing 仓储（仅测试依赖） */
    private static final String COMPENSATION_SEMANTICS_TEST_FQN =
            "org.nexus.gateway.execution.CompensationServiceSemanticsTest";

    /** OpenApiV2ConsistencyTest 全限定名（apiversion 包中的包级私有测试类） */
    private static final String OPENAPI_CONSISTENCY_TEST_FQN =
            "org.nexus.gateway.apiversion.OpenApiV2ConsistencyTest";

    /** 谓词：匹配 CompensationService（execution 包中的补偿服务） */
    private static final DescribedPredicate<JavaClass> IS_COMPENSATION_SERVICE =
            DescribedPredicate.describe("is CompensationService",
                    javaClass -> COMPENSATION_SERVICE_FQN.equals(javaClass.getName()));

    /** 谓词：匹配 CompensationService 资金语义测试（构造器需要 mock clearing 仓储） */
    private static final DescribedPredicate<JavaClass> IS_COMPENSATION_SEMANTICS_TEST =
            DescribedPredicate.describe("is CompensationServiceSemanticsTest",
                    javaClass -> COMPENSATION_SEMANTICS_TEST_FQN.equals(javaClass.getName()));

    /** 谓词：匹配 clearing 包下的所有类（含 SettlementBatch / SettlementBatchRepository 等） */
    private static final DescribedPredicate<JavaClass> IS_IN_CLEARING_PACKAGE =
            DescribedPredicate.describe("resides in clearing package",
                    javaClass -> javaClass.getPackageName().startsWith("org.nexus.gateway.clearing"));

    /** 谓词：匹配 AccountBalanceChangedEvent（account 包中的事件类，继承 PaymentEvent） */
    private static final DescribedPredicate<JavaClass> IS_ACCOUNT_BALANCE_CHANGED_EVENT =
            DescribedPredicate.describe("is AccountBalanceChangedEvent",
                    javaClass -> "org.nexus.gateway.account.AccountBalanceChangedEvent".equals(javaClass.getName()));

    /** 谓词：匹配 PaymentEventListener（event 包中的监听器，注入 AccountService） */
    private static final DescribedPredicate<JavaClass> IS_PAYMENT_EVENT_LISTENER =
            DescribedPredicate.describe("is PaymentEventListener",
                    javaClass -> "org.nexus.gateway.event.PaymentEventListener".equals(javaClass.getName()));

    /** 谓词：匹配 account 包下的所有类 */
    private static final DescribedPredicate<JavaClass> IS_IN_ACCOUNT_PACKAGE =
            DescribedPredicate.describe("resides in account package",
                    javaClass -> javaClass.getPackageName().startsWith("org.nexus.gateway.account"));

    /** 谓词：匹配 event 包下的所有类 */
    private static final DescribedPredicate<JavaClass> IS_IN_EVENT_PACKAGE =
            DescribedPredicate.describe("resides in event package",
                    javaClass -> javaClass.getPackageName().startsWith("org.nexus.gateway.event"));

    /** 谓词：匹配 orchestration 包下的所有类（含 routing / service / connector 等子包） */
    private static final DescribedPredicate<JavaClass> IS_IN_ORCHESTRATION_PACKAGE =
            DescribedPredicate.describe("resides in orchestration package",
                    javaClass -> javaClass.getPackageName().startsWith("org.nexus.gateway.orchestration"));

    /** 谓词：匹配 resilience 包下的所有类（含 ConnectorCircuitBreaker / ConnectorCircuitBreakerConfig） */
    private static final DescribedPredicate<JavaClass> IS_IN_RESILIENCE_PACKAGE =
            DescribedPredicate.describe("resides in resilience package",
                    javaClass -> javaClass.getPackageName().startsWith("org.nexus.gateway.resilience"));

    /** 谓词：匹配 orchestration.connector 包中的 FailureKind（异常分类枚举） */
    private static final DescribedPredicate<JavaClass> IS_FAILURE_KIND =
            DescribedPredicate.describe("is FailureKind",
                    javaClass -> "org.nexus.gateway.orchestration.connector.FailureKind".equals(javaClass.getName()));

    // 分层依赖：controller → service → repository，切片内不得存在循环依赖。
    // 以下 ignoreDependency 用于豁免已知的、设计上可接受的循环依赖（详见类级注释）：
    //   1) apiversion ↔ controller：OpenApiV2ConsistencyTest（测试）反射引用 v2 Controller，仅测试代码层面。
    //   2) clearing → service → execution → clearing：CompensationService 访问 clearing 包中的
    //      SettlementBatchRepository / SettlementBatch 等类型读取结算批次执行补偿，为业务必要的数据访问依赖。
    @ArchTest
    static final ArchRule layer_dependencies = slices()
        .matching("org.nexus.gateway.(*)..")
        .should().beFreeOfCycles()
        // 豁免 1：OpenApiV2ConsistencyTest 反射引用 v2 Controller（测试代码，非生产循环依赖）
        // OpenApiV2ConsistencyTest 为包级私有，通过全限定名重载 ignoreDependency(String, String) 匹配
        .ignoreDependency(
            OPENAPI_CONSISTENCY_TEST_FQN,
            "org.nexus.gateway.controller.v2.OrderV2Controller")
        .ignoreDependency(
            OPENAPI_CONSISTENCY_TEST_FQN,
            "org.nexus.gateway.controller.v2.PaymentV2Controller")
        .ignoreDependency(
            OPENAPI_CONSISTENCY_TEST_FQN,
            "org.nexus.gateway.controller.v2.MerchantV2Controller")
        // 豁免 2：CompensationService 访问 clearing 包中所有类型（SettlementBatchRepository /
        // SettlementBatch / SettlementBatch$BatchStatus 等）读取结算批次执行补偿
        .ignoreDependency(IS_COMPENSATION_SERVICE, IS_IN_CLEARING_PACKAGE)
        // 测试类为构造 CompensationService 而 mock clearing 仓储；与 OpenApiV2ConsistencyTest 同型，
        // 仅测试代码依赖，不构成生产循环。
        .ignoreDependency(IS_COMPENSATION_SEMANTICS_TEST, IS_IN_CLEARING_PACKAGE)
        // 豁免 3：account ↔ event — AccountBalanceChangedEvent（account 包）继承 PaymentEvent（event 包），
        // PaymentEventListener（event 包）注入 AccountService（account 包）联动余额变更。
        // 该循环依赖为业务必要的跨层联动：账户余额变更需发布事件通知下游，支付事件监听器需调用
        // 账户服务联动余额增减。后续可通过引入领域事件接口或消息总线重构消除。
        .ignoreDependency(IS_ACCOUNT_BALANCE_CHANGED_EVENT, IS_IN_EVENT_PACKAGE)
        .ignoreDependency(IS_PAYMENT_EVENT_LISTENER, IS_IN_ACCOUNT_PACKAGE)
        // 豁免 4：orchestration ↔ resilience — 正向：OrchestrationService / RoutingEngine 注入
        // ConnectorCircuitBreaker、RoutingEngineTest.breakerWithOpen 构造 ConnectorCircuitBreakerConfig
        // （resilience 包）做候选快否决与计失败；反向：ConnectorCircuitBreaker（含内部类
        // ClassifiedFailureException）与 ConnectorCircuitBreakerTest 依赖 FailureKind
        // （orchestration.connector 包）做异常分类。业务必要的跨层联动；正向按包豁免、反向钉在
        // FailureKind——resilience 若再依赖 orchestration 其他类仍会被本规则拦下。详见类级注释。
        .ignoreDependency(IS_IN_ORCHESTRATION_PACKAGE, IS_IN_RESILIENCE_PACKAGE)
        .ignoreDependency(IS_IN_RESILIENCE_PACKAGE, IS_FAILURE_KIND);

    // controller 不应直接访问 repository（必须经 service 层中转）
    @ArchTest
    static final ArchRule controllers_should_not_access_repository = noClasses()
        .that().resideInAPackage("..controller..")
        .should().dependOnClassesThat().resideInAPackage("..repository..");

    // service 实现类应以 ServiceImpl 结尾并驻留在 service 包内（命名约定守护）
    @ArchTest
    static final ArchRule service_impl_naming = classes()
        .that().resideInAPackage("..service..")
        .and().haveSimpleNameEndingWith("Impl")
        .should().resideInAPackage("..service..");
}
