package org.nexus.walletsvc.ops;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.nexus.walletsvc.custody.CustodyLedgerService;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** GENESIS bootstrap CLI：双人确认、金额/证据必填、无 HTTP 端点。 */
@ExtendWith(MockitoExtension.class)
class CustodyBootstrapRunnerTest {

    @Mock
    private CustodyLedgerService ledgerService;

    @Mock
    private ApplicationContext applicationContext;

    @Test
    @DisplayName("完整参数：调用 GENESIS bootstrap")
    void runsBootstrapWithFullArguments() {
        CustodyBootstrapRunner runner = new CustodyBootstrapRunner(
                ledgerService, applicationContext,
                new MockEnvironment().withProperty("spring.main.web-application-type", "none"));

        runner.run(new DefaultApplicationArguments(
                "--nexus.custody.bootstrap.tier=HOT",
                "--nexus.custody.bootstrap.asset=NEX",
                "--nexus.custody.bootstrap.amount=100.5",
                "--nexus.custody.bootstrap.evidence=chain-snapshot:abc",
                "--nexus.custody.bootstrap.created-by=ops-a",
                "--nexus.custody.bootstrap.approved-by=ops-b",
                "--nexus.custody.bootstrap.confirm=true",
                "--nexus.custody.bootstrap.exit-after-run=false"));

        verify(ledgerService).bootstrap(
                eq("HOT"), eq("NEX"), eq(new BigDecimal("100.5")),
                eq("chain-snapshot:abc"), eq("ops-a"), eq("ops-b"));
    }

    @Test
    @DisplayName("非 web-application-type=none：拒绝执行，避免误杀 Web 实例")
    void rejectsWebDeployment() {
        CustodyBootstrapRunner runner = new CustodyBootstrapRunner(
                ledgerService, applicationContext, new MockEnvironment());

        assertThrows(IllegalStateException.class,
                () -> runner.run(new DefaultApplicationArguments(
                        "--nexus.custody.bootstrap.exit-after-run=false")));
        verifyNoInteractions(ledgerService);
    }

    @Test
    @DisplayName("缺少 confirm=true：拒绝执行")
    void rejectsWithoutConfirm() {
        CustodyBootstrapRunner runner = new CustodyBootstrapRunner(
                ledgerService, applicationContext,
                new MockEnvironment().withProperty("spring.main.web-application-type", "none"));

        assertThrows(IllegalStateException.class, () -> runner.run(new DefaultApplicationArguments(
                "--nexus.custody.bootstrap.tier=HOT",
                "--nexus.custody.bootstrap.asset=NEX",
                "--nexus.custody.bootstrap.amount=100",
                "--nexus.custody.bootstrap.evidence=snap",
                "--nexus.custody.bootstrap.created-by=ops-a",
                "--nexus.custody.bootstrap.approved-by=ops-b",
                "--nexus.custody.bootstrap.exit-after-run=false")));
    }
}