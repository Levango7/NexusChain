package org.nexus.core.validate;

import org.junit.jupiter.api.Test;
import org.nexus.core.account.Transaction;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AddressRuleVersionTest {

    @Test
    void transferRecipientHashIsAValidAddress() {
        byte[] recipient = new byte[20];
        recipient[0] = 7;
        Transaction tx = Transaction.createEmpty();
        tx.type = Transaction.Type.TRANSFER.ordinal();
        tx.to = recipient;

        Result result = new AddressRule().validateTransaction(tx);
        assertTrue(result.isSuccess(), result.getMessage());
    }
}
