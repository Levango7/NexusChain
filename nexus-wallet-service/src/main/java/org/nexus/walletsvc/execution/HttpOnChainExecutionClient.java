package org.nexus.walletsvc.execution;

import org.nexus.sdk.wallet.WalletTransactionRequest;
import org.nexus.sdk.wallet.WalletTransactionResult;
import org.nexus.walletsvc.config.JwtTokenProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.UUID;

/**
 * {@link OnChainExecutionClient} 的 HTTP 实现，通过 REST 调用 gateway
 * 的 {@code /api/v1/execution} 端点。
 * <p>
 * 生产（non-sandbox）下 gateway 超时/5xx 可能发生在签名广播之后，因此返回
 * {@code EXECUTED_UNVERIFIED}（结果不可核对，禁止自动重试），绝不返回
 * “确定失败”让托管账本回滚后重试。只有显式 {@code nexus.wallet.execution.sandbox=true}
 * 才产生 SIMULATED 结果；gateway 返回 simulated=true 时生产侧拒绝接受。
 * </p>
 *
 * <p>配置项：</p>
 * <ul>
 *   <li>{@code nexus.gateway.base-url}：gateway 基础 URL，默认 {@code http://localhost:8080}</li>
 *   <li>{@code nexus.wallet.execution.sandbox}：是否强制 sandbox 模式，默认 false</li>
 * </ul>
 *
 * <p>迁移历史：原位于 {@code org.nexus.wallet.wallet.execution.HttpOnChainExecutionClient}
 * （nexus-exchange-wallet），在 Phase 2 微服务化中迁移至 nexus-wallet-service
 * （新包 {@code org.nexus.walletsvc.execution}）。</p>
 */
@Component
public class HttpOnChainExecutionClient implements OnChainExecutionClient {

    private static final Logger log = LoggerFactory.getLogger(HttpOnChainExecutionClient.class);

    /** 模拟交易哈希前缀 */
    public static final String SIMULATED_PREFIX = "SIMULATED-";

    private final RestTemplate restTemplate;
    private final String gatewayBaseUrl;
    private final boolean sandboxMode;
    /** 服务间 JWT：gateway 的 /api/v1/execution/** 只接受 ROLE_SERVICE / ROLE_ADMIN。 */
    private final JwtTokenProvider jwtTokenProvider;

    public HttpOnChainExecutionClient(
            @Value("${nexus.gateway.base-url:http://localhost:8080}") String gatewayBaseUrl,
            @Value("${nexus.wallet.execution.sandbox:false}") boolean sandboxMode,
            JwtTokenProvider jwtTokenProvider) {
        // 健壮性修复（质量审查 Top4，2026-09-10）：裸 new RestTemplate() 无任何
        // connect/read 超时（默认无限等待）——gateway 无响应时提现执行线程
        // 永久挂起。设 connect 5s / read 30s：链上执行允许慢，但绝不无限等。
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(30_000);
        this.restTemplate = new RestTemplate(factory);
        this.gatewayBaseUrl = gatewayBaseUrl;
        this.sandboxMode = sandboxMode;
        this.jwtTokenProvider = jwtTokenProvider;
    }

    @Override
    public WalletTransactionResult execute(WalletTransactionRequest request) {
        if (sandboxMode) {
            return sandboxResult(request);
        }
        try {
            String url = gatewayBaseUrl + "/api/v1/execution/execute";
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            applyServiceAuthorization(headers);
            HttpEntity<WalletTransactionRequest> entity = new HttpEntity<>(request, headers);

            ResponseEntity<WalletTransactionResult> resp =
                    restTemplate.postForEntity(url, entity, WalletTransactionResult.class);
            if (resp.getBody() != null) {
                WalletTransactionResult body = resp.getBody();
                if (body.isSimulated()
                        || (body.getTxHash() != null && body.getTxHash().startsWith(SIMULATED_PREFIX))) {
                    // 生产 wallet 绝不吃 gateway 的模拟成功：那代表链上没有任何资金移动。
                    log.error("Fail-closed: gateway returned simulated execution in non-sandbox wallet: "
                            + "type={}, requestId={}", request.getType(), request.getRequestId());
                    return failure("gateway returned simulated result; refusing to treat as success");
                }
                if (body.getStatus() == WalletTransactionResult.Status.FAILED
                        && !body.isConfirmedNotExecuted()) {
                    // gateway 的 FAILED 但没有“确定未动账”声明：结果未知，不得让 custody 回滚。
                    log.error("Gateway returned non-final FAILED; treating as undetermined: "
                            + "type={}, requestId={}, error={}",
                            request.getType(), request.getRequestId(), body.getError());
                    return undetermined(body.getError() == null
                            ? "gateway returned unconfirmed failure" : body.getError());
                }
                log.info("execute via gateway: type={}, requestId={}, result={}",
                        request.getType(), request.getRequestId(), body.getStatus());
                return body;
            }
            return undetermined("gateway returned empty body");
        } catch (Exception e) {
            // 超时/连接重置/5xx 可能发生在 gateway 已签名广播之后，不能当“确定失败”
            // 让 custody 回滚账本并重试；统一返回“结果不可核对”，交人工核对。
            if (sandboxMode) {
                log.warn("sandbox mode: gateway call failed, returning sandbox result: {}", e.getMessage());
                return sandboxResult(request);
            }
            log.error("execute via gateway failed (non-sandbox, outcome unknown): type={}, requestId={}, error={}",
                    request != null ? request.getType() : null,
                    request != null ? request.getRequestId() : null,
                    e.getMessage());
            return undetermined("gateway call outcome unknown: " + e.getMessage());
        }
    }

    /**
     * 服务间鉴权：gateway 的执行入口只接受共享 JWT 签发的 ROLE_SERVICE。
     * 未配置 JWT 密钥时不带 token（gateway 将 401/403，fail-closed）。
     */
    private void applyServiceAuthorization(HttpHeaders headers) {
        if (jwtTokenProvider == null) {
            return;
        }
        headers.set(HttpHeaders.AUTHORIZATION,
                "Bearer " + jwtTokenProvider.generateToken("wallet-service", List.of("SERVICE")));
    }

    @Override
    public WalletTransactionResult queryStatus(String txHash) {
        if (txHash == null || txHash.isEmpty()) {
            return failure("txHash is null or empty");
        }
        if (txHash.startsWith(SIMULATED_PREFIX)) {
            if (!sandboxMode) {
                log.error("Refusing SIMULATED txHash in non-sandbox wallet: {}", txHash);
                return failure("simulated txHash cannot be confirmed in production");
            }
            return new WalletTransactionResult(txHash, WalletTransactionResult.Status.SUCCESS,
                    0, null, true);
        }
        if (sandboxMode) {
            return new WalletTransactionResult(txHash, WalletTransactionResult.Status.PENDING_CONFIRMATION,
                    0, null, true);
        }
        try {
            String url = UriComponentsBuilder.fromUriString(gatewayBaseUrl)
                    .pathSegment("api", "v1", "execution", "status")
                    .queryParam("txHash", txHash)
                    .toUriString();
            HttpHeaders headers = new HttpHeaders();
            applyServiceAuthorization(headers);
            ResponseEntity<WalletTransactionResult> resp = restTemplate.exchange(
                    url, org.springframework.http.HttpMethod.GET,
                    new HttpEntity<>(headers), WalletTransactionResult.class);
            if (resp.getBody() != null) {
                return resp.getBody();
            }
            return failure("gateway returned empty body");
        } catch (Exception e) {
            log.warn("queryStatus via gateway failed: {}", e.getMessage());
            return failure("query failed: " + e.getMessage());
        }
    }

    private WalletTransactionResult sandboxResult(WalletTransactionRequest request) {
        String txHash = SIMULATED_PREFIX + UUID.randomUUID().toString().replace("-", "");
        log.info("sandbox execute: type={}, requestId={}, txHash={}",
                request != null ? request.getType() : null,
                request != null ? request.getRequestId() : null,
                txHash);
        return new WalletTransactionResult(txHash, WalletTransactionResult.Status.SUCCESS,
                0, null, true);
    }

    private WalletTransactionResult failure(String error) {
        return new WalletTransactionResult(null, WalletTransactionResult.Status.FAILED,
                0, error, false);
    }

    /** 结果不可核对：资金可能已转出，custody 不得回滚/重试。 */
    private WalletTransactionResult undetermined(String error) {
        return new WalletTransactionResult(null, WalletTransactionResult.Status.EXECUTED_UNVERIFIED,
                0, error, false, null);
    }
}