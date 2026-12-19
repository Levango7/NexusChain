package org.nexus.consensus.pow;

import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.StateCommitment;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.PaymentExecutionKernel;
import org.nexus.core.payment.StableCoinExecutionKernel;
import org.nexus.core.validate.MerkleRule;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.pool.PeningTransPool;
import org.nexus.pool.TransPool;

import java.util.*;

//打包时选择事务
//校验转账事务和其他事务的余额,都更新AccountState
@Component
public class PackageMiner {

    @Autowired
    PeningTransPool peningTransPool;

    @Autowired
    StateDB stateDB;

    @Autowired
    NexusChainBlockChain bc;

    @Autowired
    MerkleRule merkleRule;

    @Autowired
    StateCommitment stateCommitment;

    @Autowired
    PaymentExecutionKernel paymentExecutionKernel;

    @Autowired
    ChannelExecutionKernel channelExecutionKernel;

    @Autowired
    StableCoinExecutionKernel stableCoinExecutionKernel;


    public List<Transaction> TransferCheck(byte[] parenthash, long height, Block block) throws DecoderException {
        List<Transaction> notWrittern = new ArrayList<>();
        IdentityHashMap<String, Long> removemap = new IdentityHashMap<>();
        Map<String, TreeMap<Long, TransPool>> maps = peningTransPool.getAllMap();
        Map<String, Transaction> acceptedBlockTransactions = new HashMap<>();
        Map<String, Transaction> stablePositionTips = new HashMap<>();
        Map<String, Transaction> channelTips = new HashMap<>();
        List<byte[]> pubhashlist = peningTransPool.getAllPubhash();
        Map<String, AccountState> accountStateMap = stateDB.getAccounts(parenthash, pubhashlist);
        if (accountStateMap.size() == 0) {
            return notWrittern;
        }
        int size = block.size();
        boolean exit = false;
        for (Map.Entry<String, TreeMap<Long, TransPool>> entry : maps.entrySet()) {
            byte[] key = Hex.decodeHex(entry.getKey().toCharArray());
            String publicKeyHash = Hex.encodeHexString(key);

            TreeMap<Long, TransPool> treeMap = entry.getValue();
            for (Map.Entry<Long, TransPool> entry1 : treeMap.entrySet()) {
                boolean state = false;
                TransPool transPool = entry1.getValue();
                Transaction transaction = transPool.getTransaction();
                if (size > Block.MAX_BLOCK_SIZE || (size + transaction.size()) > Block.MAX_BLOCK_SIZE) {
                    exit = true;
                    break;
                }
                // 只按当前父链去重；旧分叉存在同一交易不妨碍重组后重新打包。
                if (stateDB.getTransaction(parenthash, transaction.getHash()) != null) {
                    continue;
                }
                // 没有获取到 AccountState
                if (!accountStateMap.containsKey(publicKeyHash)) {
                    break;
                }
                AccountState accountState = accountStateMap.get(publicKeyHash);
                Account fromaccount = accountState.getAccount();

                // nonce是否合法
                if (fromaccount.getNonce() >= transaction.nonce) {
                    removemap.put(new String(entry.getKey()), transaction.nonce);
                    continue;
                }
                switch (transaction.type) {
                    case 1://转账
                    case 2:////投票
                        String tohash = Hex.encodeHexString(transaction.to);
                        Account toaccount;
                        AccountState toaccountState = new AccountState();
                        if (accountStateMap.containsKey(tohash)) {
                            toaccountState = accountStateMap.get(tohash);
                            toaccount = toaccountState.getAccount();
                        } else {
                            toaccount = new Account(0, transaction.to, 0, 0, 0, 0, 0);
                        }
                        Map<String, Account> accountList = null;
                        if (transaction.type == 1) {
                            accountList = updateTransfer(fromaccount, toaccount, transaction);
                        } else if (transaction.type == 2) {
                            accountList = updateVote(fromaccount, toaccount, transaction);
                        }
                        if (accountList == null) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        if (accountList.containsKey("fromaccount")) {
                            accountState.setAccount(accountList.get("fromaccount"));
                            accountStateMap.put(publicKeyHash, accountState);
                        } else if (accountList.containsKey("toaccount")) {
                            toaccountState.setAccount(accountList.get("toaccount"));
                            // FIX: previously put(accountState) — the FROM account was stored under the TO hash
                            accountStateMap.put(tohash, toaccountState);
                        }
                        break;
                    case 13://撤回投票
                        Account votetoaccount;
                        AccountState tovoteaccountState;
                        if (accountStateMap.containsKey(Hex.encodeHexString(transaction.to))) {
                            tovoteaccountState = accountStateMap.get(Hex.encodeHexString(transaction.to));
                            votetoaccount = tovoteaccountState.getAccount();
                        } else {
                            tovoteaccountState = stateDB.getAccount(parenthash, transaction.to);
                            votetoaccount = tovoteaccountState.getAccount();
                        }
                        Map<String, Account> cancelaccountList = UpdateCancelVote(fromaccount, votetoaccount, transaction);
                        if (cancelaccountList == null) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        if (cancelaccountList.containsKey("fromaccount")) {
                            accountState.setAccount(cancelaccountList.get("fromaccount"));
                            accountStateMap.put(publicKeyHash, accountState);
                        } else if (cancelaccountList.containsKey("toaccount")) {
                            tovoteaccountState.setAccount(cancelaccountList.get("toaccount"));
                            // FIX: previously put(accountState) — the FROM account was stored under the TO hash
                            accountStateMap.put(Hex.encodeHexString(transaction.to), tovoteaccountState);
                        }
                        break;
                    case 16://CHANNEL_OPEN
                    case 17://CHANNEL_UPDATE
                    case 18://CHANNEL_CLOSE
                        if (channelExecutionKernel == null || stateCommitment == null
                                || !stateCommitment.isChannelActive(height)) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        try {
                            PaymentExecutionResult channelExecution;
                            if (transaction.type == Transaction.Type.CHANNEL_OPEN.ordinal()) {
                                channelExecution = channelExecutionKernel.executeChannelOpen(
                                        transaction, fromaccount, height);
                            } else if (transaction.type == Transaction.Type.CHANNEL_UPDATE.ordinal()) {
                                channelExecution = channelExecutionKernel.executeChannelUpdate(
                                        transaction, fromaccount,
                                        transactionOnParentChain(acceptedBlockTransactions, parenthash),
                                        channelTipLookup(channelTips, parenthash), height);
                            } else {
                                channelExecution = channelExecutionKernel.executeChannelClose(
                                        transaction, fromaccount, hash -> {
                                            String lookupKey = Hex.encodeHexString(hash);
                                            AccountState current = accountStateMap.get(lookupKey);
                                            if (current != null) {
                                                return current.getAccount();
                                            }
                                            AccountState persisted = stateDB.getAccount(parenthash, hash);
                                            return persisted == null ? null : persisted.getAccount();
                                        }, transactionOnParentChain(acceptedBlockTransactions, parenthash),
                                        channelTipLookup(channelTips, parenthash), height);
                            }
                            for (Account changed : channelExecution.getAccounts()) {
                                String changedKey = Hex.encodeHexString(changed.getPubkeyHash());
                                AccountState changedState = accountStateMap.get(changedKey);
                                if (changedState == null) {
                                    changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                                } else {
                                    changedState.setAccount(changed);
                                }
                                accountStateMap.put(changedKey, changedState);
                            }
                        } catch (RuntimeException e) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                        }
                        break;
                    case 19://BATCH_TRANSFER：激活后使用与重放一致的原子执行
                        if (stateCommitment == null || paymentExecutionKernel == null
                                || !stateCommitment.isV3Active(height)) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        try {
                            PaymentExecutionResult execution = paymentExecutionKernel.executeBatchTransfer(
                                    transaction, fromaccount, hash -> {
                                        String lookupKey = Hex.encodeHexString(hash);
                                        AccountState current = accountStateMap.get(lookupKey);
                                        if (current != null) {
                                            return current.getAccount();
                                        }
                                        AccountState persisted = stateDB.getAccount(parenthash, hash);
                                        return persisted == null ? null : persisted.getAccount();
                                    }, height);
                            for (Account changed : execution.getAccounts()) {
                                String changedKey = Hex.encodeHexString(changed.getPubkeyHash());
                                AccountState changedState = accountStateMap.get(changedKey);
                                if (changedState == null) {
                                    changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                                } else {
                                    changedState.setAccount(changed);
                                }
                                accountStateMap.put(changedKey, changedState);
                            }
                        } catch (RuntimeException e) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                        }
                        break;
                    case 20://MINT_STABLECOIN
                    case 21://REDEEM_STABLECOIN
                        transaction.height = height;
                        if (stableCoinExecutionKernel == null || stateCommitment == null
                                || !stateCommitment.isStableCoinActive(height)) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        try {
                            PaymentExecutionResult stableExecution;
                            if (transaction.type == Transaction.Type.MINT_STABLECOIN.ordinal()) {
                                stableExecution = stableCoinExecutionKernel.executeMint(
                                        transaction, fromaccount, hash -> {
                                            String lookupKey = Hex.encodeHexString(hash);
                                            Transaction current = acceptedBlockTransactions.get(lookupKey);
                                            if (current != null) {
                                                return current;
                                            }
                                            return stateDB.getTransaction(parenthash, hash);
                                        }, stableCoinTipLookup(stablePositionTips, parenthash), height);
                            } else {
                                stableExecution = stableCoinExecutionKernel.executeRedeem(
                                        transaction, fromaccount, hash -> {
                                            String lookupKey = Hex.encodeHexString(hash);
                                            Transaction current = acceptedBlockTransactions.get(lookupKey);
                                            if (current != null) {
                                                return current;
                                            }
                                            return stateDB.getTransaction(parenthash, hash);
                                        }, stableCoinTipLookup(stablePositionTips, parenthash), height);
                            }
                            for (Account changed : stableExecution.getAccounts()) {
                                String changedKey = Hex.encodeHexString(changed.getPubkeyHash());
                                AccountState changedState = accountStateMap.get(changedKey);
                                if (changedState == null) {
                                    changedState = new AccountState(changed, new HashMap<>(), new HashMap<>());
                                } else {
                                    changedState.setAccount(changed);
                                }
                                accountStateMap.put(changedKey, changedState);
                            }
                        } catch (RuntimeException e) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                        }
                        break;
                    case 3://存证事务,只需要扣除手续费
                    case 9://孵化事务
                    case 10://提取利息
                    case 11://提取分享
                    case 12://本金
                    case 14://抵押
                    case 15://撤回抵押
                        Account account = UpdateOtherAccount(fromaccount, transaction);
                        if (account == null) {
                            removemap.put(new String(entry.getKey()), transaction.nonce);
                            state = true;
                            break;
                        }
                        accountState.setAccount(account);

                        Map<String, Incubator> map = null;
                        if (transaction.type == 10) {
                            map = accountState.getInterestMap();
                            Incubator incubator = UpdateIncubtor(map, transaction, block.nHeight);
                            if (incubator.getInterest_amount() < 0 || incubator.getLast_blockheight_interest() > block.nHeight) {
                                removemap.put(new String(entry.getKey()), transaction.nonce);
                                break;
                            }
                            map.put(Hex.encodeHexString(transaction.payload), incubator);
                            accountState.setInterestMap(map);
                        } else if (transaction.type == 11) {
                            map = accountState.getShareMap();
                            Incubator incubator = UpdateIncubtor(map, transaction, block.nHeight);
                            if (incubator.getShare_amount() < 0 || incubator.getLast_blockheight_share() > block.nHeight) {
                                removemap.put(new String(entry.getKey()), transaction.nonce);
                                break;
                            }
                            map.put(Hex.encodeHexString(transaction.payload), incubator);
                            accountState.setShareMap(map);
                        } else if (transaction.type == 12) {
                            map = accountState.getInterestMap();
                            Incubator incubator = UpdateIncubtor(map, transaction, block.nHeight);
                            map.put(Hex.encodeHexString(transaction.payload), incubator);
                            accountState.setInterestMap(map);
                        }
                        accountStateMap.put(publicKeyHash, accountState);
                        break;
                    default:
                        // 未实现确定性执行的类型绝不能“只打包、不记账”。
                        removemap.put(new String(entry.getKey()), transaction.nonce);
                        state = true;
                        break;
                }
                if (state) {
                    continue;
                }
                transaction.height = height;
                size += transaction.size();
                notWrittern.add(transaction);
                acceptedBlockTransactions.put(transaction.getHashHexString(), transaction);
                MerkleRule.recordStableCoinTip(stablePositionTips, transaction);
                MerkleRule.recordChannelTip(channelTips, transaction);
            }
            if (exit) {//退出
                break;
            }
        }
        //删除事务内存池事务
        peningTransPool.remove(removemap);
        return notWrittern;
    }

    private ChannelExecutionKernel.TransactionLookup transactionOnParentChain(
            Map<String, Transaction> acceptedTransactions, byte[] parentHash) {
        return hash -> {
            Transaction current = acceptedTransactions.get(Hex.encodeHexString(hash));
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

    public Map<String, Account> updateTransfer(Account fromaccount, Account toaccount, Transaction transaction) {
        Map<String, Account> map = new HashMap<>();
        long balance = fromaccount.getBalance();
        balance -= transaction.amount;
        balance -= transaction.getFee();
        if (Arrays.equals(fromaccount.getPubkeyHash(), toaccount.getPubkeyHash())) {
            balance += transaction.amount;
        } else {
            long tobalance = toaccount.getBalance();
            tobalance += transaction.amount;
            toaccount.setBalance(tobalance);
            map.put("toaccount", toaccount);
        }
        if (balance < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        map.put("fromaccount", fromaccount);
        return map;
    }

    public Map<String, Account> updateVote(Account fromaccount, Account toaccount, Transaction transaction) {
        Map<String, Account> map = new HashMap<>();
        long balance = fromaccount.getBalance();
        balance -= transaction.amount;
        balance -= transaction.getFee();
        if (Arrays.equals(fromaccount.getPubkeyHash(), toaccount.getPubkeyHash())) {
            long vote = fromaccount.getVote();
            vote += transaction.amount;
            fromaccount.setVote(vote);
        } else {
            long vote = toaccount.getVote();
            vote += transaction.amount;
            toaccount.setVote(vote);
            map.put("toaccount", toaccount);
        }
        if (balance < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        map.put("fromaccount", fromaccount);
        return map;
    }

    public Map<String, Account> updateMortgage(Account fromaccount, Transaction transaction) {
        Map<String, Account> map = new HashMap<>();
        long balance = fromaccount.getBalance();
        balance -= transaction.amount;
        balance -= transaction.getFee();
        long mortgage = fromaccount.getMortgage();
        mortgage += transaction.amount;
        fromaccount.setMortgage(mortgage);
        if (balance < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        map.put("fromaccount", fromaccount);
        return map;
    }

    public Map<String, Account> UpdateCancelMortgage(Account fromaccount, Transaction transaction) {
        Map<String, Account> map = new HashMap<>();
        long balance = fromaccount.getBalance();
        balance -= transaction.getFee();
        if (balance < 0) {
            return null;
        }
        balance += transaction.amount;
        //to-
        long mortgage;
        mortgage = fromaccount.getMortgage();
        mortgage -= transaction.amount;
        fromaccount.setMortgage(mortgage);
        if (mortgage < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        map.put("fromaccount", fromaccount);
        return map;
    }

    public Map<String, Account> UpdateCancelVote(Account fromaccount, Account votetoccount, Transaction transaction) {
        Map<String, Account> map = new HashMap<>();
        long balance = fromaccount.getBalance();
        balance -= transaction.getFee();
        if (balance < 0) {
            return null;
        }
        balance += transaction.amount;
        //to-
        long vote;
        if (Arrays.equals(fromaccount.getPubkeyHash(), votetoccount.getPubkeyHash())) {//撤回自己投给自己的投票
            vote = fromaccount.getVote();
            vote -= transaction.amount;
            fromaccount.setVote(vote);
        } else {
            vote = votetoccount.getVote();
            vote -= transaction.amount;
            votetoccount.setVote(vote);
            map.put("toaccount", votetoccount);
        }
        if (vote < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        map.put("fromaccount", fromaccount);
        return map;
    }


    public Account UpdateOtherAccount(Account fromaccount, Transaction transaction) {
        boolean state = false;
        long balance = fromaccount.getBalance();
        if (transaction.type == 3) {//存证事务,只需要扣除手续费
            balance -= transaction.getFee();
        } else if (transaction.type == 9) {//孵化事务
            balance -= transaction.getFee();
            balance -= transaction.amount;
            long incubatecost = fromaccount.getIncubatecost();
            incubatecost += transaction.amount;
            fromaccount.setIncubatecost(incubatecost);
        } else if (transaction.type == 10 || transaction.type == 11) {//提取利息、分享
            balance -= transaction.getFee();
            if (balance < 0) {
                state = true;
            }
            balance += transaction.amount;
        } else if (transaction.type == 12) {//本金
            balance -= transaction.getFee();
            if (balance < 0) {
                state = true;
            }
            balance += transaction.amount;
            long incubatecost = fromaccount.getIncubatecost();
            incubatecost -= transaction.amount;
            if (incubatecost < 0) {
                state = true;
            }
            fromaccount.setIncubatecost(incubatecost);
        } else if (transaction.type == 14) {//抵押
            balance -= transaction.getFee();
            balance -= transaction.amount;
            long mortgage = fromaccount.getMortgage();
            mortgage += transaction.amount;
            fromaccount.setMortgage(mortgage);
        } else if (transaction.type == 15) {//撤回抵押
            balance -= transaction.getFee();
            if (balance < 0) {
                state = true;
            }
            balance += transaction.amount;
            long mortgage = fromaccount.getMortgage();
            mortgage -= transaction.amount;
            if (mortgage < 0) {
                state = true;
            }
            fromaccount.setMortgage(mortgage);
        }
        if (state || balance < 0) {
            return null;
        }
        fromaccount.setBalance(balance);
        return fromaccount;
    }

    public Incubator UpdateIncubtor(Map<String, Incubator> map, Transaction transaction, long hieght) {
        Incubator incubator = map.get(Hex.encodeHexString(transaction.payload));
        if (transaction.type == 10 || transaction.type == 11) {
            incubator = merkleRule.UpdateExtIncuator(transaction, hieght, incubator);
        }
        if (transaction.type == 12) {
            incubator = merkleRule.UpdateCostIncubator(incubator, hieght);
        }
        return incubator;
    }
}
