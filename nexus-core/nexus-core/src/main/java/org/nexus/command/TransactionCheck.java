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
package org.nexus.command;

import org.apache.commons.codec.binary.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.nexus.ApiResult.APIResult;
import org.nexus.consensus.pow.EconomicModel;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.incubator.RateTable;
import org.nexus.core.payment.BatchTransferPayload;
import org.nexus.core.payment.ChannelConsensusUpdate;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.StableCoinConsensusOperation;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.core.payment.StablePositionState;
import org.nexus.keystore.util.JsonUtils;
import org.nexus.crypto.ed25519.Ed25519PublicKey;
import org.nexus.db.StateDB;
import org.nexus.encoding.BigEndian;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.keystore.wallet.KeystoreAction;
import org.nexus.protobuf.tcp.command.HatchModel;
import org.nexus.util.Address;
import org.nexus.util.ByteUtil;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;

@Component
public class TransactionCheck {
    private static final Logger logger = LoggerFactory.getLogger(TransactionCheck.class);

    /**
     * 交易 nonce 上界（批次⑥ 加固，2026-10-19）。
     *
     * <p>交易 nonce 必须"严格大于账户当前 nonce"（防重放，见 {@link #TransactionVerify(Transaction, Account, Incubator)}），
     * 但此前无上界——{@code Long.MAX_VALUE} 级 nonce 会把账户钉死为"无法再发送任何交易"
     * （单调递增校验恒真），并让协议内部递增（{@code StateDB.applyIncubate} 的系统账户
     * {@code nonce++}）在边界处回绕为负。上界之下保留 1024 余量，覆盖协议内部递增空间。</p>
     */
    public static final long MAX_TX_NONCE = Long.MAX_VALUE - 1024;

    /**
     * 共识层启用的交易类型白名单（P0 修复，2026-11-06）。
     *
     * <p>只有下列类型在状态重放（{@code MerkleRule#validateMerkle}、{@code PackageMiner}、
     * {@code AccountRule}）中存在"余额校验 + 扣手续费 + 写状态"的完整分支：
     * {@code 0x00–0x03}（coinbase / 转账 / 投票 / 存证）与 {@code 0x09–0x0f}
     * （孵化 / 提取利息与分享 / 提取本金 / 撤回投票 / 抵押 / 撤回抵押）。</p>
     *
     * <p>{@code 0x04–0x08} 与其他支付扩展仍无完整执行分支，必须拒绝。
     * {@code BATCH_TRANSFER} 仅在精确高度的重载中、V3 已激活时额外放行；
     * 这个静态方法仍表示旧类型集合，供旧路径与手续费守恒交叉校验。</p>
     */
    public static boolean isConsensusEnabledType(int type) {
        return (type >= 0x00 && type <= 0x03) || (type >= 0x09 && type <= 0x0f);
    }

    private boolean isBatchTransferActive(int type, long blockHeight) {
        return type == Transaction.Type.BATCH_TRANSFER.ordinal()
                && stateCommitment != null && stateCommitment.isV3Active(blockHeight);
    }

    private boolean isChannelActive(int type, long blockHeight) {
        return type >= Transaction.Type.CHANNEL_OPEN.ordinal()
                && type <= Transaction.Type.CHANNEL_CLOSE.ordinal()
                && stateCommitment != null && stateCommitment.isChannelActive(blockHeight);
    }

    private boolean isStableCoinActive(int type, long blockHeight) {
        return (type == Transaction.Type.MINT_STABLECOIN.ordinal()
                || type == Transaction.Type.REDEEM_STABLECOIN.ordinal())
                && stateCommitment != null && stateCommitment.isStableCoinActive(blockHeight);
    }

    @Autowired
    Configuration configuration;

    @Autowired
    AccountDB accountDB;

    @Autowired
    IncubatorDB incubatorDB;

    @Autowired
    NexusChainBlockChain nexusBlockChain;

    @Autowired
    StateDB stateDB;

    @Autowired
    RateTable rateTable;

    @Autowired
    StateCommitment stateCommitment;

    @Value("${nexus.payment.batch.max-recipients:100}")
    private int maxBatchRecipients = 100;

    @Value("${nexus.payment.batch.max-total-amount:100000000000}")
    private long maxBatchTotalAmount = 100_000_000_000L;

    /** Admission uses the next block height; historical validation must use the exact-height overload. */
    public APIResult TransactionFormatCheck(byte[] transfer) {
        try {
            long nextHeight = 0;
            if (stateDB != null) {
                Block best = stateDB.getBestBlock();
                if (best != null) {
                    nextHeight = Math.addExact(best.nHeight, 1L);
                }
            }
            return TransactionFormatCheck(transfer, nextHeight);
        } catch (RuntimeException e) {
            return APIResult.newFailed("Exception error");
        }
    }

    /** Validate a transaction against the consensus rules active at {@code blockHeight}. */
    public APIResult TransactionFormatCheck(byte[] transfer, long blockHeight) {
        APIResult apiResult = new APIResult();
        try {
            //version
            byte[] version = ByteUtil.bytearraycopy(transfer, 0, 1);
            if (version[0] != 0x01) {
                apiResult.setCode(5000);
                apiResult.setMessage("Version number error");
                return apiResult;
            }
            //sha3-256
            byte[] transha = ByteUtil.bytearraycopy(transfer, 1, 32);
            byte[] tranlast = ByteUtil.bytearraycopy(transfer, 33, transfer.length - 33);
            byte[] trannew = ByteUtil.prepend(tranlast, version[0]);
            if (!Arrays.equals(transha, SHA3Utility.keccak256(trannew))) {
                apiResult.setCode(5000);
                apiResult.setMessage("The transaction hash check error");
                return apiResult;
            }
            //type
            byte[] type = ByteUtil.bytearraycopy(tranlast, 0, 1);
            tranlast = ByteUtil.bytearraycopy(tranlast, 1, tranlast.length - 1);
            //nonce
            byte[] noncebyte = ByteUtil.bytearraycopy(tranlast, 0, 8);
            long nonce = BigEndian.decodeUint64(noncebyte);
            tranlast = ByteUtil.bytearraycopy(tranlast, 8, tranlast.length - 8);
            //frompubkey
            byte[] frompubkey = ByteUtil.bytearraycopy(tranlast, 0, 32);
            byte[] frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(frompubkey));
            tranlast = ByteUtil.bytearraycopy(tranlast, 32, tranlast.length - 32);
            //gasPrice
            byte[] gasbyte = ByteUtil.bytearraycopy(tranlast, 0, 8);
            long gasPrice = BigEndian.decodeUint64(gasbyte);
            //gas
            long gas = 0;
            // 共识门禁（P0 修复，2026-11-06）：显式白名单取代旧的 15>=type>=0 区间判断。
            // 旧类型保持原白名单。BATCH_TRANSFER 只有在调用方给出的精确高度
            // 已激活 V3 时放行；其余扩展类型仍一律拒绝。无参 RPC 路径传下一区块
            // 高度，AccountRule 传被验证区块自身高度，禁止用当前高度追溯改写历史。
            if (isConsensusEnabledType(type[0]) || isBatchTransferActive(type[0], blockHeight)
                    || isChannelActive(type[0], blockHeight)
                    || isStableCoinActive(type[0], blockHeight)) {
                gas = Transaction.GAS_TABLE[type[0]];
            } else {
                apiResult.setCode(5000);
                apiResult.setMessage("Transaction type not enabled: 0x"
                        + Hex.encodeHexString(type) + " (Type check error)");
                return apiResult;
            }
            //fee
            if ((gasPrice * gas) < configuration.getMin_procedurefee()) {
                apiResult.setCode(5000);
                apiResult.setMessage("Less than minimum handling charge");
                return apiResult;
            }
            tranlast = ByteUtil.bytearraycopy(tranlast, 8, tranlast.length - 8);
            //amount
            byte[] amountbyte = ByteUtil.bytearraycopy(tranlast, 0, 8);
            long amount = ByteUtil.byteArrayToLong(amountbyte);
            if (amount < 0) {
                apiResult.setCode(5000);
                apiResult.setMessage("The amount cannot be negative");
                return apiResult;
            }
            if (type[0] == Transaction.Type.CHANNEL_OPEN.ordinal() && amount <= 0) {
                apiResult.setCode(5000);
                apiResult.setMessage("Channel open amount must be positive");
                return apiResult;
            }
            if ((type[0] == Transaction.Type.CHANNEL_UPDATE.ordinal()
                    || type[0] == Transaction.Type.CHANNEL_CLOSE.ordinal()) && amount != 0) {
                apiResult.setCode(5000);
                apiResult.setMessage("Channel update/close amount must be zero");
                return apiResult;
            }
            if ((type[0] == Transaction.Type.MINT_STABLECOIN.ordinal()
                    || type[0] == Transaction.Type.REDEEM_STABLECOIN.ordinal()) && amount <= 0) {
                apiResult.setCode(5000);
                apiResult.setMessage("Stablecoin mint/redeem amount must be positive");
                return apiResult;
            }
            if (amount == 0 && (type[0] == Transaction.Type.VOTE.ordinal() || type[0] == Transaction.Type.MORTGAGE.ordinal())) {
                apiResult.setCode(5000);
                apiResult.setMessage("The amount cannot be zero");
                return apiResult;
            }
            tranlast = ByteUtil.bytearraycopy(tranlast, 8, tranlast.length - 8);
            //sig
            byte[] sigdate = ByteUtil.bytearraycopy(tranlast, 0, 64);
            tranlast = ByteUtil.bytearraycopy(tranlast, 64, tranlast.length - 64);
            //topubkeyhash
            byte[] topubkeyhash = ByteUtil.bytearraycopy(tranlast, 0, 20);
            if (type[0] == 0x09 || type[0] == 0x0a || type[0] == 0x0b || type[0] == 0x0c || type[0] == 0x0e || type[0] == 0x0f) {
                if (!Arrays.equals(frompubhash, topubkeyhash)) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("From and To are different");
                    return apiResult;
                }
            }
            //fromaddress
            boolean verifyfrom = (KeystoreAction.verifyAddress(KeystoreAction.pubkeyHashToAddress(frompubhash, (byte) 0x01)) == 0);
            if (!verifyfrom) {
                apiResult.setCode(5000);
                apiResult.setMessage("From format check error");
                return apiResult;
            }
            //toaddress
            if (type[0] == 0x03) {//存证
                if (!Arrays.equals(new byte[20], topubkeyhash)) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("The depository transaction to is not empty");
                    return apiResult;
                }
            } else {//非存证
                boolean verifyto = (KeystoreAction.verifyAddress(KeystoreAction.pubkeyHashToAddress(topubkeyhash, (byte) 0x01)) == 0);
                if (!verifyto) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("To format check error");
                    return apiResult;
                }
            }
            tranlast = ByteUtil.bytearraycopy(tranlast, 20, tranlast.length - 20);
            //bytelength
            byte[] date = ByteUtil.bytearraycopy(tranlast, 0, 4);
            int length = ByteUtil.byteArrayToInt(date);
            if (type[0] != 0x01 && type[0] != 0x02 && type[0] != Transaction.Type.MORTGAGE.ordinal()) {//转账、投票,抵押, 没有payload
                if (length == 0) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Payload cannot be empty");
                    return apiResult;
                }
            }
            if (length > 0) {
                tranlast = ByteUtil.bytearraycopy(tranlast, 4, tranlast.length - 4);
                byte[] Payload = ByteUtil.bytearraycopy(tranlast, 0, length);
                if (type[0] == Transaction.Type.BATCH_TRANSFER.ordinal()) {
                    try {
                        List<BatchTransferPayload.TransferItem> items = BatchTransferPayload.parse(Payload);
                        BatchTransferPayload.validate(items, maxBatchRecipients, maxBatchTotalAmount);
                        if (amount != BatchTransferPayload.getTotalAmount(items)) {
                            apiResult.setCode(5000);
                            apiResult.setMessage("Batch amount does not match payload total");
                            return apiResult;
                        }
                        for (BatchTransferPayload.TransferItem item : items) {
                            if (KeystoreAction.verifyAddress(item.getAddress()) != 0) {
                                apiResult.setCode(5000);
                                apiResult.setMessage("Batch recipient format check error");
                                return apiResult;
                            }
                        }
                    } catch (RuntimeException e) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Batch payload check error: " + e.getMessage());
                        return apiResult;
                    }
                } else if (type[0] >= Transaction.Type.CHANNEL_OPEN.ordinal()
                        && type[0] <= Transaction.Type.CHANNEL_CLOSE.ordinal()) {
                    try {
                        if (type[0] == Transaction.Type.CHANNEL_OPEN.ordinal()) {
                            long lockTime = JsonUtils.readTree(new String(Payload,
                                    java.nio.charset.StandardCharsets.UTF_8))
                                    .path("lockTimeBlocks").asLong(-1);
                            if (lockTime < 0) {
                                apiResult.setCode(5000);
                                apiResult.setMessage("lockTimeBlocks must be non-negative");
                                return apiResult;
                            }
                        } else {
                            ChannelConsensusUpdate update = ChannelConsensusUpdate.fromJson(Payload);
                            update.verifySignatures();
                            if (!Arrays.equals(topubkeyhash,
                                    ChannelExecutionKernel.channelKey(update.getChannelId()))) {
                                apiResult.setCode(5000);
                                apiResult.setMessage("Channel update/close must address its channel key");
                                return apiResult;
                            }
                        }
                    } catch (RuntimeException e) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Channel payload check error: " + e.getMessage());
                        return apiResult;
                    }
                } else if (type[0] == Transaction.Type.MINT_STABLECOIN.ordinal()
                        || type[0] == Transaction.Type.REDEEM_STABLECOIN.ordinal()) {
                    try {
                        StableCoinConsensusOperation operation =
                                StableCoinConsensusOperation.fromJson(Payload);
                        StableCoinConsensusOperation.OperationType expected =
                                type[0] == Transaction.Type.MINT_STABLECOIN.ordinal()
                                        ? StableCoinConsensusOperation.OperationType.MINT
                                        : StableCoinConsensusOperation.OperationType.REDEEM;
                        if (operation.getOperationType() != expected) {
                            throw new IllegalArgumentException("operationType does not match transaction type");
                        }
                        byte[] expectedRecipient = operation.hasPrevious()
                                ? StableCoinExecutionKernel.positionKey(operation.getPositionId())
                                : new byte[20];
                        if (!Arrays.equals(topubkeyhash, expectedRecipient)) {
                            throw new IllegalArgumentException(
                                    "stablecoin recipient does not match initial mint or position key");
                        }
                        if (expected == StableCoinConsensusOperation.OperationType.MINT
                                && !operation.hasPrevious()) {
                            StablePositionState.open(frompubhash, operation.getCollateral(), amount, 0);
                        }
                    } catch (RuntimeException e) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Stablecoin payload check error: " + e.getMessage());
                        return apiResult;
                    }
                }
                date = ByteUtil.merge(date, Payload);
            }
            //sigcheck
            byte[] nullsig = new byte[64];
            byte[] nosig = ByteUtil.merge(version, type, noncebyte, frompubkey, gasbyte, amountbyte, nullsig, topubkeyhash, date);
            Ed25519PublicKey ed25519PublicKey = new Ed25519PublicKey(frompubkey);
            boolean result = ed25519PublicKey.verify(nosig, sigdate);
            if (!result) {
                apiResult.setCode(5000);
                apiResult.setMessage("Signature check error");
                return apiResult;
            }
            apiResult.setCode(2000);
            apiResult.setMessage("SUCCESS");
            Transaction transaction = Transaction.fromRPCBytes(transfer);
            apiResult.setData(transaction);
            return apiResult;
        } catch (RuntimeException e) {
            apiResult.setCode(5000);
            apiResult.setMessage("Exception error");
            return apiResult;
        }
    }

    public APIResult TransactionVerify(Transaction transaction, Account account, Incubator incubator) {
        APIResult apiResult = new APIResult();
        try {
            byte[] frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from));
            //nonce
            long trannonce = transaction.nonce;
            long nownonce;
//            if (account == null) {
//                nownonce = accountDB.getNonce(frompubhash);
//            } else {
            nownonce = account.getNonce();
//            }
            if (nownonce >= trannonce) {
                apiResult.setCode(5000);
                apiResult.setMessage("Nonce is too small");
                return apiResult;
            }
            // 批次⑥ 加固：nonce 上界（防无界跳变钉死账户 + 内部递增边界回绕）
            if (trannonce > MAX_TX_NONCE) {
                apiResult.setCode(5000);
                apiResult.setMessage("Nonce out of range");
                return apiResult;
            }
            //type
            int type = transaction.type;
            //balance
            long tranbalance = transaction.amount;
            if (account != null) {
                long nowbalance = account.getBalance();
                if (type == 0x01 || type == 0x09) {
                    if ((tranbalance + transaction.getFee()) > nowbalance) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Not sufficient funds");
                        return apiResult;
                    }
                } else if (type == 0x03 || type == 0x0a || type == 0x0b || type == 0x0c || type == 0x0d || type == 0x0f) {
                    if (transaction.getFee() > nowbalance) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Not sufficient funds");
                        return apiResult;
                    }
                    if (type == 0x03) {
                        if (transaction.amount != 0) {
                            apiResult.setCode(5000);
                            apiResult.setMessage("the amount of deposit must be zero");
                            return apiResult;
                        }
                    }
                } else if (type == 0x02 || type == 0x0e) {//vote、mortgage
                    if ((tranbalance + transaction.getFee()) > nowbalance) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Not sufficient funds");
                        return apiResult;
                    }
                    //求余
                    long remainder = tranbalance % EconomicModel.NEX;
                    if (remainder != 0) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("The amount must be an integer");
                        return apiResult;
                    }
                } else if (type == Transaction.Type.MINT_STABLECOIN.ordinal()) {
                    StableCoinConsensusOperation operation =
                            StableCoinConsensusOperation.fromJson(transaction.payload);
                    long required = Math.addExact(operation.getCollateral(), transaction.getFeeExact());
                    if (required > nowbalance) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Not sufficient funds for stablecoin collateral and fee");
                        return apiResult;
                    }
                } else if (type == Transaction.Type.REDEEM_STABLECOIN.ordinal()
                        && transaction.getFeeExact() > nowbalance) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Not sufficient funds for stablecoin redeem fee");
                    return apiResult;
                }
            }
            //payload
            byte[] payload = transaction.payload;
            if (payload != null) {
                return PayloadCheck(payload, type, transaction.amount, frompubhash, transaction.to, incubator);
            }
        } catch (RuntimeException e) {
            apiResult.setCode(5000);
            apiResult.setMessage("Exception error");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    public APIResult PayloadCheck(byte[] payload, int type, long amount, byte[] frompubhash, byte[] topubkeyhash, Incubator incubator) {
        APIResult apiResult = new APIResult();
        switch (type) {
            case 0x09://孵化器
                apiResult = CheckHatch(amount, payload, topubkeyhash);
                break;
            case 0x0a:
            case 0x0b://提取利息、提取分享收益
                apiResult = CheckInterAndShare(type, amount, payload, incubator, topubkeyhash);
                break;
            case 0x03://存证
                apiResult = CheckDeposit(payload);
                break;
            case 0x0c://提取本金
                apiResult = CheckCost(amount, payload, incubator, topubkeyhash);
                break;
            case 0x0d://撤回投票
                apiResult = CheckRecallVote(amount, payload, frompubhash, topubkeyhash);
                break;
            case 0x0f://撤回抵押
                apiResult = CheckRecallMortgage(amount, payload, frompubhash);
                break;
            case 0x14:
            case 0x15:
                try {
                    StableCoinConsensusOperation operation =
                            StableCoinConsensusOperation.fromJson(payload);
                    StableCoinConsensusOperation.OperationType expected = type == 0x14
                            ? StableCoinConsensusOperation.OperationType.MINT
                            : StableCoinConsensusOperation.OperationType.REDEEM;
                    if (operation.getOperationType() != expected) {
                        throw new IllegalArgumentException("operationType does not match transaction type");
                    }
                    apiResult.setCode(2000);
                    apiResult.setMessage("SUCCESS");
                } catch (RuntimeException e) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Stablecoin payload check error");
                }
                break;
        }
        return apiResult;
    }


    private APIResult CheckHatch(long amount, byte[] payload, byte[] topubkeyhash) {
        APIResult apiResult = new APIResult();
        try {
            //本金校验
            if (amount < 30000000000L) {
                apiResult.setCode(5000);
                apiResult.setMessage("Minimum incubation amount: 300nexus");
                return apiResult;
            }
            HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(payload);
            int days = payloadproto.getType();
            if (days != 120 && days != 365) {
                apiResult.setCode(5000);
                apiResult.setMessage("Abnormal incubation days");
                return apiResult;
            }
            long nowheight = stateDB.getBestBlock().nHeight;
            String nowrate = rateTable.selectrate(nowheight, days);
            //利息和分享收益
            BigDecimal amountbig = BigDecimal.valueOf(amount);
            BigDecimal ratebig = new BigDecimal(nowrate);
            BigDecimal onemut = amountbig.multiply(ratebig);
            BigDecimal daysbig = BigDecimal.valueOf(days);
            long interest = onemut.multiply(daysbig).longValue();
            String sharpub = payloadproto.getSharePubkeyHash();
            byte[] sharbyte = Hex.decodeHex(sharpub);
            if (Arrays.equals(sharbyte, topubkeyhash)) {
                apiResult.setCode(5000);
                apiResult.setMessage("You cannot promote yourself as a sharer");
                return apiResult;
            }
            if (sharpub != null && sharpub != "") {
                if (Hex.decodeHex(sharpub.toCharArray()).length != 20) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Sharer format error");
                    return apiResult;
                } else {
                    long sharIncome = (long) (interest * 0.1);
                    interest = interest + sharIncome;
                }
            }
            //查询总地址余额
            long total = accountDB.getBalance(IncubatorAddress.resultpubhash());
            if (total < interest) {
                apiResult.setCode(5000);
                apiResult.setMessage("The incubation amount is paid out");
                return apiResult;
            }
        } catch (RuntimeException | java.io.IOException | org.apache.commons.codec.DecoderException e) {
            apiResult.setCode(5000);
            apiResult.setMessage("Exception error");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    private APIResult CheckInterAndShare(int type, long amount, byte[] payload, Incubator incubator, byte[] topubkeyhash) {
        APIResult apiResult = new APIResult();
        try {
            if (payload.length != 32) {//事务哈希
                apiResult.setCode(5000);
                apiResult.setMessage("Incorrect transaction hash format");
                return apiResult;
            }
            Transaction transaction = nexusBlockChain.getTransaction(payload);
            if (transaction == null) {
                apiResult.setCode(5000);
                apiResult.setMessage("The initial incubation transaction could not be queried");
                return apiResult;
            }
            byte[] tranpayload = transaction.payload;
            HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(tranpayload);
            int days = payloadproto.getType();
            String rate = rateTable.selectrate(transaction.height, days);
            long capital = transaction.amount;
            BigDecimal capitalbig = BigDecimal.valueOf(capital);
            BigDecimal ratebig = new BigDecimal(rate);
            BigDecimal totalratebig = capitalbig.multiply(ratebig);
            if (incubator == null) {
                apiResult.setCode(5000);
                apiResult.setMessage("Unable to query incubation status");
                return apiResult;
            }
            //每天可提取
            long totalrate = totalratebig.longValue();
            if (totalrate == 0) {
                apiResult.setCode(5000);
                apiResult.setMessage("No amount can be withdrawn per day");
                return apiResult;
            }
            //最后提取时间
            long inheight = 0;
            long nowincub = 0;
            if (type == 0x0b) {//提取分享收益
                if (!Arrays.equals(topubkeyhash, incubator.getShare_pubkeyhash())) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("The account is inconsistent with the hatcher-sharing user");
                    return apiResult;
                }
                if (incubator.getShare_amount() == 0 || incubator.getShare_amount() < amount) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("The sharing income cannot be withdrawn or is greater than the amount that can be withdrawn");
                    return apiResult;
                }
                BigDecimal bl = BigDecimal.valueOf(0.1);
                BigDecimal b2 = BigDecimal.valueOf(totalrate);
                BigDecimal totalratebigs = b2.multiply(bl);
                totalrate = totalratebigs.longValue();
                inheight = incubator.getLast_blockheight_share();
                nowincub = incubator.getShare_amount();
            } else {//提取利息
                if (!Arrays.equals(topubkeyhash, incubator.getPubkeyhash())) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("The account is inconsistent with the incubator user");
                    return apiResult;
                }
                if (incubator.getInterest_amount() == 0 || incubator.getInterest_amount() < amount) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Interest income cannot be withdrawn or is greater than the amount that can be withdrawn");
                    return apiResult;
                }
                inheight = incubator.getLast_blockheight_interest();
                nowincub = incubator.getInterest_amount();
            }
            if (totalrate > amount) {//amount小于最小每天可提取
                if (nowincub < totalrate) {
                    if (amount != nowincub) {
                        apiResult.setCode(5000);
                        apiResult.setMessage("Abnormal withdrawal amount");
                        return apiResult;
                    }
                } else if (nowincub == totalrate) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Abnormal withdrawal amount");
                    return apiResult;
                } else {
                    if (transaction.height > 40000) {
                        long muls = (long) (nowincub % totalrate);
                        if (muls != 0) {//数据不对
                            long syamount = muls;
                            if (syamount != amount) {
                                apiResult.setCode(5000);
                                apiResult.setMessage("Abnormal withdrawal amount");
                                return apiResult;
                            }
                        } else {
                            apiResult.setCode(5000);
                            apiResult.setMessage("Abnormal withdrawal amount");
                            return apiResult;
                        }
                    }
                }
            } else {
                //天数
                long remainder = (long) (amount % totalrate);
                if (remainder != 0) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("The withdrawal amount is not a multiple of the daily withdrawal amount");
                    return apiResult;
                }
                int mul = (int) (amount / totalrate);
                if (mul == 0) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("Cannot extract, still less than a day");
                    return apiResult;
                }
                long nowheight = stateDB.getBestBlock().nHeight;
                int blockcount = mul * configuration.getDay_count(nowheight);
                if ((inheight + blockcount) > nowheight) {
                    apiResult.setCode(5000);
                    apiResult.setMessage("In excess of the amount available");
                    return apiResult;
                }
            }
        } catch (RuntimeException | java.io.IOException e) {
            apiResult.setCode(5000);
            apiResult.setMessage("Exception error");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    private APIResult CheckDeposit(byte[] payload) {
        APIResult apiResult = new APIResult();
        if (payload.length > 1000) {
            apiResult.setCode(5000);
            apiResult.setMessage("Memory cannot exceed 1000 bytes");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    private APIResult CheckCost(long amount, byte[] payload, Incubator incubator, byte[] topubkeyhash) {
        APIResult apiResult = new APIResult();
        if (payload.length != 32) {//事务哈希
            apiResult.setCode(5000);
            apiResult.setMessage("Incubate transaction format errors");
            return apiResult;
        }
        if (incubator == null) {
            apiResult.setCode(5000);
            apiResult.setMessage("Unable to query incubation status");
            return apiResult;
        }
        if (!Arrays.equals(incubator.getPubkeyhash(), topubkeyhash)) {
            apiResult.setCode(5000);
            apiResult.setMessage("This hatch is not yours, you can't get the principal out");
            return apiResult;
        }
        if (incubator.getInterest_amount() != 0 || incubator.getCost() == 0) {
            apiResult.setCode(5000);
            apiResult.setMessage("The incubation principal has been withdrawn or the interest has not yet been withdrawn");
            return apiResult;
        }
        if (amount != incubator.getCost() || amount == 0) {
            apiResult.setCode(5000);
            apiResult.setMessage("Wrong amount of principal withdrawal");
            return apiResult;
        }
        Account account = accountDB.selectaccount(topubkeyhash);
        if (account.getIncubatecost() < 0 || account.getIncubatecost() < amount) {
            apiResult.setCode(5000);
            apiResult.setMessage("The withdrawal amount is incorrect");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    private APIResult CheckRecallVote(long amount, byte[] payload, byte[] frompubkeyhash, byte[] topubkeyhash) {
        APIResult apiResult = new APIResult();
        if (payload.length != 32) {//投票事务哈希
            apiResult.setCode(5000);
            apiResult.setMessage("The voting transaction payload was incorrectly formatted");
            return apiResult;
        }
        boolean hasvote = accountDB.hasExitVote(payload);
        if (!hasvote) {
            apiResult.setCode(5000);
            apiResult.setMessage("The vote has been withdrawn");
            return apiResult;
        }
        Transaction transaction = nexusBlockChain.getTransaction(payload);
        if (transaction == null) {
            apiResult.setCode(5000);
            apiResult.setMessage("Unable to get vote transaction");
            return apiResult;
        }
        if (transaction.type != Transaction.Type.VOTE.ordinal()) {
            apiResult.setCode(5000);
            apiResult.setMessage("The type of withdrawal is not a vote");
            return apiResult;
        }
        byte[] tranfrom = RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from));
        if (!Arrays.equals(tranfrom, frompubkeyhash) || !Arrays.equals(transaction.to, topubkeyhash)) {
            apiResult.setCode(5000);
            apiResult.setMessage("You have to withdraw your vote");
            return apiResult;
        }
        if (transaction.amount != amount) {
            apiResult.setCode(5000);
            apiResult.setMessage("The number of votes is not correct");
            return apiResult;
        }
        Account account = accountDB.selectaccount(transaction.to);
        if (account == null) {
            apiResult.setCode(5000);
            apiResult.setMessage("Unable to withdraw");
            return apiResult;

        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }


    private APIResult CheckRecallMortgage(long amount, byte[] payload, byte[] topubkeyhash) {
        APIResult apiResult = new APIResult();
        if (payload.length == 0) {
            return APIResult.newFailResult(5000, "recall mortgage payload cannot null");
        }
        if (payload.length != 32) {//抵押事务哈希
            apiResult.setCode(5000);
            apiResult.setMessage("The mortgage transaction payload was incorrectly formatted");
            return apiResult;
        }
        boolean hasmortgage = accountDB.hasExitMortgage(payload);
        if (!hasmortgage) {
            apiResult.setCode(5000);
            apiResult.setMessage("The mortgage has been withdrawn");
            return apiResult;
        }
        Transaction transaction = nexusBlockChain.getTransaction(payload);
        if (transaction == null) {
            apiResult.setCode(5000);
            apiResult.setMessage("Unable to get mortgage transaction");
            return apiResult;
        }
        if (transaction.type != Transaction.Type.MORTGAGE.ordinal()) {
            apiResult.setCode(5000);
            apiResult.setMessage("The type of withdrawal is not mortgage");
            return apiResult;
        }
        if (!Arrays.equals(transaction.to, topubkeyhash)) {
            apiResult.setCode(5000);
            apiResult.setMessage("You have to withdraw your mortgage");
            return apiResult;
        }
        if (transaction.amount != amount) {
            apiResult.setCode(5000);
            apiResult.setMessage("The number of mortgage is not correct");
            return apiResult;
        }
        Account account = accountDB.selectaccount(topubkeyhash);
        if (account == null) {
            apiResult.setCode(5000);
            apiResult.setMessage("Unable to withdraw");
            return apiResult;
        }
        if (account.getMortgage() < amount) {
            apiResult.setCode(5000);
            apiResult.setMessage("The withdrawal amount is incorrect");
            return apiResult;
        }
        apiResult.setCode(2000);
        apiResult.setMessage("SUCCESS");
        return apiResult;
    }

    public boolean checkoutPool(Transaction t, Incubator incubator) {
        Account account = accountDB.selectaccount(Address.publicKeyToHash(t.from));
        if (account == null) {
            return false;
        }
        APIResult apiResult = TransactionVerify(t, account, incubator);
        if (apiResult.getCode() == 5000) {
            logger.info("Queued to Pending, memory pool check error, tx:" + t.getHashHexString() + ", " + apiResult.getMessage());
            return false;
        }
        return true;
    }
}

