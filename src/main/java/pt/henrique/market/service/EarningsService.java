package pt.henrique.market.service;

import org.bukkit.entity.Player;
import pt.henrique.market.Market;
import pt.henrique.market.db.EarningsRepository;
import pt.henrique.market.db.EarningsRepository.Payout;
import pt.henrique.market.economy.EconomyManager;

import java.sql.SQLException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Service layer for managing player earnings.
 * Handles pending earnings from sales and withdrawals.
 */
public class EarningsService {

    private final Market plugin;
    private final EarningsRepository payouts;
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();

    public EarningsService(Market plugin) {
        this.plugin = plugin;
        this.payouts = new EarningsRepository(plugin.getDatabaseManager());
    }

    public void initialize() throws SQLException {
        payouts.initialize();
    }

    /**
     * Gets the total pending earnings for a player
     *
     * @param playerUuid The player's UUID
     * @return CompletableFuture with the total pending amount
     */
    public CompletableFuture<Double> getPendingEarnings(UUID playerUuid) {
        return plugin.getDatabaseManager().getPlayerPendingEarnings(playerUuid);
    }

    /**
     * Withdraws all pending earnings for a player
     *
     * @param player The player withdrawing
     * @return CompletableFuture with the withdrawal result
     */
    public CompletableFuture<WithdrawResult> withdrawAll(Player player) {
        UUID playerId = player.getUniqueId();
        if (!busy.add(playerId)) return CompletableFuture.completedFuture(WithdrawResult.FAILED);

        String provider = plugin.getEconomyManager().getProviderName();
        return database(() -> payouts.reserve(playerId, provider))
                .thenCompose(reserved -> reserved.map(payout -> withdraw(payout, provider))
                        .orElseGet(() -> CompletableFuture.completedFuture(WithdrawResult.NO_EARNINGS)))
                .exceptionally(error -> {
                    plugin.getLogger().log(Level.WARNING, "Failed to withdraw Market earnings for " + playerId, error);
                    return WithdrawResult.FAILED;
                })
                .whenComplete((result, error) -> busy.remove(playerId));
    }

    private CompletableFuture<WithdrawResult> withdraw(Payout payout, String provider) {
        if (payout.status() != EarningsRepository.Status.RESERVED) {
            return CompletableFuture.completedFuture(WithdrawResult.ECONOMY_ERROR);
        }
        return database(() -> payouts.markSubmitted(payout, provider)).thenCompose(submitted -> {
            if (!submitted) return CompletableFuture.completedFuture(WithdrawResult.FAILED);
            return plugin.getEconomyManager().depositCents(payout.player(), payout.amountCents(),
                            "Market earnings " + payout.id())
                    .thenCompose(paid -> {
                        if (!paid) return CompletableFuture.completedFuture(false);
                        return database(() -> payouts.resolve(payout, true));
                    })
                    .handle((paid, error) -> {
                        if (error == null && Boolean.TRUE.equals(paid)) {
                            return WithdrawResult.success(EconomyManager.toDouble(payout.amountCents()));
                        }
                        plugin.getLogger().log(Level.WARNING, "Market earnings payout " + payout.id()
                                + " needs reconciliation for " + payout.player(), error);
                        return WithdrawResult.ECONOMY_ERROR;
                    });
        });
    }

    public CompletableFuture<Optional<Payout>> inspectWithdrawal(UUID player) {
        return database(() -> payouts.inspectPlayer(player));
    }

    public CompletableFuture<Boolean> resolveWithdrawal(UUID operationId, boolean paid) {
        return database(() -> payouts.inspectPayout(operationId)).thenCompose(payout -> {
            if (payout.isEmpty()) return CompletableFuture.completedFuture(false);
            Payout current = payout.get();
            if (!busy.add(current.player())) return CompletableFuture.completedFuture(false);
            return database(() -> payouts.resolve(current, paid))
                    .whenComplete((resolved, error) -> busy.remove(current.player()));
        });
    }

    private static <T> CompletableFuture<T> database(SqlCall<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return operation.call();
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });
    }

    /**
     * Adds pending earnings for a player
     *
     * @param playerUuid The player's UUID
     * @param amount     The amount to add
     * @param source     Description of the source (e.g., "Listing #123")
     * @return CompletableFuture with the earnings ID
     */
    public CompletableFuture<Integer> addEarnings(UUID playerUuid, double amount, String source) {
        var earnings = new pt.henrique.market.model.PendingEarnings(playerUuid, amount, source);
        return plugin.getDatabaseManager().addPendingEarnings(earnings);
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }

    /**
     * Result of a withdrawal attempt
     */
    public static class WithdrawResult {
        private final boolean success;
        private final double amount;
        private final String error;

        private WithdrawResult(boolean success, double amount, String error) {
            this.success = success;
            this.amount = amount;
            this.error = error;
        }

        public static WithdrawResult success(double amount) {
            return new WithdrawResult(true, amount, null);
        }

        public static final WithdrawResult NO_EARNINGS = new WithdrawResult(false, 0, "no_earnings");
        public static final WithdrawResult FAILED = new WithdrawResult(false, 0, "failed");
        public static final WithdrawResult ECONOMY_ERROR = new WithdrawResult(false, 0, "economy_error");

        public boolean isSuccess() {
            return success;
        }

        public double getAmount() {
            return amount;
        }

        public String getError() {
            return error;
        }
    }
}

