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

package org.nexus.core.validate;

import com.google.protobuf.InvalidProtocolBufferException;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.nexus.command.Configuration;
import org.nexus.command.IncubatorAddress;
import org.nexus.command.TransactionCheck;
import org.nexus.core.Block;
import org.nexus.encoding.JSONEncodeDecoder;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.protobuf.tcp.command.HatchModel;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.PaymentStateEntry;
import org.nexus.core.StateCommitment;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.PaymentExecutionKernel;
import org.nexus.core.payment.StableCoinConsensusOperation;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.AccountStoreUnavailableException;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.incubator.RateTable;
import org.nexus.db.StateDB;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

@Component
public class MerkleRule implements BlockRule {

    private static final Logger logger = LoggerFactory.getLogger(MerkleRule.class);

    /**
     * 账户库不可用的结果前缀。调用方（尤其是 @Async 的区块采纳路径）据此把
     * “存储短时故障”与“区块本身校验失败”分开，前者应重试而不是丢弃区块。
     */
    public static final String ACCOUNT_STORE_UNAVAILABLE_PREFIX = "account store unavailable";

    @Autowired
    AccountDB accountDB;

    @Autowired
    IncubatorDB incubatorDB;

    @Autowired
    RateTable rateTable;

    @Autowired
    NexusChainBlockChain nexusBlockChain;

    @Autowired
    Configuration configuration;

    @Autowired(required = false)
    @Lazy
    StateDB stateDB;

    private static final JSONEncodeDecoder codec = new JSONEncodeDecoder();

    private final boolean validateIncubator;
    private final StateCommitment stateCommitment;
    private final PaymentExecutionKernel paymentExecutionKernel;
    private final ChannelExecutionKernel channelExecutionKernel;
    private final StableCoinExecutionKernel stableCoinExecutionKernel;

    @Autowired
    public MerkleRule(@Value("${node-character}") String character, StateCommitment stateCommitment,
                      PaymentExecutionKernel paymentExecutionKernel,
                      ChannelExecutionKernel channelExecutionKernel,
                      StableCoinExecutionKernel stableCoinExecutionKernel) {
        this.validateIncubator = !character.equals("exchange");
        this.stateCommitment = stateCommitment;
        this.paymentExecutionKernel = paymentExecutionKernel;
        this.channelExecutionKernel = channelExecutionKernel;
        this.stableCoinExecutionKernel = stableCoinExecutionKernel;
    }

    /** Compatibility constructor: stablecoin uses its deterministic default kernel. */
    public MerkleRule(String character, StateCommitment stateCommitment,
                      PaymentExecutionKernel paymentExecutionKernel,
                      ChannelExecutionKernel channelExecutionKernel) {
        this(character, stateCommitment, paymentExecutionKernel, channelExecutionKernel,
                new StableCoinExecutionKernel());
    }

    public MerkleRule(String character, StateCommitment stateCommitment) {
        this(character, stateCommitment, new PaymentExecutionKernel(), new ChannelExecutionKernel());
    }

    /** Compatibility constructor for isolated tests: preserve legacy-only roots. */
    public MerkleRule(String character) {
        this(character, StateCommitment.disabled());
    }

    @Override
    public Result validateBlock(Block block) {
        // 梅克尔根校验
        if (!org.bouncycastle.util.Arrays.areEqual(block.hashMerkleRoot, Block.calculateMerkleRoot(block.body))) {
            return Result.Error("merkle root validate fail " + new String(codec.encodeBlock(block)) + " " + Hex.encodeHexString(block.hashMerkleRoot) + " " + Hex.encodeHexString(Block.calculateMerkleRoot(block.body)));
        }
        try {
            Map<String, Object> merklemap = validateMerkle(
                    block.body, block.nHeight, block.hashPrevBlock);
            List<Account> accountList = (List<Account>) merklemap.get("account");
            List<Incubator> incubatorList = (List<Incubator>) merklemap.get("incubator");
            List<PaymentStateEntry> paymentStates = (List<PaymentStateEntry>) merklemap.getOrDefault("payment", List.of());
            return verifyStateRoots(block, accountList, incubatorList, paymentStates);
        } catch (AccountStoreUnavailableException e) {
            // 不把存储故障降级成普通校验失败；由 PendingBlocksManager 识别并
            // 进入重试队列，避免同步路径静默丢块。
            return Result.Error(ACCOUNT_STORE_UNAVAILABLE_PREFIX + ": " + e.getMessage());
        } catch (IllegalArgumentException e) {
            // 未知类型的状态重放拒绝：返回可区分的明确结果，而不是笼统的
            // "error occurs when validate merle hash"。
            return Result.Error("merkle state replay rejected: " + e.getMessage());
        } catch (RuntimeException | java.io.IOException | DecoderException e) {
            return Result.Error("error occurs when validate merle hash");
        }
    }

    /** Select the legacy or V2 account-state root for this block height. */
    public byte[] calculateStateRoot(List<Account> accounts, long blockHeight) {
        return calculateStateRoot(accounts, List.of(), blockHeight);
    }

    /** Select the legacy, V2, or V3 root for this block height. */
    public byte[] calculateStateRoot(
            List<Account> accounts, List<PaymentStateEntry> paymentStates, long blockHeight) {
        return stateCommitment.calculateMerkleState(accounts, paymentStates, blockHeight);
    }

    /**
     * 重放后状态根校验（PLAN-014 Phase 1 提取）。
     *
     * <p>将重放得到的账户/孵化列表与区块声明的状态根比对。与
     * {@link #validateBlock} 原有内联校验逻辑逐字节等价，行为保持不变；
     * 提取为 public 方法供 {@code StateReplayManager} 在"重放 → 持久化"
     * 之后做二次校验（同步路径的写链前校验可能因本地状态滞后而失败，
     * 重放后的校验才是权威比对）。</p>
     *
     * <p>交易所节点（node-character=exchange）不校验孵化状态根，语义
     * 与 validateBlock 一致。</p>
     */
    public Result verifyStateRoots(Block block, List<Account> accountList, List<Incubator> incubatorList) {
        return verifyStateRoots(block, accountList, incubatorList, List.of());
    }

    public Result verifyStateRoots(Block block, List<Account> accountList, List<Incubator> incubatorList,
                                   List<PaymentStateEntry> paymentStates) {
        byte[] expectedStateRoot = calculateStateRoot(accountList, paymentStates, block.nHeight);
        if (!org.bouncycastle.util.Arrays.areEqual(block.hashMerkleState, expectedStateRoot)) {
            return Result.Error("merkle state validate fail " + new String(codec.encodeBlock(block)) + " " + Hex.encodeHexString(block.hashMerkleState) + " " + Hex.encodeHexString(expectedStateRoot));
        }
        // 交易所不校验孵化状态
        if (!validateIncubator) {
            return Result.SUCCESS;
        }
        if (!org.bouncycastle.util.Arrays.areEqual(block.hashMerkleIncubate, Block.calculateMerkleIncubate(incubatorList))) {
            return Result.Error("merkle incubate validate fail " + new String(codec.encodeBlock(block)) + " " + Hex.encodeHexString(block.hashMerkleIncubate) + " " + Hex.encodeHexString(Block.calculateMerkleIncubate(incubatorList)));
        }
        return Result.SUCCESS;
    }

    /**
     * Test-only replay helper. Production consensus must call the three-argument
     * overload with the exact parent hash; a null parent disables fork-scoped
     * previous-transaction and channel-tip lookups.
     */
    public Map<String, Object> validateMerkle(List<Transaction> transactionList, long nowheight)
            throws InvalidProtocolBufferException, DecoderException {
        return validateMerkle(transactionList, nowheight, null);
    }

    /** Replay against the exact parent fork when parentHash is available. */
    public Map<String, Object> validateMerkle(List<Transaction> transactionList, long nowheight,
            byte[] parentHash) throws InvalidProtocolBufferException, DecoderException {
        Map<String, Account> accmap = new HashMap<>();
        Map<String, Incubator> incumap = new HashMap<>();
        Map<String, PaymentStateEntry> paymentStateMap = new HashMap<>();
        Map<String, Transaction> executedTransactions = new HashMap<>();
        Map<String, Transaction> stablePositionTips = new HashMap<>();
        Map<String, Transaction> channelTips = new HashMap<>();
        long executedFees = 0L;
        Account totalaccount = accountDB.selectaccount(IncubatorAddress.resultpubhash());
        if (totalaccount == null) {
            // 总账户是链上状态的一部分；缺失说明状态未初始化或数据库返回不完整，
            // 不能继续按零余额构造区块。
            throw new IllegalStateException("total account is missing: "
                    + Hex.encodeHexString(IncubatorAddress.resultpubhash()));
        }
        long totalbalance = totalaccount.getBalance();
        boolean isdisplay = false;
        for (Transaction tran : transactionList) {
            Account toaccount;
            if (accmap.containsKey(Hex.encodeHexString(tran.to))) {
                toaccount = accmap.get(Hex.encodeHexString(tran.to));
            } else {
                toaccount = Optional.ofNullable(accountDB.selectaccount(tran.to))
                        .orElse(new Account(nowheight, tran.to, 0, 0, 0, 0, 0));
            }
            switch (tran.type) {
                case 0x00://CoinBase
                    Account cionaccount = UpdateCoinBase(tran, toaccount, nowheight);
                    accmap.put(Hex.encodeHexString(tran.to), cionaccount);
                    break;
                case 0x01://transfer
                    Account fromaccount = new Account();
                    byte[] frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    List<Account> accountList = UpdateTransfer(tran, fromaccount, toaccount, nowheight, frompubhash);
                    accountList.stream().forEach(a -> accmap.put(Hex.encodeHexString(a.getPubkeyHash()), a));
                    break;
                case 0x02://Vote
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    List<Account> list = UpdateVoteAccount(tran, fromaccount, toaccount, nowheight, frompubhash);
                    list.stream().forEach(a -> accmap.put(Hex.encodeHexString(a.getPubkeyHash()), a));
                    break;
                case 0x03://Deposit
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    Account dopaccount = UpdateDepAccount(tran, fromaccount, nowheight);
                    accmap.put(Hex.encodeHexString(frompubhash), dopaccount);
                    break;
                case 0x09://hatch
                    Account hatchaccount = UpdateHatAccount(tran, toaccount, nowheight);
                    accmap.put(Hex.encodeHexString(tran.to), hatchaccount);
                    //分享
                    Incubator hatchincubator = UpdateHatIncuator(tran, nowheight);
                    incumap.put(Hex.encodeHexString(tran.to), hatchincubator);
                    isdisplay = true;
                    totalbalance -= (hatchincubator.getShare_amount() + hatchincubator.getInterest_amount());
                    break;
                case 0x0a:
                case 0x0b://extract
                    Account extractaccount = UpdateExtAccount(tran, toaccount, nowheight);
                    accmap.put(Hex.encodeHexString(tran.to), extractaccount);
                    //孵化状态
                    Incubator incubator = incubatorDB.selectIncubator(tran.payload);
                    if (nowheight > 30800 && nowheight < 40271) {
                        if (Arrays.equals(incubator.getPubkeyhash(), tran.to)) {
                            if (incubator.getShare_pubkeyhash() != null) {
                                if (incumap.containsKey(Hex.encodeHexString(incubator.getShare_pubkeyhash()))) {
                                    incubator = incumap.get(Hex.encodeHexString(incubator.getShare_pubkeyhash()));
                                }
                            }
                        }
                        if (Arrays.equals(incubator.getShare_pubkeyhash(), tran.to)) {
                            if (incumap.containsKey(Hex.encodeHexString(incubator.getPubkeyhash()))) {
                                incubator = incumap.get(Hex.encodeHexString(incubator.getPubkeyhash()));
                            }
                        }
                    }
                    if (nowheight >= 40271) {
                        if (Arrays.equals(incubator.getPubkeyhash(), tran.to)) {
                            if (incubator.getShare_pubkeyhash() != null) {
                                if (incumap.containsKey(Hex.encodeHexString(incubator.getShare_pubkeyhash()))) {
                                    Incubator incubators = incumap.get(Hex.encodeHexString(incubator.getShare_pubkeyhash()));
                                    if (Arrays.equals(incubators.getTxid_issue(), tran.payload)) {
                                        incubator = incubators;
                                    }
                                }
                            }
                        }
                        if (Arrays.equals(incubator.getShare_pubkeyhash(), tran.to)) {
                            if (incumap.containsKey(Hex.encodeHexString(incubator.getPubkeyhash()))) {
                                Incubator incubators = incumap.get(Hex.encodeHexString(incubator.getPubkeyhash()));
                                if (Arrays.equals(incubators.getTxid_issue(), tran.payload)) {
                                    incubator = incubators;
                                }
                            }
                        }
                    }
                    Incubator extrincubator = UpdateExtIncuator(tran, nowheight, incubator);
                    incumap.put(Hex.encodeHexString(tran.to), extrincubator);
                    break;
                case 0x0c://extract cost
                    Account costaccount = UpdateCostAccount(tran, toaccount, nowheight);
                    accmap.put(Hex.encodeHexString(tran.to), costaccount);
                    //孵化状态
                    byte[] playload = tran.payload;//孵化哈希
                    incubator = incubatorDB.selectIncubator(playload);
                    if (nowheight > 30800 && nowheight < 40271) {
                        if (incubator.getShare_pubkeyhash() != null) {
                            if (incumap.containsKey(Hex.encodeHexString(incubator.getShare_pubkeyhash()))) {
                                incubator = incumap.get(Hex.encodeHexString(incubator.getShare_pubkeyhash()));
                            }
                        }
                    }
                    if (nowheight >= 40271) {
                        if (incubator.getShare_pubkeyhash() != null) {
                            if (incumap.containsKey(Hex.encodeHexString(incubator.getShare_pubkeyhash()))) {
                                Incubator incubators = incumap.get(Hex.encodeHexString(incubator.getShare_pubkeyhash()));
                                if (Arrays.equals(incubators.getTxid_issue(), tran.payload)) {
                                    incubator = incubators;
                                }
                            }
                        }
                    }
                    Incubator costIncubator = UpdateCostIncubator(incubator, nowheight);
                    incumap.put(Hex.encodeHexString(tran.to), costIncubator);
                    break;
                case 0x0d://Cancel Vote
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    List<Account> celvotelist = UpdateCancelVote(tran, fromaccount, toaccount, nowheight, frompubhash);
                    celvotelist.stream().forEach(a -> accmap.put(Hex.encodeHexString(a.getPubkeyHash()), a));
                    break;
                case 0x0e://mortgage
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    List<Account> mortgageList = UpdateMortgageAccount(tran, fromaccount, toaccount, nowheight, frompubhash);
                    mortgageList.stream().forEach(a -> accmap.put(Hex.encodeHexString(a.getPubkeyHash()), a));
                    break;
                case 0x0f:
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    List<Account> celMortgageList = UpdateCancelMortgage(tran, fromaccount, toaccount, nowheight, frompubhash);
                    celMortgageList.stream().forEach(a -> accmap.put(Hex.encodeHexString(a.getPubkeyHash()), a));
                    break;
                case 0x10:
                    if (!stateCommitment.isChannelActive(nowheight)) {
                        throw new IllegalArgumentException("channel is not active at height " + nowheight);
                    }
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    PaymentExecutionResult openExecution = channelExecutionKernel.executeChannelOpen(
                            tran, fromaccount, nowheight);
                    openExecution.getAccounts().forEach(account ->
                            accmap.put(Hex.encodeHexString(account.getPubkeyHash()), account));
                    mergePaymentStates(paymentStateMap, openExecution.getPaymentStates());
                    break;
                case 0x11:
                case 0x12:
                    if (!stateCommitment.isChannelActive(nowheight)) {
                        throw new IllegalArgumentException("channel is not active at height " + nowheight);
                    }
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    PaymentExecutionResult channelExecution;
                    if (tran.type == Transaction.Type.CHANNEL_UPDATE.ordinal()) {
                        channelExecution = channelExecutionKernel.executeChannelUpdate(
                                tran, fromaccount,
                                transactionOnParentChain(executedTransactions, parentHash),
                                channelTipLookup(channelTips, parentHash), nowheight);
                    } else {
                        channelExecution = channelExecutionKernel.executeChannelClose(
                                tran, fromaccount,
                                hash -> {
                                    String key = Hex.encodeHexString(hash);
                                    return accmap.containsKey(key) ? accmap.get(key) : accountDB.selectaccount(hash);
                                },
                                transactionOnParentChain(executedTransactions, parentHash),
                                channelTipLookup(channelTips, parentHash), nowheight);
                    }
                    channelExecution.getAccounts().forEach(account ->
                            accmap.put(Hex.encodeHexString(account.getPubkeyHash()), account));
                    mergePaymentStates(paymentStateMap, channelExecution.getPaymentStates());
                    break;
                case 0x13:
                    if (!stateCommitment.isV3Active(nowheight)) {
                        throw new IllegalArgumentException("payment extension is not active at height " + nowheight);
                    }
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    PaymentExecutionResult execution = paymentExecutionKernel.executeBatchTransfer(
                            tran, fromaccount,
                            hash -> {
                                String key = Hex.encodeHexString(hash);
                                return accmap.containsKey(key) ? accmap.get(key) : accountDB.selectaccount(hash);
                            }, nowheight);
                    execution.getAccounts().forEach(account ->
                            accmap.put(Hex.encodeHexString(account.getPubkeyHash()), account));
                    mergePaymentStates(paymentStateMap, execution.getPaymentStates());
                    break;
                case 0x14:
                case 0x15:
                    if (!stateCommitment.isStableCoinActive(nowheight)) {
                        throw new IllegalArgumentException("stablecoin is not active at height " + nowheight);
                    }
                    frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tran.from));
                    if (accmap.containsKey(Hex.encodeHexString(frompubhash))) {
                        fromaccount = accmap.get(Hex.encodeHexString(frompubhash));
                    } else {
                        fromaccount = accountDB.selectaccount(frompubhash);
                    }
                    PaymentExecutionResult stableExecution;
                    if (tran.type == Transaction.Type.MINT_STABLECOIN.ordinal()) {
                        stableExecution = stableCoinExecutionKernel.executeMint(
                                tran, fromaccount,
                                transactionOnParentChain(executedTransactions, parentHash),
                                stableCoinTipLookup(stablePositionTips, parentHash), nowheight);
                    } else {
                        stableExecution = stableCoinExecutionKernel.executeRedeem(
                                tran, fromaccount,
                                transactionOnParentChain(executedTransactions, parentHash),
                                stableCoinTipLookup(stablePositionTips, parentHash), nowheight);
                    }
                    stableExecution.getAccounts().forEach(account ->
                            accmap.put(Hex.encodeHexString(account.getPubkeyHash()), account));
                    mergePaymentStates(paymentStateMap, stableExecution.getPaymentStates());
                    break;
                default:
                    // 未知类型必须显式拒绝（P0 修复，2026-11-06）：此前的静默 no-op
                    // 会让"有交易、无状态变更"的区块通过状态根校验——手续费被计入
                    // coinbase 却不扣款，且状态根只承诺账户 ID+高度，无法发现。
                    throw new IllegalArgumentException("state replay does not support transaction type 0x"
                            + Hex.encodeHexString(new byte[]{(byte) tran.type})
                            + (TransactionCheck.isConsensusEnabledType(tran.type)
                                    ? " (consensus whitelist / replay branch mismatch)"
                                    : " (type not enabled)"));
            }
            executedFees = Math.addExact(executedFees, tran.getFeeExact());
            executedTransactions.put(tran.getHashHexString(), tran);
            recordStableCoinTip(stablePositionTips, tran);
            recordChannelTip(channelTips, tran);
        }
        if (isdisplay) {
            totalaccount.setBalance(totalbalance);
            long nonce = totalaccount.getNonce();
            nonce++;
            totalaccount.setNonce(nonce);
            totalaccount.setBlockHeight(nowheight);
            accmap.put(Hex.encodeHexString(totalaccount.getPubkeyHash()), totalaccount);
        }
        List<Account> accountList = new ArrayList<>();
        List<Incubator> incubatorList = new ArrayList<>();
        for (Map.Entry<String, Account> entry : accmap.entrySet()) {
            accountList.add(entry.getValue());
        }
        for (Map.Entry<String, Incubator> entry : incumap.entrySet()) {
            incubatorList.add(entry.getValue());
        }
        Map<String, Object> result = new HashMap<>();
        result.put("account", accountList);
        result.put("incubator", incubatorList);
        result.put("payment", new ArrayList<>(paymentStateMap.values()));
        result.put("executedFee", executedFees);
        return result;
    }

    private ChannelExecutionKernel.TransactionLookup transactionOnParentChain(
            Map<String, Transaction> executedTransactions, byte[] parentHash) {
        return hash -> {
            Transaction current = executedTransactions.get(Hex.encodeHexString(hash));
            if (current != null) {
                return current;
            }
            return parentHash == null || stateDB == null
                    ? null : stateDB.getTransaction(parentHash, hash);
        };
    }

    private ChannelExecutionKernel.ChannelTipLookup channelTipLookup(
            Map<String, Transaction> channelTips, byte[] parentHash) {
        return channelKey -> {
            Transaction current = channelTips.get(Hex.encodeHexString(channelKey));
            if (current != null) {
                return current;
            }
            return parentHash == null || stateDB == null
                    ? null : stateDB.getLatestChannelTransaction(parentHash, channelKey);
        };
    }

    public static void recordChannelTip(
            Map<String, Transaction> channelTips, Transaction transaction) {
        if (transaction.type == Transaction.Type.CHANNEL_UPDATE.ordinal()
                || transaction.type == Transaction.Type.CHANNEL_CLOSE.ordinal()) {
            channelTips.put(Hex.encodeHexString(transaction.to), transaction);
        }
    }

    private StableCoinExecutionKernel.PositionTipLookup stableCoinTipLookup(
            Map<String, Transaction> stablePositionTips, byte[] parentHash) {
        return (publicKey, positionKey) -> {
            Transaction current = stablePositionTips.get(
                    StableCoinExecutionKernel.positionTipKey(publicKey, positionKey));
            if (current != null) {
                return current;
            }
            if (parentHash != null && stateDB != null) {
                return stateDB.getLatestStableCoinTransaction(parentHash, publicKey, positionKey);
            }
            return null;
        };
    }

    public static void recordStableCoinTip(
            Map<String, Transaction> stablePositionTips, Transaction transaction) {
        if (!transaction.isStableCoinTransaction()) {
            return;
        }
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.fromJson(transaction.payload);
        if (operation.hasPrevious()) {
            stablePositionTips.put(
                    StableCoinExecutionKernel.positionTipKey(transaction.from, transaction.to), transaction);
        }
    }

    private static void mergePaymentStates(
            Map<String, PaymentStateEntry> destination, List<PaymentStateEntry> entries) {
        for (PaymentStateEntry entry : entries) {
            String key = entry.getKind().getCode() + ":" + entry.getId();
            if (entry.getKind() == PaymentStateEntry.Kind.CHANNEL
                    || entry.getKind() == PaymentStateEntry.Kind.POSITION) {
                destination.put(key, entry);
            } else if (destination.putIfAbsent(key, entry) != null) {
                throw new IllegalArgumentException("duplicate payment state entry: " + key);
            }
        }
    }

    private Account UpdateCoinBase(Transaction tran, Account toaccount, long nowheight) {
        long balance = toaccount.getBalance();
        balance += tran.amount;
        toaccount.setBalance(balance);
        toaccount.setBlockHeight(nowheight);
        return toaccount;
    }

    private Account UpdateHatAccount(Transaction tran, Account toaccount, long nowheight) {
        long balance = toaccount.getBalance();
        balance -= tran.amount;
        balance -= tran.getFee();
        toaccount.setBalance(balance);
        long cost = toaccount.getIncubatecost();
        cost += tran.amount;
        toaccount.setIncubatecost(cost);
        toaccount.setBlockHeight(nowheight);
        toaccount.setNonce(tran.nonce);
        return toaccount;
    }

    private Incubator UpdateHatIncuator(Transaction tran, long nowheight) throws InvalidProtocolBufferException, DecoderException {
        byte[] playload = tran.payload;
        HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(playload);
        int days = payloadproto.getType();
        String sharpub = payloadproto.getSharePubkeyHash();
        byte[] share_pubkeyhash = null;
        long share = 0;
        if (sharpub != null && sharpub != "") {
            share_pubkeyhash = Hex.decodeHex(sharpub.toCharArray());
            share = tran.getShare(nowheight, rateTable, days);
        }
        long interest = tran.getInterest(nowheight, rateTable, days);
        Incubator incubator = new Incubator(share_pubkeyhash, tran.to, tran.getHash(), nowheight, tran.amount, interest, share, nowheight, nowheight);
        return incubator;
    }

    private Account UpdateExtAccount(Transaction tran, Account toaccount, long nowheight) {
        long balance = toaccount.getBalance();
        balance += tran.amount;
        balance -= tran.getFee();
        toaccount.setBalance(balance);
        toaccount.setBlockHeight(nowheight);
        toaccount.setNonce(tran.nonce);
        return toaccount;
    }

    public Incubator UpdateExtIncuator(Transaction tran, long nowheight, Incubator incubator) {
        Transaction transaction = nexusBlockChain.getTransaction(tran.payload);
        int days = transaction.getdays();
        String rate = rateTable.selectrate(transaction.height, days);//利率
        if (tran.type == 0x0a) {//interset
            BigDecimal amounbig = BigDecimal.valueOf(transaction.amount);
            BigDecimal ratebig = new BigDecimal(rate);
            long dayinterset = ratebig.multiply(amounbig).longValue();
            long lastheight = incubator.getLast_blockheight_interest();
            if (dayinterset > tran.amount) {
                lastheight += configuration.getDay_count(nowheight);
            } else {
                int extractday = (int) (tran.amount / dayinterset);
                long extractheight = extractday * configuration.getDay_count(nowheight);
                lastheight += extractheight;
            }
            long lastinterset = incubator.getInterest_amount();
            lastinterset -= tran.amount;
            incubator.setHeight(nowheight);
            incubator.setInterest_amount(lastinterset);
            incubator.setLast_blockheight_interest(lastheight);
        } else {//share
            BigDecimal amounbig = BigDecimal.valueOf(transaction.amount);
            BigDecimal ratebig = new BigDecimal(rate);
            BigDecimal onemul = amounbig.multiply(ratebig);
            BigDecimal bl = BigDecimal.valueOf(0.1);
            long dayinterset = onemul.multiply(bl).longValue();
            long lastheight = incubator.getLast_blockheight_share();
            if (dayinterset > tran.amount) {
                lastheight += configuration.getDay_count(nowheight);
            } else {
                int extractday = (int) (tran.amount / dayinterset);
                long extractheight = extractday * configuration.getDay_count(nowheight);
                lastheight += extractheight;
            }
            long lastshare = incubator.getShare_amount();
            lastshare -= tran.amount;
            incubator.setHeight(nowheight);
            incubator.setShare_amount(lastshare);
            incubator.setLast_blockheight_share(lastheight);
        }
        return incubator;
    }

    private List<Account> UpdateTransfer(Transaction tran, Account fromaccount, Account toaccount, long nowheight, byte[] frompubhash) {
        List<Account> list = new ArrayList<>();
        long frombalance = fromaccount.getBalance();
        frombalance -= tran.amount;
        frombalance -= tran.getFee();
        fromaccount.setBalance(frombalance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        if (!Arrays.equals(frompubhash, tran.to)) {
            long tobalance = toaccount.getBalance();
            tobalance += tran.amount;
            toaccount.setBalance(tobalance);
            toaccount.setBlockHeight(nowheight);
            list.add(fromaccount);
            list.add(toaccount);
        } else {//转账from和to相同
            frombalance += tran.amount;
            fromaccount.setBalance(frombalance);
            list.add(fromaccount);
        }
        return list;
    }

    private Account UpdateCostAccount(Transaction tran, Account toaccount, long nowheight) {
        long balance = toaccount.getBalance();
        balance += tran.amount;
        balance -= tran.getFee();
        long cost = toaccount.getIncubatecost();
        cost -= tran.amount;
        toaccount.setBalance(balance);
        toaccount.setBlockHeight(nowheight);
        toaccount.setNonce(tran.nonce);
        toaccount.setIncubatecost(cost);
        return toaccount;
    }

    public Incubator UpdateCostIncubator(Incubator incubator, long nowheight) {
        incubator.setCost(0);
        incubator.setHeight(nowheight);
        return incubator;
    }

    private Account UpdateDepAccount(Transaction tran, Account fromaccount, long nowheight) {
        long balance = fromaccount.getBalance();
        balance -= tran.getFee();
        fromaccount.setBalance(balance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        return fromaccount;
    }

    private List<Account> UpdateVoteAccount(Transaction tran, Account fromaccount, Account toaccount, long nowheight, byte[] frompubhash) {
        List<Account> list = new ArrayList<>();
        long balance = fromaccount.getBalance();
        balance -= tran.amount;
        balance -= tran.getFee();
        fromaccount.setBalance(balance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        if (!Arrays.equals(frompubhash, tran.to)) {
            long vote = toaccount.getVote();
            vote += tran.amount;
            toaccount.setVote(vote);
            toaccount.setBlockHeight(nowheight);
            list.add(fromaccount);
            list.add(toaccount);
        } else {//投票自己投给自己
            long vote = fromaccount.getVote();
            vote += tran.amount;
            fromaccount.setVote(vote);
            list.add(fromaccount);
        }
        return list;
    }

    private List<Account> UpdateMortgageAccount(Transaction tran, Account fromaccount, Account toaccount, long nowheight, byte[] frompubhash) {
        List<Account> list = new ArrayList<>();
        long balance = fromaccount.getBalance();
        balance -= tran.amount;
        balance -= tran.getFee();
        fromaccount.setBalance(balance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        if (!Arrays.equals(frompubhash, tran.to)) {
            long mortgage = toaccount.getMortgage();
            mortgage += tran.amount;
            toaccount.setMortgage(mortgage);
            toaccount.setBlockHeight(nowheight);
            list.add(fromaccount);
            list.add(toaccount);
        } else {//投票自己投给自己
            long mortgage = fromaccount.getMortgage();
            mortgage += tran.amount;
            fromaccount.setMortgage(mortgage);
            list.add(fromaccount);
        }
        return list;
    }

    private List<Account> UpdateCancelVote(Transaction tran, Account fromaccount, Account toaccount, long nowheight, byte[] frompubhash) {
        List<Account> list = new ArrayList<>();
        long balance = fromaccount.getBalance();
        balance -= tran.getFee();
        balance += tran.amount;
        fromaccount.setBalance(balance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        if (Arrays.equals(frompubhash, tran.to)) {//撤回自己投给自己的投票
            long vote = fromaccount.getVote();
            vote -= tran.amount;
            fromaccount.setVote(vote);
            list.add(fromaccount);
        } else {
            long vote = toaccount.getVote();
            vote -= tran.amount;
            toaccount.setVote(vote);
            toaccount.setBlockHeight(nowheight);
            list.add(fromaccount);
            list.add(toaccount);
        }
        return list;
    }

    private List<Account> UpdateCancelMortgage(Transaction tran, Account fromaccount, Account toaccount, long nowheight, byte[] frompubhash) {
        List<Account> list = new ArrayList<>();
        long balance = fromaccount.getBalance();
        balance -= tran.getFee();
        balance += tran.amount;
        fromaccount.setBalance(balance);
        fromaccount.setNonce(tran.nonce);
        fromaccount.setBlockHeight(nowheight);
        if (Arrays.equals(frompubhash, tran.to)) {
            long mortgage = fromaccount.getMortgage();
            mortgage -= tran.amount;
            fromaccount.setMortgage(mortgage);
            list.add(fromaccount);
        } else {
            long mortgage = toaccount.getMortgage();
            mortgage -= tran.amount;
            toaccount.setMortgage(mortgage);
            toaccount.setBlockHeight(nowheight);
            list.add(fromaccount);
            list.add(toaccount);
        }
        return list;
    }

}
