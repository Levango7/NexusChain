package org.nexus.consensus.pow;

import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.Test;
import org.nexus.core.Block;
import org.nexus.core.account.Account;
import org.nexus.core.account.Transaction;
import org.nexus.core.validate.MerkleRule;
import org.nexus.core.validate.OfficialIncubateBalanceRule;
import org.nexus.crypto.HashUtil;
import org.nexus.db.StateDB;
import org.nexus.db.TargetStateFactory;
import org.nexus.db.ValidatorStateFactory;
import org.nexus.pool.PeningTransPool;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MinerStableCoinExecutionTest {

    @Test
    void stableCoinFeesAreFinalBeforeCoinbaseHashAndStateRoot() throws Exception {
        StateDB stateDB = mock(StateDB.class);
        Block parent = parent();
        when(stateDB.getBestBlock()).thenReturn(parent);
        TargetStateFactory targetFactory = mock(TargetStateFactory.class);
        TargetState target = mock(TargetState.class);
        when(target.getTarget()).thenReturn(BigInteger.ONE);
        when(targetFactory.getInstance(any())).thenReturn(target);
        when(stateDB.getTargetStateFactory()).thenReturn(targetFactory);
        ValidatorStateFactory validatorFactory = mock(ValidatorStateFactory.class);
        ValidatorState validator = mock(ValidatorState.class);
        when(validator.getNonceFromPublicKeyHash(any())).thenReturn(0L);
        when(validatorFactory.getInstance(parent)).thenReturn(validator);
        when(stateDB.getValidatorStateFactory()).thenReturn(validatorFactory);

        Transaction stable = Transaction.createEmpty();
        stable.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        stable.gasPrice = 1;
        PackageMiner packageMiner = mock(PackageMiner.class);
        when(packageMiner.TransferCheck(any(), anyLong(), any())).thenReturn(List.of(stable));
        OfficialIncubateBalanceRule official = mock(OfficialIncubateBalanceRule.class);
        when(official.validateTransaction(any())).thenAnswer(invocation -> invocation.getArgument(0));

        List<Long> replayAmounts = new ArrayList<>();
        MerkleRule merkleRule = mock(MerkleRule.class);
        when(merkleRule.validateMerkle(any(), anyLong(), any())).thenAnswer(invocation -> {
            List<Transaction> body = invocation.getArgument(0);
            body.get(0).getHashHexString();
            long amount = body.get(0).amount;
            replayAmounts.add(amount);
            Account coinbase = new Account(101, new byte[20], 0, amount, 0, 0, 0);
            return Map.of("account", List.of(coinbase), "incubator", Collections.emptyList(),
                    "payment", Collections.emptyList(), "executedFee", 100_000L);
        });
        when(merkleRule.calculateStateRoot(any(), any(), anyLong())).thenAnswer(invocation ->
                Block.calculateMerkleState(invocation.getArgument(0)));

        EconomicModel economicModel = mock(EconomicModel.class);
        when(economicModel.getConsensusRewardAtHeight(101)).thenReturn(1_000L);
        ConsensusConfig config = mock(ConsensusConfig.class);
        when(config.getMinerPubKeyHash()).thenReturn(Hex.encodeHexString(new byte[20]));
        Miner miner = new Miner();
        ReflectionTestUtils.setField(miner, "stateDB", stateDB);
        ReflectionTestUtils.setField(miner, "packageMiner", packageMiner);
        ReflectionTestUtils.setField(miner, "officialIncubateBalanceRule", official);
        ReflectionTestUtils.setField(miner, "merkleRule", merkleRule);
        ReflectionTestUtils.setField(miner, "economicModel", economicModel);
        ReflectionTestUtils.setField(miner, "consensusConfig", config);
        ReflectionTestUtils.setField(miner, "peningTransPool", mock(PeningTransPool.class));

        Block block = ReflectionTestUtils.invokeMethod(miner, "createBlock");

        assertNotNull(block);
        assertEquals(List.of(1_000L, 101_000L), replayAmounts);
        Transaction coinbase = block.body.get(0);
        assertEquals(101_000, coinbase.amount);
        assertArrayEquals(HashUtil.keccak256(coinbase.getRawForHash()), coinbase.getHash());
        assertEquals(Hex.encodeHexString(HashUtil.keccak256(coinbase.getRawForHash())),
                coinbase.getHashHexString());
        assertArrayEquals(Block.calculateMerkleRoot(block.body), block.hashMerkleRoot);
        Account finalCoinbase = new Account(101, new byte[20], 0, 101_000, 0, 0, 0);
        assertArrayEquals(Block.calculateMerkleState(List.of(finalCoinbase)), block.hashMerkleState);
    }

    private static Block parent() {
        Block parent = new Block();
        parent.nVersion = 1;
        parent.nHeight = 100;
        parent.hashPrevBlock = new byte[Block.HASH_SIZE];
        parent.nBits = new byte[Block.HASH_SIZE];
        parent.nNonce = new byte[Block.HASH_SIZE];
        parent.blockNotice = new byte[Block.MAX_NOTICE_LENGTH];
        parent.body = new ArrayList<>();
        parent.hashMerkleRoot = new byte[Block.HASH_SIZE];
        parent.hashMerkleState = new byte[Block.HASH_SIZE];
        parent.hashMerkleIncubate = new byte[Block.HASH_SIZE];
        return parent;
    }
}
