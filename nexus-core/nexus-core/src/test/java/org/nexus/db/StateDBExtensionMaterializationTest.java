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
    }

    @Test
    void cachedParentStableCoinRedeemUsesSignedPreviousState() {
        byte[] ownerHash = ChannelTestSupport.ripemd(participant1);
        StablePositionState previous = StablePositionState.open(ownerHash, 1_000, 100, 90);
        StableCoinConsensusOperation operation = StableCoinConsensusOperation.redeem(
                "pos-" + "11".repeat(32), "22".repeat(32), previous);
        Transaction redeem = Transaction.createEmpty();
        redeem.type = Transaction.Type.REDEEM_STABLECOIN.ordinal();
        redeem.from = participant1.getPublicKey().getEncoded();
        redeem.to = new byte[20];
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
    }

    @Test
    void unsupportedExtensionTypeFailsClosedInsteadOfNullPut() {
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

        org.junit.jupiter.api.Assertions.assertThrows(
                org.nexus.core.account.AccountStoreUnavailableException.class,
                () -> stateDB.getAccounts(parent.getHash(),
                        List.of(ChannelTestSupport.ripemd(participant1))));
    }

    private StateDB stateDB(Block confirmed, Block cached, Map<String, Account> accounts) {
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
        blocksCache.addBlock(cached);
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
