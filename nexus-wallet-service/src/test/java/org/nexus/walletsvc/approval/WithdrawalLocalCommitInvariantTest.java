package org.nexus.walletsvc.approval;

import org.apache.seata.core.context.RootContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 设计不变量：提现执行链必须是<b>本地三阶段状态机</b>。
 *
 * <p>理由（2026-12-06）：阶段2 在专用线程池执行，Seata XID 不会传播，
 * signing-service 从未真正加入全局事务；全局事务实际上只包住钱包本地分支，
 * 却在方法抛异常/TC 提交失败/超时时回滚阶段3——可能撤销一笔已广播出款的
 * EXECUTED 记录与 ledger 扣账。恢复语义由执行 marker +
 * {@link WithdrawalExecutionRecoveryService} 承担。</p>
 *
 * <p>本测试是防回归护栏：若有人为了“原子性”把注解加回来、或在事务内调用
 * 执行入口，必须先推翻上述设计决策并更新 docs/money-outlet-boundary.md。</p>
 */
class WithdrawalLocalCommitInvariantTest {

    private static final String GLOBAL_TRANSACTIONAL =
            "io.seata.spring.annotation.GlobalTransactional";

    @Test
    @DisplayName("executeApprovedWithdrawal 及其类/接口不得标注 @GlobalTransactional")
    void executeApprovedWithdrawalMustNotBeGloballyTransactional() throws Exception {
        Method method = DefaultWithdrawalApprovalService.class
                .getMethod("executeApprovedWithdrawal", String.class);
        assertNoGlobalTransactional(method, "method");
        assertNoGlobalTransactional(DefaultWithdrawalApprovalService.class, "class");
        for (Class<?> iface : DefaultWithdrawalApprovalService.class.getInterfaces()) {
            assertNoGlobalTransactional(iface, "interface " + iface.getSimpleName());
            try {
                assertNoGlobalTransactional(
                        iface.getMethod("executeApprovedWithdrawal", String.class),
                        "interface method " + iface.getSimpleName() + ".executeApprovedWithdrawal");
            } catch (NoSuchMethodException ignored) {
                // 接口未声明该方法时无需检查
            }
        }
    }

    @Test
    @DisplayName("存在活动本地事务时执行入口必须 fail-closed 拒绝")
    void executeApprovedWithdrawalRejectsActiveLocalTransaction() {
        DefaultWithdrawalApprovalService service = newService();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class,
                    () -> service.executeApprovedWithdrawal("WD-invariant-tx"));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("存在入站 Seata XID 时执行入口必须 fail-closed 拒绝")
    void executeApprovedWithdrawalRejectsInboundSeataXid() {
        DefaultWithdrawalApprovalService service = newService();
        RootContext.bind("invariant-test-xid");
        try {
            assertThrows(IllegalStateException.class,
                    () -> service.executeApprovedWithdrawal("WD-invariant-xid"));
        } finally {
            RootContext.unbind();
        }
    }

    /** 守卫在入口前执行；依赖传 null 即可，不会走到仓储/signing 调用。 */
    private static DefaultWithdrawalApprovalService newService() {
        return new DefaultWithdrawalApprovalService(null, null, "", null, null, null);
    }

    private static void assertNoGlobalTransactional(AnnotatedElement element, String where) {
        boolean found = java.util.Arrays.stream(element.getAnnotations())
                .anyMatch(annotation -> GLOBAL_TRANSACTIONAL
                        .equals(annotation.annotationType().getName()));
        assertFalse(found,
                where + " must not be @GlobalTransactional: a global rollback can undo the"
                        + " committed EXECUTED record after the transaction was broadcast on chain");
    }
}
