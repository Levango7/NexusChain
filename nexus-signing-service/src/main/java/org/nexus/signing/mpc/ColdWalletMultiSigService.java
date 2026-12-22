package org.nexus.signing.mpc;

import com.google.gson.JsonObject;
import org.nexus.signing.controller.NodeController;
import org.nexus.signing.mpc.cggmp.CggmpMpcCryptoEngine;
import org.nexus.signing.mpc.coldwallet.ColdWalletTransfer;
import org.nexus.signing.mpc.coldwallet.ColdWalletTransferStore;
import org.nexus.signing.mpc.coldwallet.InMemoryColdWalletTransferStore;
import org.nexus.signing.mpc.coldwallet.TransferStatus;
import org.nexus.signing.mpc.crypto.AggregateRequest;
import org.nexus.signing.mpc.crypto.AggregateResponse;
import org.nexus.signing.mpc.crypto.SignRequest;
import org.nexus.signing.mpc.crypto.SignResponse;
import org.nexus.signing.mpc.idempotency.InMemoryTransferRequestDedupStore;
import org.nexus.signing.mpc.idempotency.TransferRequestDedupStore;
import org.nexus.signing.mpc.persistence.InMemoryMpcWalletRepository;
import org.nexus.signing.mpc.persistence.MpcWalletRepository;
import org.nexus.signing.util.NodeRpcStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Cold-wallet multi-sig transfer service orchestrating the full MPC signing
 * flow for cold-wallet withdrawals.
 *
 * <p>GG20 退役后（PLAN-001-R2，2026-10-08）：真实 MPC 引擎只有
 * {@link CggmpMpcCryptoEngine} 一条路径——{@code mpc.engine.cggmp-enabled}
 * 不再选择"用哪条路径"，而是"是否启用真实引擎"（false 时降级为
 * FROZEN skeleton 记账流程，供无集群的本地/沙箱环境使用）。</p>
 *
 * <p><b>会话状态持久化（MPC 复审 P1，2026-12-22）</b>：转账状态/失败原因/
 * 链上哈希/参与者/签名份额落 {@code mpc_transfer_session}（V9），不再只活在
 * 进程内 Map。prod 是 3–10 副本 + 无会话粘滞，状态必须跨副本/跨重启可读——
 * 否则 init 落 A、sign 打 B 必 409，pod 重启后已签会话整段消失。
 * {@code MpcSigningSession} 仍作为「活协议状态」缓存在本进程（轮次消息含随机性、
 * 只在本进程有意义），副本 B 用 DB 快照按需重建后即可继续签/聚合。</p>
 */
@Service
public class ColdWalletMultiSigService {

    private static final Logger log = LoggerFactory.getLogger(ColdWalletMultiSigService.class);

    private static final Duration SESSION_TIMEOUT = Duration.ofMinutes(5);

    /** 过期原因（写库，供 GET/审计直读，而不是只在内存里标记）。 */
    private static final String EXPIRED_REASON = "timed out after 5m without signature";

    /** 活协议状态缓存（仅本进程；权威状态在 {@link ColdWalletTransferStore}）。 */
    private final Map<String, MpcSigningSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, List<MpcKeyShare>> keyShares = new ConcurrentHashMap<>();

    private final MpcSigner signer;
    private final MpcSignatureAggregator aggregator;
    private final MpcApprovalPolicy approvalPolicy;
    private final NodeController nodeController;
    private final TransferRequestDedupStore transferRequestDedupStore;
    private final MpcWalletRepository walletRepository;
    private final ColdWalletTransferStore transferStore;

    /** CGGMP21 路径引擎（唯一真实 MPC 引擎；GG20 退役后无第二实现）。 */
    @Autowired(required = false)
    private CggmpMpcCryptoEngine cggmpEngine;

    /**
     * 是否允许真实 MPC 引擎不可用时回退 FROZEN skeleton（P0）。
     *
     * <p>默认 {@code false}（fail-closed）：生产环境引擎不可用即拒绝签名，
     * 而不是产出一个无法上链、也无法用组公钥验签的伪签名。
     * 仅无 MPC 集群的本地/沙箱演示通过 {@code nexus.mpc.allow-skeleton=true} 显式开启。</p>
     */
    @Value("${nexus.mpc.allow-skeleton:false}")
    private boolean allowSkeleton;

    /**
     * 兼容构造（无 Spring 注入场景 / 既有单测）：全内存版——dedup / 钱包 / 会话
     * 存储都在进程内，**不跨副本/重启**，仅用于单测。
     */
    public ColdWalletMultiSigService(MpcSigner signer,
                                     MpcSignatureAggregator aggregator,
                                     @Qualifier("mpcApprovalPolicy") MpcApprovalPolicy approvalPolicy,
                                     NodeController nodeController) {
        this(signer, aggregator, approvalPolicy, nodeController,
                new InMemoryTransferRequestDedupStore(),
                new InMemoryMpcWalletRepository(),
                new InMemoryColdWalletTransferStore());
    }

    /** 兼容构造（既有单测注入 dedup 存储；钱包/会话仍走内存实现）。 */
    public ColdWalletMultiSigService(MpcSigner signer,
                                     MpcSignatureAggregator aggregator,
                                     @Qualifier("mpcApprovalPolicy") MpcApprovalPolicy approvalPolicy,
                                     NodeController nodeController,
                                     TransferRequestDedupStore transferRequestDedupStore) {
        this(signer, aggregator, approvalPolicy, nodeController, transferRequestDedupStore,
                new InMemoryMpcWalletRepository(),
                new InMemoryColdWalletTransferStore());
    }

    @Autowired
    public ColdWalletMultiSigService(MpcSigner signer,
                                     MpcSignatureAggregator aggregator,
                                     @Qualifier("mpcApprovalPolicy") MpcApprovalPolicy approvalPolicy,
                                     NodeController nodeController,
                                     TransferRequestDedupStore transferRequestDedupStore,
                                     MpcWalletRepository walletRepository,
                                     ColdWalletTransferStore transferStore) {
        this.signer = Objects.requireNonNull(signer, "signer");
        this.aggregator = Objects.requireNonNull(aggregator, "aggregator");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.nodeController = Objects.requireNonNull(nodeController, "nodeController");
        this.transferRequestDedupStore = Objects.requireNonNull(transferRequestDedupStore, "transferRequestDedupStore");
        this.walletRepository = Objects.requireNonNull(walletRepository, "walletRepository");
        this.transferStore = Objects.requireNonNull(transferStore, "transferStore");
        log.info("ColdWalletMultiSigService initialised (CGGMP21 single-engine path, durable transfer state)");
    }

    /**
     * 选择当前真实 MPC 引擎（GG20 退役后唯一候选：CGGMP21）。
     *
     * <ol>
     *   <li>{@link CggmpMpcCryptoEngine#isCggmpEnabled()} true 且注入可用
     *       且 healthCheck 通过 → 返回该引擎</li>
     *   <li>否则返回 null（走 FROZEN skeleton 记账流程——fail-closed：
     *       集群不可用时绝不伪造真实签名）</li>
     * </ol>
     */
    private CggmpMpcCryptoEngine selectActiveEngine() {
        if (cggmpEngine != null && cggmpEngine.isCggmpEnabled() && cggmpEngine.healthCheck()) {
            return cggmpEngine;
        }
        return null;
    }

    private boolean isRealMpcEngineAvailable() {
        return selectActiveEngine() != null;
    }

    public String initMultiSigTransfer(String walletId,
                                       String fromAddress,
                                       String toAddress,
                                       BigDecimal amount,
                                       String asset,
                                       String requestId,
                                       List<MpcParticipant> onlineParticipants) {
        Objects.requireNonNull(walletId, "walletId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(onlineParticipants, "onlineParticipants");
        Objects.requireNonNull(requestId, "requestId");

        log.info("Initiating cold-wallet multi-sig transfer: walletId={}, amount={}, asset={}, requestId={}",
                walletId, amount, asset, requestId);

        MpcWallet wallet = walletRepository.findById(walletId)
                .orElseThrow(() -> new MpcProtocolException(
                        MpcProtocolException.Reason.ILLEGAL_STATE,
                        "unknown MPC wallet: " + walletId));

        if (!approvalPolicy.canSign(amount, onlineParticipants)) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.QUORUM_NOT_REACHED,
                    "MPC quorum not reached for cold-wallet transfer");
        }

        if (!approvalPolicy.isAddressWhitelisted(toAddress)) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "destination address not whitelisted: " + toAddress);
        }

        ThresholdPolicy policy = approvalPolicy.getColdWalletPolicy();

        // F4（requestId 服务端幂等）：先算「钱包 + 完整待签载荷」的绑定哈希，
        // 再认领 requestId。认领放在所有校验（钱包/quorum/白名单）之后、创建
        // 会话之前——校验失败不消耗 requestId；认领成功后创建会话。
        String txDataHex = buildTransactionHex(fromAddress, toAddress, amount, asset, requestId);
        String payloadHash = sha256Hex(walletId + "|" + txDataHex);
        String sessionId = UUID.randomUUID().toString();

        Optional<TransferRequestDedupStore.TransferRequestClaim> existing =
                transferRequestDedupStore.claim(requestId, payloadHash, sessionId);
        if (existing.isPresent()) {
            TransferRequestDedupStore.TransferRequestClaim claim = existing.get();
            if (!claim.payloadHash().equals(payloadHash)) {
                // 同 requestId 异载荷：拒绝。回放旧会话 ID 会把 A 的受理结果
                // 误当成 B 的——409 由全局异常处理映射（ILLEGAL_STATE）
                throw new MpcProtocolException(
                        MpcProtocolException.Reason.ILLEGAL_STATE,
                        "requestId already accepted with a different payload: " + requestId);
            }
            // 同 requestId 同载荷：幂等回放原会话 ID。
            // 若 F4 已登记但会话行缺失（上一轮落库失败 / 升级前只跑了 F4），
            // 按同一 sessionId 补建——换新 ID 等于把已受理的请求判死。
            if (transferStore.find(claim.sessionId()).isEmpty()) {
                persistNewTransfer(claim.sessionId(), requestId, payloadHash, walletId,
                        fromAddress, toAddress, amount, asset, txDataHex, policy, onlineParticipants);
                sessions.put(claim.sessionId(), newSigningSession(
                        claim.sessionId(), walletId, txDataHex, policy, onlineParticipants));
            }
            log.info("Idempotent replay for cold-wallet transfer requestId={}: replaying sessionId={}",
                    requestId, claim.sessionId());
            return claim.sessionId();
        }

        try {
            persistNewTransfer(sessionId, requestId, payloadHash, walletId,
                    fromAddress, toAddress, amount, asset, txDataHex, policy, onlineParticipants);
        } catch (DataIntegrityViolationException e) {
            // 极窄竞态：另一副本在同一 requestId 上补建会话行（F4 登记行已存在、
            // 会话行缺失时两副本同时补建）。回读赢家行保持幂等。
            ColdWalletTransfer winner = transferStore.findByRequestId(requestId).orElseThrow(() -> e);
            log.info("Concurrent init lost the race for requestId={}: replaying sessionId={}",
                    requestId, winner.sessionId());
            return winner.sessionId();
        }

        sessions.put(sessionId, newSigningSession(sessionId, walletId, txDataHex, policy, onlineParticipants));

        log.info("Cold-wallet multi-sig transfer initiated: sessionId={}, threshold={}",
                sessionId, policy.getThreshold());
        return sessionId;
    }

    /**
     * 执行一次参与方签名（引擎侧产出 r||s）。
     *
     * <p>状态全部以 {@link ColdWalletTransferStore} 为准：跨副本时用 DB 快照
     * 重建会话（参与者 endpoint + 已有份额），再调引擎——引擎按钱包维度的
     * 会话 ID 从磁盘恢复份额，与哪个副本驱动无关。</p>
     */
    public void participantSign(String sessionId) {
        ColdWalletTransfer transfer = requireTransfer(sessionId);
        if (transfer.status().isTerminal()) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "session " + sessionId + " in terminal state " + transfer.status());
        }
        if (isExpired(transfer)) {
            transferStore.markStatus(sessionId, TransferStatus.EXPIRED, EXPIRED_REASON, "system");
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.TIMEOUT,
                    "session " + sessionId + " expired before signing");
        }

        MpcSigningSession session = ensureSession(transfer);
        if (session.getStatus() != MpcSigningSession.SessionStatus.CREATED
                && session.getStatus() != MpcSigningSession.SessionStatus.ROUND_IN_PROGRESS) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "session " + sessionId + " is in state " + session.getStatus());
        }

        MpcWallet wallet = walletRepository.findById(session.getWalletId()).orElse(null);
        List<MpcKeyShare> shares = keyShares.get(session.getWalletId());
        if (shares == null) {
            shares = new ArrayList<>();
            for (MpcParticipant p : session.getParticipants()) {
                shares.add(new MpcKeyShare(
                        p.getParticipantId(),
                        "FROZEN-private-share-" + p.getParticipantId(),
                        p.getPublicKeyShareHex(),
                        "FROZEN-paillier-" + p.getParticipantId()));
            }
        }

        // GG20 退役后唯一真实引擎：CGGMP21（健康检查失败 → null → skeleton）
        CggmpMpcCryptoEngine engine = selectActiveEngine();
        if (engine != null && wallet != null && wallet.getPublicKey() != null) {
            try {
                runRealMpcSign(session, wallet, engine);
                persistSignature(sessionId, session);
                log.info("Participant signing complete for session {} (real MPC engine: CGGMP21)",
                        sessionId);
                return;
            } catch (MpcProtocolException e) {
                failSession(session, e);
                throw e;
            }
        }

        // P0：真实引擎不可用时不回退 FROZEN 伪签名（生产 fail-closed）
        if (!allowSkeleton) {
            String reason = "真实 MPC 引擎不可用（cggmp-enabled=false 或健康检查失败），"
                    + "生产禁止 FROZEN 伪签名: sessionId=" + sessionId;
            session.markFailed(MpcProtocolException.Reason.ILLEGAL_STATE, reason, null);
            recordFailure(sessionId, reason);
            throw new MpcProtocolException(MpcProtocolException.Reason.ILLEGAL_STATE, reason);
        }

        // 回退：FROZEN skeleton（仅沙箱/单测，需显式开启 allow-skeleton）
        try {
            signer.runSigningRounds(session, shares);
            persistSignature(sessionId, session);
            log.info("Participant signing complete for session {} (skeleton mode)", sessionId);
        } catch (MpcProtocolException e) {
            failSession(session, e);
            throw e;
        }
    }

    /**
     * 使用真实 MPC 引擎执行签名（CGGMP21 唯一路径）。
     *
     * <p>CGGMP21 路径 — {@link CggmpMpcCryptoEngine#sign} 单方调用即产
     * 完整 (r, s)，填 partialSignature 字段为 r||s 拼接（64 字节 hex）；
     * 驱动方持有全部参与方（Model A），partyIndex 不参与路由。</p>
     */
    private void runRealMpcSign(MpcSigningSession session,
                               MpcWallet wallet,
                               CggmpMpcCryptoEngine engine) {
        String sessionId = session.getSessionId();
        String publicKey = wallet.getPublicKey();
        String messageHashHex = sha256Hex(session.getTxDataHex());

        List<String> peerEndpoints = session.getParticipants().stream()
                .map(MpcParticipant::getEndpoint)
                .collect(Collectors.toList());

        log.info("Real MPC sign: session={}, participants={}, path=CGGMP21, publicKey={}...",
                sessionId, session.getParticipants().size(),
                publicKey.substring(0, Math.min(20, publicKey.length())));

        // P0-1：引擎会话 ID 必须钱包维度（keygen 与签名一致）——引擎按
        // session_id 从磁盘恢复份额；转账级随机 UUID 无对应份额会直接
        // 报 "key_share missing"。转账 sessionId 仅用于本服务记账。
        String engineSessionId = CggmpMpcCryptoEngine.walletSessionId(wallet.getWalletId());
        // 本方索引：Model A 单进程驱动全部参与方，partyIndex 不参与路由
        int partyIndex = 0;
        SignRequest req = new SignRequest(engineSessionId, publicKey,
                "cggmp-share-not-needed", messageHashHex, partyIndex, peerEndpoints);
        SignResponse resp = engine.sign(req);
        if (!resp.isSuccess()) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.INVALID_SHARE,
                    "CGGMP21 sign failed: " + resp.getError());
        }
        String sig = resp.getPartialSignature();
        if (sig == null) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.INVALID_SHARE,
                    "CGGMP21 sign returned null signature");
        }
        // 记录 r||s 拼接（语义=完整签名），并推进会话状态
        // （与 GG20 时代行为对齐：签完进入 AGGREGATING/SIGNING，而非停在 PENDING）
        session.recordSignatureShare("cggmp-aggregated", sig);
        session.markAggregating();
        log.info("CGGMP21 sign done: session={}, engineSession={}, sig.len={}",
                sessionId, engineSessionId, sig.length());
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    public String aggregateAndBroadcast(String sessionId) {
        ColdWalletTransfer transfer = requireTransfer(sessionId);

        // 复审#2（PR #923）：终态闸门 + 广播幂等。
        // · 已成功广播（chainTxHash 已记录）→ 幂等返回原 txHash，不重放聚合/广播；
        // · COMPLETED/FAILED/EXPIRED/CANCELLED 终态拒绝重入（资金路径不静默重试，
        //   防 SIGNER 凭证在 5 分钟会话窗口内重放 broadcast 接口反复刷链上提交）。
        if (transfer.chainTxHash() != null) {
            log.info("Cold-wallet transfer already broadcast, idempotent return: sessionId={}, txHash={}",
                    sessionId, transfer.chainTxHash());
            return transfer.chainTxHash();
        }
        if (transfer.status() == TransferStatus.COMPLETED) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "session " + sessionId + " is COMPLETED but has no recorded txHash; "
                            + "refusing to re-aggregate/re-broadcast (investigate audit trail)");
        }
        if (transfer.status().isTerminal()) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "session " + sessionId + " in terminal state " + transfer.status()
                            + "; broadcast replay rejected (open a new session)");
        }
        if (isExpired(transfer)) {
            transferStore.markStatus(sessionId, TransferStatus.EXPIRED, EXPIRED_REASON, "system");
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.TIMEOUT,
                    "session " + sessionId + " expired before aggregation");
        }

        MpcSigningSession session = ensureSession(transfer);
        synchronized (session) {
            // double-check：并发双击（或另一副本）时后到者在此看到 chainTxHash 已置位 → 幂等返回
            ColdWalletTransfer latest = requireTransfer(sessionId);
            if (latest.chainTxHash() != null) {
                return latest.chainTxHash();
            }
            if (latest.status().isTerminal()) {
                throw new MpcProtocolException(
                        MpcProtocolException.Reason.ILLEGAL_STATE,
                        "session " + sessionId + " in terminal state " + latest.status()
                                + " (cancelled/failed while aggregating)");
            }
            return doAggregateAndBroadcast(session, latest);
        }
    }

    /** 聚合 + 链上广播的临界区（由 aggregateAndBroadcast 在 synchronized(session) 内调用）。 */
    private String doAggregateAndBroadcast(MpcSigningSession session, ColdWalletTransfer transfer) {
        String sessionId = session.getSessionId();
        MpcWallet wallet = walletRepository.findById(transfer.walletId()).orElse(null);
        CggmpMpcCryptoEngine engine = selectActiveEngine();
        boolean realPath = engine != null && wallet != null && wallet.getPublicKey() != null;

        // P0：真实引擎不可用时不回退 FROZEN 伪签名（生产 fail-closed）
        if (!realPath && !allowSkeleton) {
            String reason = "真实 MPC 引擎不可用（cggmp-enabled=false 或健康检查失败），"
                    + "生产禁止 FROZEN 伪签名聚合: sessionId=" + sessionId;
            session.markFailed(MpcProtocolException.Reason.ILLEGAL_STATE, reason, null);
            recordFailure(sessionId, reason);
            throw new MpcProtocolException(MpcProtocolException.Reason.ILLEGAL_STATE, reason);
        }

        String jointPublicKeyHex = realPath ? wallet.getPublicKey() : "FROZEN-joint-pk";

        String signatureHex;
        try {
            if (realPath) {
                signatureHex = runRealMpcAggregate(session, wallet, engine);
                log.info("Real MPC aggregate complete for session {} (path=CGGMP21)", sessionId);
            } else {
                signatureHex = aggregator.aggregate(session, jointPublicKeyHex);
            }
        } catch (MpcProtocolException e) {
            recordFailure(sessionId, e.getMessage());
            throw e;
        }

        // 先落最终签名（取证/审计：即便广播失败，签名本身也是"已经产出了什么"的事实），
        // 广播成功才把状态推到 COMPLETED 并记录 txHash。
        persistSignature(sessionId, session);

        JsonObject broadcastResult = nodeController.sendTransaction(signatureHex);
        if (!NodeRpcStatus.isSuccess(broadcastResult)) {
            String error = broadcastResult == null ? "node rpc returned null"
                    : broadcastResult.has("message") ? broadcastResult.get("message").getAsString()
                    : "unknown node rpc error";
            // 复审#2：广播失败不得静默重试；签名保留在库里供取证（不再重签——
            // 重签换 (r,s) 会产生第二个等价签名，审计上更难收敛）。
            recordFailure(sessionId,
                    "on-chain broadcast failed: " + error + " (signature retained for forensic re-broadcast)");
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "on-chain broadcast failed: " + error);
        }

        String txHash = broadcastResult.has("data") ? broadcastResult.get("data").getAsString() : null;
        transferStore.markCompleted(sessionId, txHash, signatureHex, "system");
        log.info("Cold-wallet multi-sig transfer broadcast: sessionId={}, txHash={}",
                sessionId, txHash);
        return txHash;
    }

    private String runRealMpcAggregate(MpcSigningSession session,
                                       MpcWallet wallet,
                                       CggmpMpcCryptoEngine engine) {
        String sessionId = session.getSessionId();
        String publicKey = wallet.getPublicKey();
        String messageHashHex = sha256Hex(session.getTxDataHex());

        List<String> partialSignatures = new ArrayList<>(session.getSignatureShares().values());
        if (partialSignatures.isEmpty()) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.QUORUM_NOT_REACHED,
                    "no partial signatures to aggregate for session " + sessionId);
        }

        log.info("Real MPC aggregate: session={}, partialSignatures={}, path=CGGMP21",
                sessionId, partialSignatures.size());

        AggregateRequest req = new AggregateRequest(sessionId, publicKey,
                messageHashHex, partialSignatures);
        AggregateResponse resp = engine.aggregate(req);
        if (!resp.isSuccess()) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.SHARE_VERIFICATION_FAILED,
                    "MPC aggregate failed: " + resp.getError());
        }
        session.markCompleted(resp.getSignature());
        return resp.getSignature();
    }

    public TransferStatus getSessionStatus(String sessionId) {
        ColdWalletTransfer transfer = transferStore.find(sessionId).orElse(null);
        if (transfer == null) {
            return null;
        }
        if (!transfer.status().isTerminal() && isExpired(transfer)) {
            // GET 时懒过期：写库，而不是只在内存里标一下——副本 B 的 GET 也要看到同样结果。
            transferStore.markStatus(sessionId, TransferStatus.EXPIRED, EXPIRED_REASON, "system");
            return TransferStatus.EXPIRED;
        }
        return transfer.status();
    }

    public String getChainTxHash(String sessionId) {
        return transferStore.find(sessionId).map(ColdWalletTransfer::chainTxHash).orElse(null);
    }

    public String getFailureReason(String sessionId) {
        return transferStore.find(sessionId).map(ColdWalletTransfer::failureReason).orElse(null);
    }

    /**
     * 取消一笔未完成的转账（SIGNER + 必填原因）。
     *
     * <p>语义：只有 PENDING/SIGNING 可取消；COMPLETED 拒绝（资金已出）；
     * FAILED/EXPIRED/CANCELLED 视为已终态，幂等返回不改写历史。
     * <b>requestId 不因取消而释放</b>——同一 requestId 重新发起仍回放旧会话，
     * 调用方必须换新的业务幂等键（与 F4 的"永久单次使用"口径一致）。</p>
     */
    public void cancel(String sessionId, String reason, String operator) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("cancel reason is required");
        }
        ColdWalletTransfer transfer = requireTransfer(sessionId);
        if (transfer.status() == TransferStatus.COMPLETED) {
            throw new MpcProtocolException(
                    MpcProtocolException.Reason.ILLEGAL_STATE,
                    "cannot cancel a COMPLETED transfer: " + sessionId);
        }
        if (transfer.status().isTerminal()) {
            // FAILED / EXPIRED / CANCELLED：已经是终态，取消是幂等空操作
            log.info("Cancel is a no-op for terminal session: sessionId={}, status={}",
                    sessionId, transfer.status());
            return;
        }
        String actor = operator == null || operator.isBlank() ? "unknown" : operator;
        transferStore.markStatus(sessionId, TransferStatus.CANCELLED, reason.trim(), actor);
        sessions.remove(sessionId);
        log.info("Cold-wallet transfer cancelled: sessionId={}, operator={}, reason={}",
                sessionId, actor, reason.trim());
    }

    public void registerWallet(MpcWallet wallet) {
        Objects.requireNonNull(wallet, "wallet");
        walletRepository.save(wallet);
        log.info("Registered MPC wallet: walletId={}, threshold={}",
                wallet.getWalletId(), wallet.getThreshold());
    }

    public void registerKeyShares(String walletId, List<MpcKeyShare> shares) {
        Objects.requireNonNull(walletId, "walletId");
        Objects.requireNonNull(shares, "shares");
        keyShares.put(walletId, shares);
        log.info("Registered key shares for wallet {}: count={}", walletId, shares.size());
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 把一笔新受理的转账落库（PENDING）。失败即抛出——"内存里受理了、库里没有"
     * 的资金路径状态是不可接受的（fail-closed）。
     */
    private void persistNewTransfer(String sessionId, String requestId, String payloadHash,
                                    String walletId, String fromAddress, String toAddress,
                                    BigDecimal amount, String asset, String txDataHex,
                                    ThresholdPolicy policy, List<MpcParticipant> participants) {
        Instant now = Instant.now();
        ColdWalletTransfer transfer = new ColdWalletTransfer(
                sessionId, requestId, payloadHash, walletId, fromAddress, toAddress,
                amount, asset, TransferStatus.PENDING, null, null, txDataHex,
                policy.getThreshold(), participants.size(), participants, null,
                now, now.plus(SESSION_TIMEOUT), now);
        transferStore.create(transfer, "system");
        log.info("Cold-wallet transfer persisted: sessionId={}, requestId={}, threshold={}",
                sessionId, requestId, policy.getThreshold());
    }

    private MpcSigningSession newSigningSession(String sessionId, String walletId, String txDataHex,
                                                ThresholdPolicy policy, List<MpcParticipant> participants) {
        return new MpcSigningSession(sessionId, walletId, txDataHex, policy, participants);
    }

    /**
     * 取活会话；本进程没有时用 DB 快照重建。
     *
     * <p>重建只还原「参与者（endpoint）、阈值、待签载荷、已产出的签名份额」——
     * CGGMP21 轮次消息含随机性、跨进程重放无意义，不持久化。</p>
     */
    private MpcSigningSession ensureSession(ColdWalletTransfer transfer) {
        MpcSigningSession cached = sessions.get(transfer.sessionId());
        if (cached != null) {
            return cached;
        }
        ThresholdPolicy policy = new ThresholdPolicy(transfer.signThreshold(), transfer.participantCount());
        MpcSigningSession rebuilt = new MpcSigningSession(transfer.sessionId(), transfer.walletId(),
                transfer.txDataHex(), policy, transfer.participants());
        if (transfer.signatureHex() != null && !transfer.signatureHex().isBlank()) {
            // 已签过（份额或最终签名）：重建后进入 AGGREGATING，禁止重复签名，
            // 允许直接聚合/广播。
            rebuilt.recordSignatureShare("cggmp-aggregated", transfer.signatureHex());
            rebuilt.markAggregating();
        }
        sessions.put(transfer.sessionId(), rebuilt);
        log.info("Rebuilt cold-wallet signing session from DB: sessionId={}, status={}, hasSignature={}",
                transfer.sessionId(), transfer.status(), transfer.signatureHex() != null);
        return rebuilt;
    }

    /** 把本次签名产出的份额写库（同时刷新心跳并推进到 SIGNING）。 */
    private void persistSignature(String sessionId, MpcSigningSession session) {
        String signature = null;
        for (String share : session.getSignatureShares().values()) {
            signature = share;
        }
        if (signature != null) {
            transferStore.recordSignature(sessionId, signature, "system");
        }
    }

    /** 协议失败：内存态 + 库内状态都落到 FAILED（原因写库，供 GET/审计直读）。 */
    private void failSession(MpcSigningSession session, MpcProtocolException e) {
        session.markFailed(e.getReason(), e.getMessage(), e.getBlamedParticipant());
        recordFailure(session.getSessionId(), e.getMessage());
    }

    private void recordFailure(String sessionId, String reason) {
        try {
            transferStore.markFailed(sessionId, reason, "system");
        } catch (RuntimeException persistError) {
            // 失败记账写不进去不能让调用方丢掉真正的协议失败原因：状态会停在
            // PENDING/SIGNING，启动对账（10 分钟心跳）会兜底标记 FAILED。
            log.error("Failed to persist FAILED state for session {}: {}", sessionId, persistError.toString());
        }
    }

    private ColdWalletTransfer requireTransfer(String sessionId) {
        return transferStore.find(sessionId)
                .orElseThrow(() -> new MpcProtocolException(
                        MpcProtocolException.Reason.ILLEGAL_STATE,
                        "unknown session: " + sessionId));
    }

    private boolean isExpired(ColdWalletTransfer transfer) {
        return !Instant.now().isBefore(transfer.expiresAt());
    }

    private String buildTransactionHex(String fromAddress, String toAddress,
                                       BigDecimal amount, String asset,
                                       String requestId) {
        return "TX:" + fromAddress + ":" + toAddress + ":" + amount + ":" + asset + ":" + requestId;
    }
}
