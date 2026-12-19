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

import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Value;
import org.nexus.ApiResult.APIResult;
import org.nexus.command.Configuration;
import org.nexus.command.TransactionCheck;
import org.nexus.consensus.pow.PackageMiner;
import org.nexus.core.Block;
import org.nexus.core.WhitelistTransaction;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.incubator.RateTable;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.PaymentExecutionKernel;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.pool.PeningTransPool;

import java.util.*;

import static org.nexus.core.account.Transaction.Type.EXIT_MORTGAGE;
import static org.nexus.core.account.Transaction.Type.EXIT_VOTE;

// 账户规则校验
// 1. 一个区块内一个只能有一个 from 的事务
// 2. nonce 校验
@Component
public class AccountRule implements BlockRule {
    static final Base64.Encoder encoder = Base64.getEncoder();

    @Autowired
    NexusChainBlockChain nexusBlockChain;

    @Autowired
    Configuration configuration;

    @Autowired
    AccountDB accountDB;

    @Autowired
    IncubatorDB incubatorDB;

    @Autowired
    RateTable rateTable;

    @Autowired
    PeningTransPool peningTransPool;

    @Autowired
    StateDB stateDB;

    @Autowired
    TransactionCheck transactionCheck;

    @Autowired
    PackageMiner packageMiner;

    @Autowired
    WhitelistTransaction whitelistTransaction;

    @Autowired
    PaymentExecutionKernel paymentExecutionKernel;

    @Autowired
    ChannelExecutionKernel channelExecutionKernel;

    @Autowired
    StableCoinExecutionKernel stableCoinExecutionKernel;

    @Autowired
    StateCommitment stateCommitment;

    private boolean validateIncubator;

    @Override
    public Result validateBlock(Block block) {
        byte[] parenthash = block.hashPrevBlock;
        List<byte[]> pubhashlist = block.getFromsPublicKeyHash();
        Map<String, AccountState> map = stateDB.getAccounts(parenthash, pubhashlist);
        if (map == null) {
            return Result.Error("get accounts from database failed");
        }
        Map<String, Transaction> executedTransactions = new HashMap<>();
        Map<String, Transaction> stablePositionTips = new HashMap<>();
        Map<String, Transaction> channelTips = new HashMap<>();
        Set<String> payloads = new HashSet<>();

        // 一个区块内同一个投票或者抵押只能被撤回一次
        for (Transaction t : block.body) {
            if (
                    t.type != EXIT_VOTE.ordinal() &&
                            t.type != Transaction.Type.EXIT_MORTGAGE.ordinal() || t.payload == null
            ) {
                continue;
            }
            String k = Hex.encodeHexString(t.payload);
            if (payloads.contains(k)) {
                return Result.Error(k + " exit vote or mortgage more than once");
            }
            payloads.add(k);
        }
        List<Transaction> transactionList = new ArrayList<>();
        if (block.nHeight > 0) {
            for (Transaction tx : block.body) {
                if (whitelistTransaction.IsUnchecked(tx.getHashHexString())) {
                    continue;
                }
                byte[] pubkeyhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(tx.from));
                String publichash = Hex.encodeHexString(pubkeyhash);
                // exchange 节点(validateIncubator=false)跳过孵化器交易撤回检查，
                // 但仍执行后续基本格式校验和账户更新，避免跳过全部验证
                if (validateIncubator) {
                    switch (Transaction.Type.values()[tx.type]) {
                        case EXIT_VOTE: {
                            // 投票没有撤回过
                            if (stateDB.hasPayload(block.hashPrevBlock, EXIT_VOTE.ordinal(), tx.payload)) {
                                peningTransPool.removeOne(publichash, tx.nonce);
                                return Result.Error("the vote transaction " + Hex.encodeHexString(tx.payload) + " had been exited");
                            }
                            break;
                        }
                        case EXIT_MORTGAGE: {
                            // 抵押没有撤回过
                            if (stateDB.hasPayload(block.hashPrevBlock, EXIT_MORTGAGE.ordinal(), tx.payload)) {
                                peningTransPool.removeOne(publichash, tx.nonce);
                                return Result.Error("the mortgage transaction " + Hex.encodeHexString(tx.payload) + " had been exited");
                            }
                            break;
                        }
                        case EXTRACT_COST: {
                            //本金没有被撤回过
                            if (stateDB.hasPayload(block.hashPrevBlock, Transaction.Type.EXTRACT_COST.ordinal(), tx.payload)) {
                                peningTransPool.removeOne(publichash, tx.nonce);
                                return Result.Error("the incubate transaction " + Hex.encodeHexString(tx.payload) + " had been exited");
                            }
                            break;
                        }
                    }
                }
                // 校验事务
                if (tx.type != Transaction.Type.COINBASE.ordinal()) {
                    //校验格式
                    APIResult apiResult = transactionCheck.TransactionFormatCheck(tx.toRPCBytes(), block.nHeight);
                    if (apiResult.getCode() == 5000) {
                        peningTransPool.removeOne(publichash, tx.nonce);
                        return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ":" + apiResult.getMessage());
                    }
                    AccountState accountState;
                    if (map.containsKey(publichash)) {
                        accountState = map.get(publichash);
                    } else {
                        peningTransPool.removeOne(publichash, tx.nonce);
                        return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ": Cannot query the account for the from ");
                    }
                    Account account = accountState.getAccount();
                    Map<String, Incubator> interestMap = null;
                    if (tx.type == 0x0a || tx.type == 0x0c) {
                        interestMap = accountState.getInterestMap();
                    } else if (tx.type == 0x0b) {
                        interestMap = accountState.getShareMap();
                    }
                    Incubator forkincubator = null;
                    if (interestMap != null) {
                        forkincubator = interestMap.get(Hex.encodeHexString(tx.payload));
                    }
                    //数据校验
                    apiResult = transactionCheck.TransactionVerify(tx, account, forkincubator);
                    if (apiResult.getCode() == 5000) {
                        peningTransPool.removeOne(publichash, tx.nonce);
                        return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ":" + apiResult.getMessage());
                    }
                    //更新Account账户
                    if (tx.type == Transaction.Type.TRANSFER.ordinal()
                            || tx.type == Transaction.Type.VOTE.ordinal() || tx.type == Transaction.Type.MORTGAGE.ordinal()) {//转账、投票
                        AccountState toaccountState = null;
                        Account toaccount;
                        String tohash = Hex.encodeHexString(tx.to);
                        if (map.containsKey(tohash)) {
                            toaccountState = map.get(tohash);
                            toaccount = toaccountState.getAccount();
                        } else {
                            toaccount = new Account(0, tx.to, 0, 0, 0, 0, 0);
                            toaccountState = new AccountState(toaccount, new HashMap<>(), new HashMap<>());
                        }
                        Map<String, Account> mapaccount = null;
                        if (tx.type == 1) {
                            mapaccount = packageMiner.updateTransfer(account, toaccount, tx);
                        } else if (tx.type == 2) {
                            mapaccount = packageMiner.updateVote(account, toaccount, tx);
                        } else if (tx.type == Transaction.Type.MORTGAGE.ordinal()) {
                            mapaccount = packageMiner.updateMortgage(account, tx);
                        }
                        if (mapaccount == null) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ": Update account cannot be null");
                        }
                        if (mapaccount.containsKey("fromaccount")) {
                            accountState.setAccount(mapaccount.get("fromaccount"));
                            map.put(publichash, accountState);
                        } else if (mapaccount.containsKey("toaccount")) {
                            toaccountState.setAccount(mapaccount.get("toaccount"));
                            map.put(tohash, toaccountState);
                        }
                    } else if (tx.type == EXIT_VOTE.ordinal()) {//撤回投票
                        Account votetoaccount;
                        AccountState tovoteaccountState;
                        if (map.containsKey(Hex.encodeHexString(tx.to))) {
                            tovoteaccountState = map.get(Hex.encodeHexString(tx.to));
                            votetoaccount = tovoteaccountState.getAccount();
                        } else {
                            tovoteaccountState = stateDB.getAccount(parenthash, tx.to);
                            votetoaccount = tovoteaccountState.getAccount();
                        }
                        Map<String, Account> cancelaccountList = packageMiner.UpdateCancelVote(account, votetoaccount, tx);
                        if (cancelaccountList == null) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ": Update account cannot be null");
                        }
                        if (cancelaccountList.containsKey("fromaccount")) {
                            accountState.setAccount(cancelaccountList.get("fromaccount"));
                            map.put(publichash, accountState);
                        } else if (cancelaccountList.containsKey("toaccount")) {
                            tovoteaccountState.setAccount(cancelaccountList.get("toaccount"));
                            map.put(Hex.encodeHexString(tx.to), tovoteaccountState);
                        }
                    } else if (tx.type == Transaction.Type.EXIT_MORTGAGE.ordinal()) {//撤回抵押
                        Map<String, Account> cancelAccountList = packageMiner.UpdateCancelMortgage(account, tx);
                        if (cancelAccountList == null) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ": Update account cannot be null");
                        }
                        if (cancelAccountList.containsKey("fromaccount")) {
                            accountState.setAccount(cancelAccountList.get("fromaccount"));
                            map.put(publichash, accountState);
                        }
                    } else if (tx.type >= Transaction.Type.CHANNEL_OPEN.ordinal()
                            && tx.type <= Transaction.Type.CHANNEL_CLOSE.ordinal()) {
                        if (channelExecutionKernel == null || stateCommitment == null
                                || !stateCommitment.isChannelActive(block.nHeight)) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed: channel is not active");
                        }
                        final PaymentExecutionResult execution;
                        try {
                            if (tx.type == Transaction.Type.CHANNEL_OPEN.ordinal()) {
                                execution = channelExecutionKernel.executeChannelOpen(tx, account, block.nHeight);
                            } else if (tx.type == Transaction.Type.CHANNEL_UPDATE.ordinal()) {
                                execution = channelExecutionKernel.executeChannelUpdate(
                                        tx, account,
                                        transactionOnParentChain(executedTransactions, parenthash),
                                        channelTipLookup(channelTips, parenthash), block.nHeight);
                            } else {
                                execution = channelExecutionKernel.executeChannelClose(tx, account, hash -> {
                                    String key = Hex.encodeHexString(hash);
                                    AccountState current = map.get(key);
                                    if (current != null) {
                                        return current.getAccount();
                                    }
                                    AccountState persisted = stateDB.getAccount(parenthash, hash);
                                    return persisted == null ? null : persisted.getAccount();
                                }, transactionOnParentChain(executedTransactions, parenthash),
                                channelTipLookup(channelTips, parenthash), block.nHeight);
                            }
                        } catch (RuntimeException e) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash())
                                    + ": " + e.getMessage());
                        }
                        for (Account changed : execution.getAccounts()) {
                            String key = Hex.encodeHexString(changed.getPubkeyHash());
                            AccountState changedState = map.get(key);
                            if (changedState == null) {
                                changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                            } else {
                                changedState.setAccount(changed);
                            }
                            map.put(key, changedState);
                        }
                    } else if (tx.isStableCoinTransaction()) {
                        if (stableCoinExecutionKernel == null || stateCommitment == null
                                || !stateCommitment.isStableCoinActive(block.nHeight)) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed: stablecoin is not active");
                        }
                        final PaymentExecutionResult execution;
                        try {
                            if (tx.type == Transaction.Type.MINT_STABLECOIN.ordinal()) {
                                execution = stableCoinExecutionKernel.executeMint(tx, account, hash -> {
                                    String key = Hex.encodeHexString(hash);
                                    Transaction current = executedTransactions.get(key);
                                    if (current != null) {
                                        return current;
                                    }
                                    return stateDB.getTransaction(parenthash, hash);
                                }, stableCoinTipLookup(stablePositionTips, parenthash), block.nHeight);
                            } else {
                                execution = stableCoinExecutionKernel.executeRedeem(tx, account, hash -> {
                                    String key = Hex.encodeHexString(hash);
                                    Transaction current = executedTransactions.get(key);
                                    if (current != null) {
                                        return current;
                                    }
                                    return stateDB.getTransaction(parenthash, hash);
                                }, stableCoinTipLookup(stablePositionTips, parenthash), block.nHeight);
                            }
                        } catch (RuntimeException e) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash())
                                    + ": " + e.getMessage());
                        }
                        for (Account changed : execution.getAccounts()) {
                            String key = Hex.encodeHexString(changed.getPubkeyHash());
                            AccountState changedState = map.get(key);
                            if (changedState == null) {
                                changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                            } else {
                                changedState.setAccount(changed);
                            }
                            map.put(key, changedState);
                        }
                    } else if (tx.type == Transaction.Type.BATCH_TRANSFER.ordinal()) {
                        if (paymentExecutionKernel == null) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed: payment execution is unavailable");
                        }
                        final PaymentExecutionResult execution;
                        try {
                            execution = paymentExecutionKernel.executeBatchTransfer(tx, account, hash -> {
                                String key = Hex.encodeHexString(hash);
                                AccountState current = map.get(key);
                                if (current != null) {
                                    return current.getAccount();
                                }
                                AccountState persisted = stateDB.getAccount(parenthash, hash);
                                return persisted == null ? null : persisted.getAccount();
                            }, block.nHeight);
                        } catch (RuntimeException e) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash())
                                    + ": " + e.getMessage());
                        }
                        for (Account changed : execution.getAccounts()) {
                            String key = Hex.encodeHexString(changed.getPubkeyHash());
                            AccountState changedState = map.get(key);
                            if (changedState == null) {
                                changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                            } else {
                                changedState.setAccount(changed);
                            }
                            map.put(key, changedState);
                        }
                    } else {//其他事务
                        Account otheraccount = packageMiner.UpdateOtherAccount(account, tx);
                        if (otheraccount == null) {
                            peningTransPool.removeOne(publichash, tx.nonce);
                            return Result.Error("Transaction validation failed ," + Hex.encodeHexString(tx.getHash()) + ": Update account cannot be null");
                        }
                        accountState.setAccount(otheraccount);

                        Map<String, Incubator> maps = null;
                        if (tx.type == 10) {
                            maps = accountState.getInterestMap();
                            Incubator incubator = packageMiner.UpdateIncubtor(maps, tx, block.nHeight);
                            maps.put(Hex.encodeHexString(tx.payload), incubator);
                            accountState.setInterestMap(maps);
                        } else if (tx.type == 11) {
                            maps = accountState.getShareMap();
                            Incubator incubator = packageMiner.UpdateIncubtor(maps, tx, block.nHeight);
                            maps.put(Hex.encodeHexString(tx.payload), incubator);
                            accountState.setShareMap(maps);
                        } else if (tx.type == 12) {
                            maps = accountState.getInterestMap();
                            Incubator incubator = packageMiner.UpdateIncubtor(maps, tx, block.nHeight);
                            maps.put(Hex.encodeHexString(tx.payload), incubator);
                            accountState.setInterestMap(maps);
                        }
                        map.put(publichash, accountState);
                    }
                }
                transactionList.add(tx);
                executedTransactions.put(tx.getHashHexString(), tx);
                MerkleRule.recordStableCoinTip(stablePositionTips, tx);
                MerkleRule.recordChannelTip(channelTips, tx);
            }
            peningTransPool.updatePool(transactionList, 1, block.nHeight);
        }
        return Result.SUCCESS;
    }

    private ChannelExecutionKernel.TransactionLookup transactionOnParentChain(
            Map<String, Transaction> executedTransactions, byte[] parentHash) {
        return hash -> {
            Transaction current = executedTransactions.get(Hex.encodeHexString(hash));
            return current != null ? current : stateDB.getTransaction(parentHash, hash);
        };
    }

    private ChannelExecutionKernel.ChannelTipLookup channelTipLookup(
            Map<String, Transaction> channelTips, byte[] parentHash) {
        return channelKey -> {
            Transaction current = channelTips.get(Hex.encodeHexString(channelKey));
            return current != null ? current
                    : stateDB.getLatestChannelTransaction(parentHash, channelKey);
        };
    }

    private StableCoinExecutionKernel.PositionTipLookup stableCoinTipLookup(
            Map<String, Transaction> stablePositionTips, byte[] parentHash) {
        return (publicKey, positionKey) -> {
            Transaction current = stablePositionTips.get(
                    StableCoinExecutionKernel.positionTipKey(publicKey, positionKey));
            return current != null ? current
                    : stateDB.getLatestStableCoinTransaction(parentHash, publicKey, positionKey);
        };
    }

    public AccountRule(@Value("${node-character}") String character) {
        this.validateIncubator = !character.equals("exchange");
    }

//    public Account updateAccount(Account account,Transaction tx) {
//        long balance = account.getBalance();
//        if (tx.type == 3) {//存证事务,只需要扣除手续费
//            balance -= tx.getFee();
//        } else if (tx.type == 9) {//孵化事务
//            balance -= tx.getFee();
//            balance -= tx.amount;
//            long incubatecost = account.getIncubatecost();
//            incubatecost += tx.amount;
//            account.setIncubatecost(incubatecost);
//        } else if (tx.type == 10 || tx.type == 11) {//提取利息、分享
//            balance -= tx.getFee();
//            balance += tx.amount;
//        } else if (tx.type == 12) {//本金
//            balance -= tx.getFee();
//            balance += tx.amount;
//            long incubatecost = account.getIncubatecost();
//            incubatecost -= tx.amount;
//            account.setIncubatecost(incubatecost);
//        }
//        account.setBalance(balance);
//        return account;
//    }
}

