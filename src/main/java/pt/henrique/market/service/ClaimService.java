package pt.henrique.market.service;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import pt.henrique.market.Market;
import pt.henrique.market.model.ClaimItem;
import pt.henrique.market.util.InventoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;

/**
 * Service layer for managing claim storage.
 * Players claim items from expired listings, won auctions, etc.
 */
public class ClaimService {

    private final Market plugin;
    private final NamespacedKey receiptKey;
    private final Set<UUID> transfers = ConcurrentHashMap.newKeySet();

    public ClaimService(Market plugin) {
        this.plugin = plugin;
        receiptKey = new NamespacedKey(plugin, "claim-receipt");
    }

    /**
     * Gets all pending claim items for a player
     *
     * @param playerUuid The player's UUID
     * @return CompletableFuture with list of claim items
     */
    public CompletableFuture<List<ClaimItem>> getPlayerClaimItems(UUID playerUuid) {
        return plugin.getDatabaseManager().getPlayerClaimItems(playerUuid);
    }

    /**
     * Counts pending claim items for a player
     *
     * @param playerUuid The player's UUID
     * @return CompletableFuture with count
     */
    public CompletableFuture<Integer> countPlayerClaimItems(UUID playerUuid) {
        return plugin.getDatabaseManager().countPlayerClaimItems(playerUuid);
    }

    /**
     * Claims a single item
     *
     * @param claimId The claim item ID
     * @param player  The player claiming
     * @return CompletableFuture with claim result
     */
    public CompletableFuture<ClaimResult> claimItem(int claimId, Player player) {
        return plugin.getDatabaseManager().getPlayerClaimItems(player.getUniqueId())
                .thenCompose(items -> {
                    // Find the specific item
                    ClaimItem claimItem = items.stream()
                            .filter(i -> i.getId() == claimId)
                            .findFirst()
                            .orElse(null);

                    if (claimItem == null) {
                        return CompletableFuture.completedFuture(ClaimResult.NOT_FOUND);
                    }
                    if (requiresReceipt(claimItem)) {
                        return claimWithReceipt(player, List.of(claimItem)).thenApply(count -> switch (count) {
                            case -1 -> ClaimResult.FAILED;
                            case 0 -> ClaimResult.INVENTORY_FULL;
                            default -> ClaimResult.SUCCESS;
                        });
                    }

                    // Check inventory space
                    if (!InventoryUtil.hasSpace(player, claimItem.getItem())) {
                        return CompletableFuture.completedFuture(ClaimResult.INVENTORY_FULL);
                    }

                    // Remove from database first
                    return plugin.getDatabaseManager().removeClaimItem(claimId)
                            .thenApply(success -> {
                                if (!success) {
                                    return ClaimResult.FAILED;
                                }

                                // Give item to player on main thread
                                Bukkit.getScheduler().runTask(plugin, () -> {
                                    // Every leftover stack is re-stored, not just the first:
                                    // an item stored before the split fix can be several
                                    // stacks wide and must not lose the tail.
                                    for (ItemStack leftover : InventoryUtil.giveItemSplit(player, claimItem.getItem())) {
                                        plugin.getDatabaseManager().addClaimItem(new ClaimItem(
                                                player.getUniqueId(),
                                                leftover,
                                                claimItem.getReason(),
                                                claimItem.getSourceInfo()
                                        ));
                                    }
                                });

                                return ClaimResult.SUCCESS;
                            });
                });
    }

    /**
     * Claims all items for a player
     *
     * @param player The player claiming
     * @return CompletableFuture with number of items claimed
     */
    public CompletableFuture<Integer> claimAll(Player player) {
        return plugin.getDatabaseManager().getPlayerClaimItems(player.getUniqueId())
                .thenCompose(items -> {
                    var receipted = items.stream().filter(ClaimService::requiresReceipt).toList();
                    var older = items.stream().filter(item -> !requiresReceipt(item)).toList();
                    var delivered = receipted.isEmpty() ? CompletableFuture.completedFuture(0)
                            : claimWithReceipt(player, receipted);
                    return delivered.thenCombine(claimOlderItems(player, older),
                            (current, legacy) -> Math.max(current, 0) + legacy);
                });
    }

    private CompletableFuture<Integer> claimOlderItems(Player player, List<ClaimItem> items) {
        return CompletableFuture.supplyAsync(() -> {
                    int claimed = 0;

                    for (ClaimItem item : items) {
                        // Check if player has space
                        if (!InventoryUtil.hasSpace(player, item.getItem())) {
                            break; // Stop claiming if inventory is full
                        }

                        // Remove from database (atomic gate — only one caller wins per id)
                        boolean removed = plugin.getDatabaseManager().removeClaimItem(item.getId()).join();
                        if (removed) {
                            // Give item on main thread. The gives are deferred to the
                            // next tick, so the earlier hasSpace() checks all saw the
                            // pre-give inventory; if the real add overflows, re-store the
                            // leftover to claim storage instead of silently destroying it.
                            final ClaimItem claimed0 = item;
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                for (ItemStack leftover : InventoryUtil.giveItemSplit(player, claimed0.getItem())) {
                                    plugin.getDatabaseManager().addClaimItem(new ClaimItem(
                                            player.getUniqueId(),
                                            leftover,
                                            claimed0.getReason(),
                                            claimed0.getSourceInfo()
                                    ));
                                }
                            });
                            claimed++;
                        }
                    }

                    return claimed;
                });
    }

    public void recoverSavedClaims(Player player) {
        if (player.getPersistentDataContainer().has(receiptKey, PersistentDataType.INTEGER_ARRAY)) {
            claimWithReceipt(player, List.of());
        }
    }

    private static boolean requiresReceipt(ClaimItem item) {
        return switch (item.getReason()) {
            case BUY_ORDER, KIT_PURCHASE, CANCELLED_KIT, EXPIRED_KIT -> true;
            default -> false;
        };
    }

    private CompletableFuture<Integer> claimWithReceipt(Player player, List<ClaimItem> items) {
        UUID owner = player.getUniqueId();
        if (!transfers.add(owner)) return CompletableFuture.completedFuture(-1);

        return settleReceipt(player).thenCompose(ignored -> {
            if (items.isEmpty()) return CompletableFuture.completedFuture(0);
            Set<Integer> selected = items.stream().map(ClaimItem::getId).collect(java.util.stream.Collectors.toSet());
            return getPlayerClaimItems(owner).thenCompose(current -> {
                var remaining = current.stream().filter(item -> selected.contains(item.getId())).toList();
                if (remaining.isEmpty()) return CompletableFuture.completedFuture(0);
                return onMain(() -> deliver(player, remaining)).thenCompose(count -> count > 0
                        ? settleReceipt(player).thenApply(settled -> count) : CompletableFuture.completedFuture(count));
            });
        }).exceptionally(failure -> {
            plugin.getLogger().log(Level.WARNING, "Claim delivery needs another attempt for " + owner, failure);
            return -1;
        }).whenComplete((result, failure) -> transfers.remove(owner));
    }

    private CompletableFuture<Void> settleReceipt(Player player) {
        return onMain(() -> player.getPersistentDataContainer().get(receiptKey, PersistentDataType.INTEGER_ARRAY))
                .thenCompose(ids -> {
                    if (ids == null || ids.length == 0) return CompletableFuture.completedFuture(null);
                    return plugin.getDatabaseManager().retireDeliveredClaims(player.getUniqueId(), ids)
                            .thenCompose(ignored -> onMain(() -> {
                                if (player.isOnline()) player.getPersistentDataContainer().remove(receiptKey);
                                return null;
                            }));
                });
    }

    private int deliver(Player player, List<ClaimItem> items) {
        if (!player.isOnline() || player.isDead() || !player.hasPermission("market.claim")) return -1;

        ItemStack[] original = copyStorage(player);
        List<Integer> ids = new ArrayList<>();
        try {
            for (ClaimItem claim : items) {
                ItemStack[] before = copyStorage(player);
                if (!InventoryUtil.giveItemSplit(player, claim.getItem()).isEmpty()) {
                    player.getInventory().setStorageContents(before);
                    break;
                }
                ids.add(claim.getId());
            }
            if (ids.isEmpty()) return 0;

            // The inventory and receipt are saved together before the claim rows are retired.
            player.getPersistentDataContainer().set(receiptKey, PersistentDataType.INTEGER_ARRAY,
                    ids.stream().mapToInt(Integer::intValue).toArray());
            player.saveData();
            return ids.size();
        } catch (RuntimeException failure) {
            player.getInventory().setStorageContents(original);
            player.getPersistentDataContainer().remove(receiptKey);
            throw failure;
        }
    }

    private static ItemStack[] copyStorage(Player player) {
        return Arrays.stream(player.getInventory().getStorageContents())
                .map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }

    private <T> CompletableFuture<T> onMain(Supplier<T> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Runnable task = () -> {
            try {
                result.complete(operation.get());
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        };
        if (Bukkit.isPrimaryThread()) task.run();
        else Bukkit.getScheduler().runTask(plugin, task);
        return result;
    }

    /**
     * Adds an item to a player's claim storage
     *
     * @param playerUuid The player's UUID
     * @param item       The item to add
     * @param reason     The reason for the claim
     * @param sourceInfo Additional info about the source
     * @return CompletableFuture with the claim ID
     */
    public CompletableFuture<Integer> addClaimItem(UUID playerUuid, ItemStack item, ClaimItem.ClaimReason reason, String sourceInfo) {
        ClaimItem claimItem = new ClaimItem(playerUuid, item, reason, sourceInfo);
        return plugin.getDatabaseManager().addClaimItem(claimItem);
    }

    /**
     * Result of a claim attempt
     */
    public enum ClaimResult {
        SUCCESS,
        NOT_FOUND,
        INVENTORY_FULL,
        FAILED
    }
}

