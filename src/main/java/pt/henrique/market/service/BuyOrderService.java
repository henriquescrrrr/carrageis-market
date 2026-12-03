package pt.henrique.market.service;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import pt.henrique.market.Market;
import pt.henrique.market.db.BuyOrderRepository;
import pt.henrique.market.gui.BuyOrderGui;
import pt.henrique.market.model.BuyOrder;
import pt.henrique.market.model.BuyOrderDelivery;
import pt.henrique.market.util.InventoryUtil;
import pt.henrique.market.util.ItemSerializer;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class BuyOrderService {
    public static final int MAX_QUANTITY = 4096;
    public static final long MAX_UNIT_CENTS = 10_000_000L;
    private static final int MAX_OPEN_ORDERS = 10;

    private final Market plugin;
    private final BuyOrderRepository repository;
    private final NamespacedKey removalMarker;
    // Every settlement of an escrow is serialized, including retries and expiration.
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("market-buy-orders").factory());
    private final java.util.Set<UUID> actions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean maintaining = new AtomicBoolean();

    public BuyOrderService(Market plugin) {
        this.plugin = plugin;
        this.repository = new BuyOrderRepository(plugin.getDatabaseManager());
        this.removalMarker = new NamespacedKey(plugin, "buy-order-delivery");
    }

    public void initialize() throws SQLException {
        repository.initialize();
    }

    public void shutdown() {
        worker.shutdownNow();
    }

    public boolean isAvailable() {
        return bank() != null;
    }

    private BuyOrderBank bank() {
        if (!"MultiBank".equalsIgnoreCase(plugin.getEconomyManager().getProviderName())) return null;
        return BuyOrderBank.connect();
    }

    public boolean canOpen(Player player) {
        return player.hasPermission("market.use") && player.hasPermission("market.community") && isAvailable();
    }

    public boolean canCreate(Player player) {
        return canOpen(player) && player.hasPermission("market.claim");
    }

    public boolean canDeliver(Player player) {
        return canOpen(player) && player.hasPermission("market.sell");
    }

    public void open(Player player) {
        if (canOpen(player)) new BuyOrderGui(plugin, this).open(player, false, 0);
    }

    public boolean allows(Material material) {
        return material != null && !material.isLegacy() && material.isItem() && !material.isAir()
                && !plugin.getConfigManager().isMaterialBlacklisted(material);
    }

    public CompletableFuture<List<BuyOrder>> list(UUID owner, int limit, int offset) {
        return submit(() -> repository.list(owner, System.currentTimeMillis(), limit, offset));
    }

    public CompletableFuture<Result> create(Player buyer, Material material, int quantity, long unitCents, int hours) {
        if (!canCreate(buyer)) return completed(Result.UNAVAILABLE);
        if (!allows(material) || !plugin.getTransactionService().validateItem(new ItemStack(material)).isValid()
                || quantity < 1 || quantity > MAX_QUANTITY || unitCents < 1 || unitCents > MAX_UNIT_CENTS
                || hours < 1 || hours > 168) return completed(Result.INVALID);

        UUID buyerId = buyer.getUniqueId();
        String buyerName = buyer.getName();
        return playerAction(buyerId, () -> {
            BuyOrderBank bank = bank();
            if (bank == null) return Result.UNAVAILABLE;
            if (repository.countOpen(buyerId) >= MAX_OPEN_ORDERS) return Result.LIMIT;
            UUID orderId = UUID.randomUUID();
            String account = bank.personalAccount(buyerId);
            long total = Math.multiplyExact(unitCents, quantity);
            if (!bank.canFund(account, total)) return Result.FUNDS;
            String escrow = bank.createEscrow(orderId);
            long now = System.currentTimeMillis();
            var order = new BuyOrder(orderId, buyerId, buyerName, account, escrow, material, quantity, quantity,
                    unitCents, now, now + hours * 3_600_000L, BuyOrder.Status.FUNDING);
            repository.insert(order);
            return fund(bank, order);
        });
    }

    public CompletableFuture<Result> deliver(Player player, UUID orderId, int quantity) {
        if (!canDeliver(player)) return completed(Result.UNAVAILABLE);
        if (quantity < 1 || quantity > MAX_QUANTITY) return completed(Result.INVALID);

        UUID supplier = player.getUniqueId();
        return playerAction(supplier, () -> {
            BuyOrderBank bank = bank();
            if (bank == null) return Result.UNAVAILABLE;
            BuyOrder order = repository.get(orderId);
            if (order == null || order.status() != BuyOrder.Status.ACTIVE
                    || order.expiresAt() <= System.currentTimeMillis() || order.remaining() < quantity
                    || order.buyer().equals(supplier) || !allows(order.material())) return Result.UNAVAILABLE;
            if (repository.supplierDelivery(supplier) != null) return Result.PENDING;
            if (onMain(() -> player.isOnline() ? count(player, order.material()) : 0) < quantity) return Result.ITEMS;
            String account = bank.personalAccount(supplier);
            List<String> payload = onMain(() -> encodeItems(order.material(), quantity));
            var delivery = new BuyOrderDelivery(UUID.randomUUID(), order.id(), supplier, account, quantity,
                    payload, BuyOrderDelivery.Status.RESERVED);
            if (!repository.reserveDelivery(delivery, System.currentTimeMillis())) return Result.UNAVAILABLE;
            if (!onMain(() -> removeItems(player, order, delivery))) {
                repository.abortDelivery(order, delivery);
                return Result.ITEMS;
            }
            if (!repository.markRemoved(delivery)) return Result.PENDING;
            return payDelivery(bank, order, delivery);
        });
    }

    public CompletableFuture<Result> cancel(Player player, UUID id) {
        if (!canOpen(player)) return completed(Result.UNAVAILABLE);
        UUID owner = player.getUniqueId();
        return playerAction(owner, () -> {
            BuyOrderBank bank = bank();
            if (bank == null) return Result.UNAVAILABLE;
            BuyOrder order = repository.get(id);
            if (order == null || !order.buyer().equals(owner) || order.status() != BuyOrder.Status.ACTIVE
                    || !repository.markStatus(order, BuyOrder.Status.REFUNDING)) return Result.UNAVAILABLE;
            return refund(bank, order) == Result.OK ? Result.OK : Result.PENDING;
        });
    }

    public void maintain() {
        if (!isAvailable() || !maintaining.compareAndSet(false, true)) return;
        submit(() -> {
            BuyOrderBank bank = bank();
            if (bank == null) return null;
            for (BuyOrder order : repository.pending(System.currentTimeMillis())) {
                try {
                    switch (order.status()) {
                        case FUNDING -> fund(bank, order);
                        case ACTIVE -> {
                            if (repository.markStatus(order, BuyOrder.Status.REFUNDING)) refund(bank, order);
                        }
                        case REFUNDING -> refund(bank, order);
                        case DELIVERING -> recoverDelivery(bank, order);
                        default -> {}
                    }
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception error) {
                    plugin.getLogger().log(Level.WARNING, "Could not reconcile buy order " + order.id(), error);
                }
            }
            return null;
        }).whenComplete((ignored, error) -> maintaining.set(false));
    }

    public void recoverPlayer(Player player) {
        if (!isAvailable()) return;
        UUID supplier = player.getUniqueId();
        submit(() -> {
            BuyOrderBank bank = bank();
            if (bank == null) return null;
            BuyOrderDelivery delivery = repository.supplierDelivery(supplier);
            if (delivery != null) {
                BuyOrder order = repository.get(delivery.orderId());
                if (order != null && order.status() == BuyOrder.Status.DELIVERING) recoverDelivery(bank, order);
            } else {
                onMain(() -> {
                    if (player.isOnline()) player.getPersistentDataContainer().remove(removalMarker);
                    return null;
                });
            }
            return null;
        });
    }

    private Result fund(BuyOrderBank bank, BuyOrder order) throws Exception {
        if (order.expiresAt() <= System.currentTimeMillis() && bank.balance(order.escrow()) == 0) {
            repository.markStatus(order, BuyOrder.Status.REJECTED);
            return Result.UNAVAILABLE;
        }
        var result = bank.settle(order.escrow(), 0, order.remainingCents(), order.buyerAccount(),
                order.escrow(), order.buyer(), "Market: fund order " + order.id());
        return switch (result) {
            case DONE -> repository.markStatus(order, BuyOrder.Status.ACTIVE) ? Result.OK : Result.PENDING;
            case REJECTED -> {
                repository.markStatus(order, BuyOrder.Status.REJECTED);
                yield Result.FUNDS;
            }
            case PENDING -> Result.PENDING;
        };
    }

    private Result refund(BuyOrderBank bank, BuyOrder order) throws Exception {
        var result = bank.settle(order.escrow(), order.remainingCents(), 0, order.escrow(), order.buyerAccount(),
                order.id(), "Market: refund order " + order.id());
        if (result != BuyOrderBank.Transfer.DONE) return Result.PENDING;
        var current = repository.get(order.id());
        if (current == null || current.status() != BuyOrder.Status.REFUNDING) return Result.UNAVAILABLE;
        return repository.markStatus(current, BuyOrder.Status.CLOSED) ? Result.OK : Result.PENDING;
    }

    private void recoverDelivery(BuyOrderBank bank, BuyOrder order) throws Exception {
        BuyOrderDelivery delivery = repository.pendingDelivery(order.id());
        if (delivery == null) return;
        if (delivery.status() == BuyOrderDelivery.Status.RESERVED) {
            boolean didRemove = onMain(() -> {
                Player current = Bukkit.getPlayer(delivery.supplier());
                var holder = current == null ? Bukkit.getOfflinePlayer(delivery.supplier()) : current;
                String marker = holder.getPersistentDataContainer().get(removalMarker, PersistentDataType.STRING);
                if (!delivery.id().toString().equals(marker)) return false;
                if (current != null) current.saveData();
                return true;
            });
            if (!didRemove) {
                repository.abortDelivery(order, delivery);
                return;
            }
            if (!repository.markRemoved(delivery)) return;
        }
        payDelivery(bank, order, delivery);
    }

    private Result payDelivery(BuyOrderBank bank, BuyOrder order, BuyOrderDelivery delivery) throws Exception {
        long before = order.remainingCents();
        long after = before - Math.multiplyExact(order.unitCents(), delivery.quantity());
        var result = bank.settle(order.escrow(), before, after, order.escrow(), delivery.supplierAccount(),
                order.id(), "Market: deliver order " + order.id() + " (" + delivery.id() + ")");
        if (result != BuyOrderBank.Transfer.DONE) return Result.PENDING;
        if (!repository.commitDelivery(order, delivery, System.currentTimeMillis())) return Result.PENDING;
        // Player data can still contain the marker after its database transaction committed.
        // It is safe to remove on the next join or overwrite on a later delivery.
        return Result.OK;
    }

    public int count(Player player, Material material) {
        ItemStack template = new ItemStack(material);
        int quantity = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (matches(stack, template)) quantity += stack.getAmount();
        }
        return quantity;
    }

    private static boolean matches(ItemStack stack, ItemStack template) {
        return stack != null && InventoryUtil.isLegalStack(stack) && stack.isSimilar(template);
    }

    private boolean removeItems(Player player, BuyOrder order, BuyOrderDelivery delivery) {
        if (!player.isOnline() || !canDeliver(player) || !allows(order.material())) return false;
        ItemStack template = new ItemStack(order.material());
        ItemStack[] next = player.getInventory().getStorageContents();
        int needed = delivery.quantity();
        for (int slot = 0; slot < next.length && needed > 0; slot++) {
            ItemStack stack = next[slot];
            if (!matches(stack, template) || !plugin.getTransactionService().validateItem(stack).isValid()) continue;
            int amount = Math.min(needed, stack.getAmount());
            needed -= amount;
            if (amount == stack.getAmount()) {
                next[slot] = null;
            } else {
                ItemStack remainder = stack.clone();
                remainder.setAmount(stack.getAmount() - amount);
                next[slot] = remainder;
            }
        }
        if (needed != 0) return false;
        player.getInventory().setStorageContents(next);
        player.getPersistentDataContainer().set(removalMarker, PersistentDataType.STRING, delivery.id().toString());
        player.saveData();
        return true;
    }

    private List<String> encodeItems(Material material, int quantity) throws IOException {
        int stackSize = new ItemStack(material).getMaxStackSize();
        List<String> items = new ArrayList<>();
        for (int left = quantity; left > 0; left -= stackSize) {
            items.add(ItemSerializer.serialize(new ItemStack(material, Math.min(left, stackSize))));
        }
        return items;
    }

    private CompletableFuture<Result> playerAction(UUID player, Callable<Result> task) {
        if (!actions.add(player)) return completed(Result.PENDING);
        return submit(task).handle((result, error) -> {
            actions.remove(player);
            return error == null ? result : Result.PENDING;
        });
    }

    private static CompletableFuture<Result> completed(Result result) {
        return CompletableFuture.completedFuture(result);
    }

    private <T> CompletableFuture<T> submit(Callable<T> action) {
        var result = new CompletableFuture<T>();
        try {
            worker.execute(() -> {
                try {
                    result.complete(action.call());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    result.completeExceptionally(interrupted);
                } catch (Exception error) {
                    plugin.getLogger().log(Level.WARNING, "Buy order operation did not complete", error);
                    result.completeExceptionally(error);
                }
            });
        } catch (RejectedExecutionException stopped) {
            result.completeExceptionally(stopped);
        }
        return result;
    }

    private <T> T onMain(Callable<T> action) throws InterruptedException, ExecutionException {
        var result = new CompletableFuture<T>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                result.complete(action.call());
            } catch (Exception error) {
                result.completeExceptionally(error);
            }
        });
        return result.get();
    }

    public enum Result {
        OK, PENDING, UNAVAILABLE, INVALID, LIMIT, FUNDS, ITEMS
    }
}
