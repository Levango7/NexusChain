package org.nexus.db;

import org.junit.jupiter.api.Test;
import org.nexus.core.Block;
import org.nexus.core.BlocksCache;
import org.nexus.core.PaymentExecutionResult;
import org.nexus.core.account.Account;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.payment.BatchTransferPayload;
import org.nexus.core.payment.ChannelExecutionKernel;
import org.nexus.core.payment.ChannelState;
import org.nexus.core.payment.ChannelTestSupport;
import org.nexus.core.payment.StableCoinConsensusOperation;
import org.nexus.core.payment.StablePositionState;
import org.nexus.crypto.ed25519.Ed25519;
import org.nexus.crypto.ed25519.Ed25519KeyPair;
import org.nexus.keystore.wallet.KeystoreAction;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cached (unconfirmed) parent blocks must materialize extension-type account
 * changes for child-block validation; the legacy per-account replay only
 * supported 0x00-0x0f.
 */
class StateDBExtensionMaterializationTest {

    private final Ed25519KeyPair participant1 = Ed25519.generateKeyPair();
    private final Ed25519KeyPair participant2 = Ed25519.generateKeyPair();

    @Test
    void cachedParentChannelLifecycleMaterializesAllTouchedAccounts() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        ChannelExecutionKernel kernel = new ChannelExecutionKernel();
        PaymentExecutionResult opened = kernel.executeChannelOpen(
                open, account(participant1, 0, 300_000), 100);
        Transaction update = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_UPDATE, open,
                channel(opened), 90_000, 10_000, 1, participant2, 2, participant1, participant2);
        PaymentExecutionResult updated = kernel.executeChannelUpdate(
                update, account(participant2, 0, 100_000),
                hash -> open, key -> null, 100);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, update,
                channel(updated), 80_000, 20_000, 2, participant1, 3,
                participant1, participant2);
        Map<String, Account> prefix = ChannelTestSupport.accounts(opened, updated);
        Map<String, Transaction> history = Map.of(
                open.getHashHexString(), open,
                update.getHashHexString(), update);
        Map<String, Transaction> tips = Map.of(ChannelTestSupport.tipKey(update), update);
        PaymentExecutionResult closed = kernel.executeChannelClose(close,
                prefix.get(ChannelTestSupport.hex(participant1)),
                hash -> prefix.get(org.apache.commons.codec.binary.Hex.encodeHexString(hash)),
                hash -> history.get(org.apache.commons.codec.binary.Hex.encodeHexString(hash)),
                key -> tips.get(org.apache.commons.codec.binary.Hex.encodeHexString(key)), 100);

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(open, update, close));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 300_000),
                        ChannelTestSupport.hex(participant2), account(participant2, 0, 100_000)));

        Map<String, AccountState> states = stateDB.getAccounts(parent.getHash(),
                List.of(ChannelTestSupport.ripemd(participant1),
                        ChannelTestSupport.ripemd(participant2)));

        assertEquals(ChannelTestSupport.find(closed, participant1).getBalance(),
                states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(ChannelTestSupport.find(closed, participant2).getBalance(),
                states.get(ChannelTestSupport.hex(participant2)).getAccount().getBalance());
        assertEquals(ChannelTestSupport.find(closed, participant1).getNonce(),
                states.get(ChannelTestSupport.hex(participant1)).getAccount().getNonce());
        assertEquals(ChannelTestSupport.find(closed, participant2).getNonce(),
                states.get(ChannelTestSupport.hex(participant2)).getAccount().getNonce());
        assertEquals(100, states.get(ChannelTestSupport.hex(participant1))
                .getAccount().getBlockHeight());
        assertEquals(100, states.get(ChannelTestSupport.hex(participant2))
                .getAccount().getBlockHeight());
    }

    @Test
    void cachedParentBatchTransferCreditsRecipientAndDebitsSender() {
        byte[] senderHash = ChannelTestSupport.ripemd(participant1);
        byte[] recipientHash = ChannelTestSupport.ripemd(participant2);
        String recipientAddress = KeystoreAction.pubkeyToAddress(
                participant2.getPublicKey().getEncoded(), (byte) 1);
        Transaction batch = Transaction.createEmpty();
        batch.type = Transaction.Type.BATCH_TRANSFER.ordinal();
        batch.from = participant1.getPublicKey().getEncoded();
        batch.to = new byte[20];
        batch.nonce = 1;
        batch.gasPrice = 1;
        batch.amount = 30;
        batch.payload = BatchTransferPayload.build(List.of(
                new BatchTransferPayload.TransferItem(recipientAddress, 30)));

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(batch));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000),
                        ChannelTestSupport.hex(participant2), account(participant2, 0, 0)));

        Map<String, AccountState> states = stateDB.getAccounts(
                parent.getHash(), List.of(senderHash, recipientHash));

        assertEquals(1_000_000 - 30 - batch.getFeeExact(),
                states.get(ChannelTestSupport.hex(participant1)).getAccount().getBalance());
        assertEquals(30, states.get(ChannelTestSupport.hex(participant2))
                .getAccount().getBalance());
        assertEquals(1, states.get(ChannelTestSupport.hex(participant1)).getAccount().getNonce());
        assertEquals(0, states.get(ChannelTestSupport.hex(participant2)).getAccount().getNonce());
        assertEquals(100, states.get(ChannelTestSupport.hex(participant1))
                .getAccount().getBlockHeight());
        assertEquals(100, states.get(ChannelTestSupport.hex(participant2))
                .getAccount().getBlockHeight());
    }

    @Test
    void cachedParentBatchSenderAsRecipientAndDuplicateRecipientMerge() {
        byte[] senderHash = ChannelTestSupport.ripemd(participant1);
        String selfAddress = KeystoreAction.pubkeyToAddress(
                participant1.getPublicKey().getEncoded(), (byte) 1);
        Transaction batch = Transaction.createEmpty();
        batch.type = Transaction.Type.BATCH_TRANSFER.ordinal();
        batch.from = participant1.getPublicKey().getEncoded();
        batch.to = new byte[20];
        batch.nonce = 1;
        batch.gasPrice = 1;
        batch.amount = 30;
        batch.payload = BatchTransferPayload.build(List.of(
                new BatchTransferPayload.TransferItem(selfAddress, 10),
                new BatchTransferPayload.TransferItem(selfAddress, 20)));

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(batch));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)));

        AccountState state = stateDB.getAccounts(parent.getHash(), List.of(senderHash))
                .get(ChannelTestSupport.hex(participant1));

        // Sender pays total + fee, then receives both self-addressed items back.
        assertEquals(1_000_000 - batch.getFeeExact(), state.getAccount().getBalance());
        assertEquals(1, state.getAccount().getNonce());
        assertEquals(100, state.getAccount().getBlockHeight());
    }

    @Test
    void cachedParentStableCoinMintDebitsCollateralAndFee() {
        byte[] ownerHash = ChannelTestSupport.ripemd(participant1);
        Transaction mint = Transaction.createEmpty();
        mint.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        mint.from = participant1.getPublicKey().getEncoded();
        mint.to = new byte[20];
        mint.nonce = 1;
        mint.gasPrice = 1;
        mint.amount = 100;
        mint.payload = StableCoinConsensusOperation.initialMint(500).toJson().getBytes();

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(mint));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)));

        AccountState state = stateDB.getAccounts(parent.getHash(), List.of(ownerHash))
                .get(ChannelTestSupport.hex(participant1));

        assertEquals(1_000_000 - 500 - mint.getFeeExact(), state.getAccount().getBalance());
        assertEquals(1, state.getAccount().getNonce());
        assertEquals(100, state.getAccount().getBlockHeight());
    }

    @Test
    void cachedParentStableCoinRedeemUsesSignedPreviousState() {
        byte[] ownerHash = ChannelTestSupport.ripemd(participant1);
        StablePositionState previous = StablePositionState.open(ownerHash, 1_000, 100, 90);
        String positionId = "pos-" + "11".repeat(32);
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.redeem(
                positionId, "22".repeat(32), previous);
        Transaction redeem = Transaction.createEmpty();
        redeem.type = Transaction.Type.REDEEM_STABLECOIN.ordinal();
        redeem.from = participant1.getPublicKey().getEncoded();
        redeem.to = org.nexus.core.payment.StableCoinExecutionKernel.positionKey(positionId);
        redeem.nonce = 1;
        redeem.gasPrice = 1;
        redeem.amount = 40;
        redeem.payload = operation.toJson().getBytes();

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(redeem));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)));

        AccountState state = stateDB.getAccounts(parent.getHash(), List.of(ownerHash))
                .get(ChannelTestSupport.hex(participant1));

        long returned = 400; // floor(1000 * 40 / 100)
        assertEquals(1_000_000 + returned - redeem.getFeeExact(),
                state.getAccount().getBalance());
        assertEquals(1, state.getAccount().getNonce());
        assertEquals(100, state.getAccount().getBlockHeight());
    }

    @Test
    void cachedParentStableCoinMintThenRedeemMatchesKernel() {
        Transaction mint = Transaction.createEmpty();
        mint.type = Transaction.Type.MINT_STABLECOIN.ordinal();
        mint.from = participant1.getPublicKey().getEncoded();
        mint.to = new byte[20];
        mint.nonce = 1;
        mint.gasPrice = 1;
        mint.amount = 100;
        mint.payload = StableCoinConsensusOperation.initialMint(1_000).toJson().getBytes();

        org.nexus.core.payment.StableCoinExecutionKernel kernel =
                new org.nexus.core.payment.StableCoinExecutionKernel();
        PaymentExecutionResult minted = kernel.executeMint(
                mint, account(participant1, 0, 1_000_000), hash -> null, (key, position) -> null, 100);
        Account afterMint = ChannelTestSupport.find(minted, participant1);
        String positionId = "pos-" + mint.getHashHexString();
        StablePositionState mintState = StablePositionState.fromPayload(
                minted.getPaymentStates().get(0).getPayload());

        Transaction redeem = Transaction.createEmpty();
        redeem.type = Transaction.Type.REDEEM_STABLECOIN.ordinal();
        redeem.from = participant1.getPublicKey().getEncoded();
        redeem.to = org.nexus.core.payment.StableCoinExecutionKernel.positionKey(positionId);
        redeem.nonce = 2;
        redeem.gasPrice = 1;
        redeem.amount = 40;
        redeem.payload = StableCoinConsensusOperation.redeem(
                positionId, mint.getHashHexString(), mintState).toJson().getBytes();
        PaymentExecutionResult redeemed = kernel.executeRedeem(
                redeem, afterMint, hash -> mint, (key, position) -> mint, 100);

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(mint, redeem));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)));

        AccountState state = stateDB.getAccounts(parent.getHash(),
                List.of(ChannelTestSupport.ripemd(participant1)))
                .get(ChannelTestSupport.hex(participant1));

        assertEquals(ChannelTestSupport.find(redeemed, participant1).getBalance(),
                state.getAccount().getBalance());
        assertEquals(ChannelTestSupport.find(redeemed, participant1).getNonce(),
                state.getAccount().getNonce());
        assertEquals(100, state.getAccount().getBlockHeight());
    }

    @Test
    void cachedParentChannelCloseCreditsParticipantMissingFromAccountDB() throws Exception {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);
        ChannelExecutionKernel kernel = new ChannelExecutionKernel();
        PaymentExecutionResult opened = kernel.executeChannelOpen(
                open, account(participant1, 0, 300_000), 100);
        Transaction close = ChannelTestSupport.updateTx(Transaction.Type.CHANNEL_CLOSE, open,
                channel(opened), 80_000, 20_000, 1, participant1, 2,
                participant1, participant2);

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(open, close));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 300_000)));

        AccountState participant2State = stateDB.getAccounts(
                parent.getHash(), List.of(ChannelTestSupport.ripemd(participant2)))
                .get(ChannelTestSupport.hex(participant2));

        assertEquals(20_000, participant2State.getAccount().getBalance());
        assertEquals(0, participant2State.getAccount().getNonce());
        assertEquals(100, participant2State.getAccount().getBlockHeight());
    }

    @Test
    void multiLevelCachedParentsApplyExtensionBeforeChild() {
        Transaction open = ChannelTestSupport.openTx(participant1, participant2);

        Block confirmed = block(98, new byte[32], List.of());
        Block first = block(99, confirmed.getHash(), List.of(open));
        Block second = block(100, first.getHash(), List.of());
        StateDB stateDB = stateDB(confirmed,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 300_000)),
                first, second);

        AccountState state = stateDB.getAccounts(second.getHash(),
                List.of(ChannelTestSupport.ripemd(participant1)))
                .get(ChannelTestSupport.hex(participant1));

        assertEquals(300_000 - 100_000 - open.getFeeExact(),
                state.getAccount().getBalance());
        assertEquals(1, state.getAccount().getNonce());
        assertEquals(99, state.getAccount().getBlockHeight());
    }

    @Test
    void unsupportedExtensionTypeIsRejectedWithoutCachingNull() {
        Transaction bridge = Transaction.createEmpty();
        bridge.type = Transaction.Type.BRIDGE_LOCK.ordinal();
        bridge.from = participant1.getPublicKey().getEncoded();
        bridge.to = new byte[20];
        bridge.nonce = 1;
        bridge.gasPrice = 1;

        Block confirmed = block(99, new byte[32], List.of());
        Block parent = block(100, confirmed.getHash(), List.of(bridge));
        StateDB stateDB = stateDB(confirmed, parent,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)));

        // Deterministic replay failure is reported as an unavailable parent state,
        // not as a storage outage and not as a cached null.
        org.junit.jupiter.api.Assertions.assertNull(stateDB.getAccounts(
                parent.getHash(), List.of(ChannelTestSupport.ripemd(participant1))));
    }

    @Test
    void cachedAncestorGapIsADeterministicReplayFailure() {
        Block confirmed = block(98, new byte[32], List.of());
        Block badParent = block(99, bytes(32, 77), List.of());
        Block child = block(100, badParent.getHash(), List.of());
        StateDB stateDB = stateDB(confirmed,
                Map.of(ChannelTestSupport.hex(participant1), account(participant1, 0, 1_000_000)),
                badParent, child);

        org.junit.jupiter.api.Assertions.assertThrows(
                org.nexus.db.CachedBlockReplayException.class,
                () -> stateDB.getAccounts(child.getHash(),
                        List.of(ChannelTestSupport.ripemd(participant1))));
    }

    @Test
    void rollbackDoesNotPromoteAnUnconfirmedForkPointToConfirmed() {
        Block confirmed = block(90, new byte[32], List.of());
        Block first = block(91, confirmed.getHash(), List.of());
        Block second = block(92, first.getHash(), List.of());
        StateDB stateDB = new StateDB(1, 1, 1, 1, 1);
        BlocksCache blocksCache = new BlocksCache();
        blocksCache.addBlock(confirmed);
        blocksCache.addBlock(first);
        blocksCache.addBlock(second);
        ReflectionTestUtils.setField(stateDB, "latestConfirmed", confirmed);
        ReflectionTestUtils.setField(stateDB, "blocksCache", blocksCache);

        assertEquals(1, stateDB.rollbackTo(91));
        Block stillConfirmed = (Block) ReflectionTestUtils.getField(stateDB, "latestConfirmed");
        assertEquals(org.apache.commons.codec.binary.Hex.encodeHexString(confirmed.getHash()),
                org.apache.commons.codec.binary.Hex.encodeHexString(stillConfirmed.getHash()));
    }

    @Test
    void rollbackWithRewindMovesConfirmedWatermarkForStateRootRepair() {
        Block confirmed = block(90, new byte[32], List.of());
        Block first = block(91, confirmed.getHash(), List.of());
        Block second = block(92, first.getHash(), List.of());
        StateDB stateDB = new StateDB(1, 1, 1, 1, 1);
        BlocksCache blocksCache = new BlocksCache();
        blocksCache.addBlock(confirmed);
        blocksCache.addBlock(first);
        blocksCache.addBlock(second);
        ReflectionTestUtils.setField(stateDB, "latestConfirmed", confirmed);
        ReflectionTestUtils.setField(stateDB, "blocksCache", blocksCache);

        assertEquals(1, stateDB.rollbackToAndRewindConfirmed(91));
        Block rewound = (Block) ReflectionTestUtils.getField(stateDB, "latestConfirmed");
        assertEquals(org.apache.commons.codec.binary.Hex.encodeHexString(first.getHash()),
                org.apache.commons.codec.binary.Hex.encodeHexString(rewound.getHash()));
    }

    private static byte[] bytes(int length, int seed) {
        byte[] bytes = new byte[length];
        bytes[0] = (byte) seed;
        return bytes;
    }

    private StateDB stateDB(Block confirmed, Block cached, Map<String, Account> accounts) {
        return stateDB(confirmed, accounts, cached);
    }

    private StateDB stateDB(Block confirmed, Map<String, Account> accounts, Block... cached) {
        StateDB stateDB = new StateDB(1, 1, 1, 1, 1);
        AccountDB accountDB = mock(AccountDB.class);
        when(accountDB.hasAccount(any())).thenAnswer(invocation -> {
            String key = org.apache.commons.codec.binary.Hex.encodeHexString(
                    (byte[]) invocation.getArgument(0));
            return Optional.ofNullable(accounts.get(key));
        });
        IncubatorDB incubatorDB = mock(IncubatorDB.class);
        when(incubatorDB.selectList(any())).thenReturn(List.of());
        when(incubatorDB.selectShareList(any())).thenReturn(List.of());
        BlocksCache blocksCache = new BlocksCache();
        for (Block block : cached) {
            blocksCache.addBlock(block);
        }
        ReflectionTestUtils.setField(stateDB, "latestConfirmed", confirmed);
        ReflectionTestUtils.setField(stateDB, "blocksCache", blocksCache);
        ReflectionTestUtils.setField(stateDB, "accountDB", accountDB);
        ReflectionTestUtils.setField(stateDB, "incubatorDB", incubatorDB);
        return stateDB;
    }

    private static Block block(long height, byte[] parentHash, List<Transaction> body) {
        Block block = new Block();
        block.nHeight = height;
        block.hashPrevBlock = parentHash;
        block.body = new ArrayList<>(body);
        block.hashMerkleRoot = Block.calculateMerkleRoot(block.body);
        block.hashMerkleIncubate = Block.calculateMerkleIncubate(List.of());
        return block;
    }

    private static ChannelState channel(PaymentExecutionResult result) {
        return ChannelState.fromPayload(result.getPaymentStates().get(0).getPayload());
    }

    private static Account account(Ed25519KeyPair participant, long nonce, long balance) {
        return new Account(0, ChannelTestSupport.ripemd(participant), nonce, balance, 0, 0, 0);
    }
}
