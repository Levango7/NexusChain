package org.nexus.core;

import org.nexus.consensus.finality.FinalityGadget;
import org.nexus.core.validate.AccountRule;
import org.nexus.core.validate.CoinbaseRule;
import org.nexus.core.validate.Result;
import org.nexus.db.StateDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 分叉重组管理器（PLAN-003：受控切换 + 最终化护栏）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li><b>分叉检测</b>：收到父块缺失的区块且高度严格高于本地 best，且其父链
 *       可回溯到本地已确认链 → 判定为更长分叉链</li>
 *   <li><b>受控切换</b>：回滚本地分叉段（{@link StateDB#rollbackTo}）→ 写入长链</li>
 *   <li><b>最终化护栏</b>：分叉点已最终化（NexFinality 2/3 权重）时<b>禁止切换</b>
 *       （不可逆结算语义，审核决策：完全禁止）</li>
 * </ul>
 */
@Component
public class ReorgManager {

    private static final Logger log = LoggerFactory.getLogger(ReorgManager.class);

    private final StateDB stateDB;
    private final FinalityGadget finalityGadget;
    private final long epochLength;

    /** Account-level replay validation; production injects the consensus rule bean. */
    @Autowired(required = false)
    private AccountRule accountRule;

    /** Coinbase/fee-conservation validation; production injects the consensus rule bean. */
    @Autowired(required = false)
    private CoinbaseRule coinbaseRule;

    public ReorgManager(@Autowired(required = false) StateDB stateDB,
                        @Autowired(required = false) FinalityGadget finalityGadget,
                        @Value("${nexus.finality.epoch-length:32}") long epochLength) {
        this.stateDB = stateDB;
        this.finalityGadget = finalityGadget;
        this.epochLength = epochLength;
    }

    /**
     * 尝试处理分叉（PLAN-003 入口）：父块缺失时由 PendingBlocksManager 调用。
     *
     * @param tip 分叉链顶端区块（父块本地缺失）
     * @return 已执行切换返回 true；不满足条件/被护栏拒绝返回 false
     */
    public boolean handlePotentialFork(Block tip) {
        if (stateDB == null || tip == null) {
            return false;
        }
        Block localBest = stateDB.getBestBlock();
        if (localBest == null) {
            return false;
        }

        // 1) 阈值：对端高度必须严格高于本地 best（审核决策：严格更高）
        if (tip.nHeight <= localBest.nHeight) {
            log.debug("Fork skip: tip height {} not greater than local best {}",
                    tip.nHeight, localBest.nHeight);
            return false;
        }

        // 2) 回溯分叉链：从 tip 沿 hashPrevBlock 收集，直到父块属于本地主链
        //    （父块存在且其高度 ≤ 本地 best —— 分叉链自身的块虽在缓存，
        //     但高度 > 本地 best，不会误判为本地主链交点）
        List<Block> forkChain = new ArrayList<>();
        Block cur = tip;
        Block forkPoint = null;
        while (cur != null) {
            // 先收集当前块，再判断父块是否为本地分叉点；否则会漏掉紧邻分叉点的
            // 第一个区块，回滚后写入 tip 时父块已不在缓存，整次切换静默失败。
            forkChain.add(0, cur);  // 前插保持高度升序
            Block parent = stateDB.getBlock(cur.hashPrevBlock);
            if (parent == null) {
                break;
            }
            if (parent.nHeight <= localBest.nHeight) {
                forkPoint = parent;
                break;
            }
            cur = parent;
        }

        // 3) 可回溯性：必须能回溯到本地链（审核决策：可回溯才切换）
        if (forkPoint == null) {
            log.info("Fork skip: tip {} not connected to local chain (orphan)", tip.nHeight);
            return false;
        }
        long forkHeight = forkPoint.nHeight;

        // 4) 最终化护栏（审核决策：完全禁止已最终化链段切换）
        if (finalityGadget != null && finalityGadget.isFinalized(epochOf(forkHeight), forkPoint.getHash())) {
            log.warn("Fork REJECTED (finality guard): fork point height={} is finalized; switch forbidden",
                    forkHeight);
            return false;
        }

        log.info("Fork switch: local best={} → fork height={}, fork chain size={}, tip height={}",
                localBest.nHeight, forkHeight, forkChain.size(), tip.nHeight);

        // 5) 回滚本地分叉段（到分叉点高度；分叉点=best 时无需回滚，直接写新块）
        stateDB.rollbackTo(forkHeight);
        log.info("Fork switch: rolled back to height={}, writing {} blocks", forkHeight, forkChain.size());

        // 6) 逐块重放校验后再写入：此前 tip 是在父块缺失阶段失败的，尚未经过
        //    Signature/Account/Coinbase 校验，直接 writeBlock 会让未验证状态进入
        //    缓存并被子块物化信任。校验失败时回滚到分叉点并放弃本次切换。
        int written = 0;
        for (Block b : forkChain) {
            Result validation;
            try {
                validation = validateForkBlock(b);
            } catch (RuntimeException e) {
                log.error("Fork REJECTED at height {}: fork block validation failed", b.nHeight, e);
                rollbackRejectedFork(forkHeight);
                return false;
            }
            if (validation == null || !validation.isSuccess()) {
                log.error("Fork REJECTED at height {}: {}", b.nHeight,
                        validation == null ? "null validation result" : validation.getMessage());
                rollbackRejectedFork(forkHeight);
                return false;
            }
            stateDB.writeBlock(b);
            written++;
        }
        log.info("Fork switch completed: wrote {} blocks, best now height {}",
                written,
                stateDB.getBestBlock() == null ? 0 : stateDB.getBestBlock().nHeight);
        return true;
    }

    private Result validateForkBlock(Block block) {
        if (accountRule != null) {
            Result result = accountRule.validateBlock(block);
            if (result == null || !result.isSuccess()) {
                return result;
            }
        }
        if (coinbaseRule != null) {
            Result result = coinbaseRule.validateBlock(block);
            if (result == null || !result.isSuccess()) {
                return result;
            }
        }
        return Result.SUCCESS;
    }

    private void rollbackRejectedFork(long forkHeight) {
        try {
            stateDB.rollbackTo(forkHeight);
        } catch (RuntimeException e) {
            log.error("Fork rollback after rejected validation failed at height {}", forkHeight, e);
        }
    }

    /** 由检查点区块高度推导所属 epoch（与 FinalityCoordinator 语义一致：epochLength 配置注入）。 */
    private long epochOf(long height) {
        long len = epochLength > 0 ? epochLength : 32;
        return (height - 1) / len + 1;
    }
}
