package pt.henrique.market.service;

import org.junit.jupiter.api.Test;
import pt.henrique.multibank.api.MultiBankApi;
import pt.henrique.multibank.economy.TransactionResult;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BuyOrderBankTest {
    private static final UUID ACTOR = UUID.randomUUID();

    @Test
    void recoveryOfFundingAndPartialPayoutDoesNotRepeatCommittedTransfers() throws Exception {
        var ledger = new Ledger();
        var bank = new BuyOrderBank(ledger.api());

        assertEquals(BuyOrderBank.Transfer.DONE,
                bank.settle("escrow", 0, 2048, "buyer", "escrow", ACTOR, "fund"));
        assertEquals(BuyOrderBank.Transfer.DONE,
                bank.settle("escrow", 0, 2048, "buyer", "escrow", ACTOR, "fund"));
        ledger.acknowledgeNext = false;
        assertEquals(BuyOrderBank.Transfer.PENDING,
                bank.settle("escrow", 2048, 1536, "escrow", "seller", ACTOR, "partial delivery"));
        assertEquals(BuyOrderBank.Transfer.DONE,
                bank.settle("escrow", 2048, 1536, "escrow", "seller", ACTOR, "partial delivery"));
        assertEquals(BuyOrderBank.Transfer.DONE,
                bank.settle("escrow", 1536, 0, "escrow", "buyer", ACTOR, "refund"));
        assertEquals(BuyOrderBank.Transfer.DONE,
                bank.settle("escrow", 1536, 0, "escrow", "buyer", ACTOR, "refund"));

        assertEquals(3, ledger.transfers);
        assertEquals(512, ledger.seller);
        assertEquals(10_000 - 512, ledger.buyer);
        assertEquals(0, ledger.escrow);
    }

    @Test
    void unexpectedEscrowBalanceStopsBeforeMovingMoney() {
        var ledger = new Ledger();
        ledger.escrow = 17;
        var bank = new BuyOrderBank(ledger.api());
        assertThrows(IllegalStateException.class,
                () -> bank.settle("escrow", 0, 2048, "buyer", "escrow", ACTOR, "fund"));
        assertEquals(0, ledger.transfers);
    }

    private static final class Ledger {
        long escrow;
        long buyer = 10_000;
        long seller;
        int transfers;
        boolean acknowledgeNext = true;

        MultiBankApi api() {
            return (MultiBankApi) Proxy.newProxyInstance(MultiBankApi.class.getClassLoader(),
                    new Class<?>[]{MultiBankApi.class}, (proxy, method, args) -> {
                        if ("getBalanceCents".equals(method.getName())) {
                            return CompletableFuture.completedFuture(escrow);
                        }
                        if (!"transfer".equals(method.getName())) throw new UnsupportedOperationException();
                        transfers++;
                        String from = (String) args[0];
                        String to = (String) args[1];
                        long amount = (long) args[2];
                        if ("escrow".equals(from)) escrow -= amount;
                        if ("buyer".equals(from)) buyer -= amount;
                        if ("escrow".equals(to)) escrow += amount;
                        if ("buyer".equals(to)) buyer += amount;
                        if ("seller".equals(to)) seller += amount;
                        boolean acknowledge = acknowledgeNext;
                        acknowledgeNext = true;
                        return CompletableFuture.completedFuture(acknowledge ? TransactionResult.success(null)
                                : TransactionResult.fail(TransactionResult.Status.ERROR));
                    });
        }
    }
}
