package pt.henrique.market.service;

import org.bukkit.Bukkit;
import pt.henrique.multibank.api.MultiBankApi;
import pt.henrique.multibank.economy.TransactionResult;

import java.util.UUID;
import java.util.concurrent.ExecutionException;

final class BuyOrderBank {
    private final MultiBankApi api;

    BuyOrderBank(MultiBankApi api) {
        this.api = api;
    }

    static BuyOrderBank connect() {
        var api = Bukkit.getServicesManager().load(MultiBankApi.class);
        return api == null ? null : new BuyOrderBank(api);
    }

    String personalAccount(UUID player) throws ExecutionException, InterruptedException {
        var account = api.getPersonalAccount(player).get();
        if (account == null || !player.equals(account.getOwnerUuid())) {
            throw new IllegalStateException("MultiBank did not return the player's personal account");
        }
        return account.getAccountId();
    }

    String createEscrow(UUID order) throws ExecutionException, InterruptedException {
        return api.createGroupAccount(order, "Market order escrow").get();
    }

    long balance(String escrow) throws ExecutionException, InterruptedException {
        long balance = api.getBalanceCents(escrow).get();
        if (balance < 0) throw new IllegalStateException("Could not read the Market escrow balance");
        return balance;
    }

    boolean canFund(String account, long amount) throws ExecutionException, InterruptedException {
        return api.getBalanceCents(account).get() >= amount;
    }

    Transfer settle(String escrow, long before, long after, String from, String to, UUID actor, String memo)
            throws ExecutionException, InterruptedException {
        long balance = balance(escrow);
        if (balance == after) return Transfer.DONE;
        if (balance != before) {
            throw new IllegalStateException("Unexpected balance in Market escrow " + escrow);
        }
        var result = api.transfer(from, to, Math.abs(after - before), memo, actor).get();
        if (result.isSuccess()) return Transfer.DONE;
        if (result.status() == TransactionResult.Status.ERROR) return Transfer.PENDING;
        return Transfer.REJECTED;
    }

    enum Transfer {
        DONE, PENDING, REJECTED
    }
}
