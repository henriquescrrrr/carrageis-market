package pt.henrique.market.service;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import pt.henrique.market.Market;
import pt.henrique.market.db.KitRepository;
import pt.henrique.market.economy.EconomyManager;
import pt.henrique.market.gui.KitMenuGui;
import pt.henrique.market.model.Kit;
import pt.henrique.market.util.ItemSerializer;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class KitService {

    public static final int MAX_STACKS = 9;
    public static final int MIN_STACKS = 2;
    public static final int PAGE_SIZE = 45;

    private final Market plugin;
    private final KitRepository kits;
    private final NamespacedKey receiptKey;
    private final Set<UUID> sellerOperations = ConcurrentHashMap.newKeySet();
    private final Set<UUID> purchaseOperations = ConcurrentHashMap.newKeySet();

    public KitService(Market plugin) {
        this.plugin = plugin;
        this.kits = new KitRepository(plugin.getDatabaseManager());
        this.receiptKey = new NamespacedKey(plugin, "kit_inventory_receipt");
    }

    public void initialize() throws SQLException {
        kits.initialize();
    }

    public boolean isEnabled() {
        return plugin.getConfig().getBoolean("kits.enabled", false);
    }

    public void onJoin(Player player) {
        UUID seller = player.getUniqueId();
        if (!sellerOperations.add(seller)) return;
        var data = player.getPersistentDataContainer();
        String receipt = data.get(receiptKey, PersistentDataType.STRING);
        boolean enabled = isEnabled();
        db(() -> {
            if (receipt != null) {
                UUID id = UUID.fromString(receipt);
                if (enabled) {
                    kits.activate(id, seller);
                } else {
                    kits.returnPrepared(id, seller);
                }
            }
            kits.discardPreparations(seller);
            return null;
        }).whenComplete((ignored, error) -> {
            sellerOperations.remove(seller);
            if (error == null && receipt != null) clearReceipt(player, receipt);
            if (error != null) logFailure("recovering a kit for " + seller, error);
        });
    }

    public void expire() {
        db(() -> {
            kits.expire(System.currentTimeMillis());
            return null;
        }).exceptionally(error -> {
            logFailure("expiring kits", error);
            return null;
        });
    }

    public void open(Player player) {
        browse(player, false, 0);
    }

    public void openMyKits(Player player) {
        browse(player, true, 0);
    }

    public void browse(Player player, boolean own, int page) {
        if (own ? !player.hasPermission("market.use") : !canUseKits(player, false)) return;
        if (page < 0 || page > Integer.MAX_VALUE / PAGE_SIZE) return;
        var previous = player.getOpenInventory().getTopInventory();
        UUID owner = own ? player.getUniqueId() : null;
        db(() -> kits.browse(owner, System.currentTimeMillis(), PAGE_SIZE + 1, page * PAGE_SIZE))
                .whenComplete((listings, error) -> {
                    if (error != null) {
                        fail(player, "browsing kits", error);
                    } else {
                        onMain(player, () -> {
                            if (!Objects.equals(previous, player.getOpenInventory().getTopInventory())) return;
                            if (own ? player.hasPermission("market.use") : canUseKits(player, false)) {
                                new KitMenuGui(plugin, this, player).browse(listings, own, page);
                            }
                        });
                    }
                });
    }

    public void createMenu(Player player, Map<Integer, ItemStack> selected) {
        if (canUseKits(player, true)) {
            new KitMenuGui(plugin, this, player).create(selected);
        }
    }

    public List<Template> templates() {
        var templates = plugin.getConfig().getConfigurationSection("kits.templates");
        if (templates == null) return List.of();
        List<Template> result = new ArrayList<>();
        for (String id : templates.getKeys(false)) {
            var template = templates.getConfigurationSection(id);
            if (template == null) continue;
            var items = template.getConfigurationSection("items");
            if (items == null) continue;

            Map<Material, Integer> quantities = new LinkedHashMap<>();
            int minimumStacks = 0;
            for (String key : items.getKeys(false)) {
                Material material = Material.matchMaterial(key);
                int amount = items.isInt(key) ? items.getInt(key) : 0;
                if (material == null || material.isLegacy() || !material.isItem() || material.isAir() || amount <= 0
                        || quantities.putIfAbsent(material, amount) != null) {
                    minimumStacks = MAX_STACKS + 1;
                    break;
                }
                int maxStack = new ItemStack(material).getMaxStackSize();
                long stacks = ((long) amount + maxStack - 1) / maxStack;
                if (stacks > MAX_STACKS - minimumStacks) {
                    minimumStacks = MAX_STACKS + 1;
                    break;
                }
                minimumStacks += (int) stacks;
            }
            if (!quantities.isEmpty() && minimumStacks <= MAX_STACKS) {
                result.add(new Template(id, template.getString("name", ""), Collections.unmodifiableMap(quantities)));
            }
        }
        return List.copyOf(result);
    }

    public void openTemplates(Player player, Map<Integer, ItemStack> previousSelection, int page) {
        if (canUseKits(player, true)) {
            new KitMenuGui(plugin, this, player).templates(templates(), previousSelection, page);
        }
    }

    public void selectTemplate(Player player, String id) {
        if (!canUseKits(player, true)) return;
        var template = templates().stream().filter(entry -> entry.id().equals(id)).findFirst();
        if (template.isEmpty()) {
            message(player, "template-empty");
            return;
        }
        var selected = findTemplateItems(player.getInventory().getStorageContents(), template.get());
        if (selected.size() < MIN_STACKS || selected.size() > MAX_STACKS || !validStacks(selected)) {
            message(player, "template-missing");
            return;
        }
        createMenu(player, selected);
    }

    private static Map<Integer, ItemStack> findTemplateItems(ItemStack[] inventory, Template template) {
        Map<Integer, ItemStack> selected = new LinkedHashMap<>();
        for (var entry : template.items().entrySet()) {
            ItemStack plain = new ItemStack(entry.getKey());
            int remaining = entry.getValue();
            for (int slot = 0; slot < inventory.length && remaining > 0; slot++) {
                ItemStack stack = inventory[slot];
                if (stack == null || !plain.isSimilar(stack)) continue;
                int amount = Math.min(remaining, stack.getAmount());
                if (amount <= 0) continue;
                ItemStack portion = stack.clone();
                portion.setAmount(amount);
                selected.put(slot, portion);
                remaining -= amount;
            }
            if (remaining > 0) return Map.of();
        }
        return selected;
    }

    public record Template(String id, String name, Map<Material, Integer> items) {}

    public void detail(Player player, UUID id, boolean own, int page) {
        if (!own && !canUseKits(player, false)) return;
        if (own && !player.hasPermission("market.use")) return;
        var previous = player.getOpenInventory().getTopInventory();
        db(() -> kits.findActive(id)).whenComplete((result, error) -> {
            if (error != null) {
                fail(player, "loading kit " + id, error);
                return;
            }
            onMain(player, () -> {
                if (!Objects.equals(previous, player.getOpenInventory().getTopInventory())) return;
                var kit = result.filter(entry -> own ? entry.seller().equals(player.getUniqueId())
                        : entry.expiresAt() > System.currentTimeMillis());
                if (kit.isEmpty()) {
                    message(player, "unavailable");
                    browse(player, own, page);
                    return;
                }
                if (own ? player.hasPermission("market.use") : canUseKits(player, false)) {
                    List<ItemStack> contents = decode(kit.get());
                    if (contents.isEmpty()) {
                        message(player, "unavailable");
                        return;
                    }
                    new KitMenuGui(plugin, this, player).details(kit.get(), contents, own, page);
                }
            });
        });
    }

    public void publish(Player player, Map<Integer, ItemStack> selected, double price) {
        if (!canUseKits(player, true)) return;
        if (selected.size() < MIN_STACKS || selected.size() > MAX_STACKS) {
            message(player, "selection-count");
            return;
        }
        if (!Double.isFinite(price) || !plugin.getTransactionService().validateListingPrice(price)) {
            message(player, "invalid-price");
            return;
        }
        long priceCents;
        try {
            priceCents = EconomyManager.toCents(price);
        } catch (ArithmeticException error) {
            message(player, "invalid-price");
            return;
        }
        if (priceCents <= 0) {
            message(player, "invalid-price");
            return;
        }
        if (!matchesInventory(player, selected) || !validStacks(selected)) {
            message(player, "selection-changed");
            return;
        }
        UUID seller = player.getUniqueId();
        Map<Integer, ItemStack> captured = Map.copyOf(selected);
        List<String> data = new ArrayList<>();
        try {
            for (var entry : captured.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
                String serialized = ItemSerializer.serialize(entry.getValue());
                if (serialized.length() > 60_000) {
                    message(player, "invalid-item");
                    return;
                }
                data.add(serialized);
            }
        } catch (IOException error) {
            fail(player, "serializing kit items", error);
            return;
        }
        if (player.getPersistentDataContainer().has(receiptKey, PersistentDataType.STRING)) {
            onJoin(player);
            message(player, "busy");
            return;
        }
        if (!sellerOperations.add(seller)) {
            message(player, "busy");
            return;
        }
        var config = plugin.getConfigManager();
        long expiresAt = Instant.now().plus(Math.max(1, config.getDefaultDurationHours()), ChronoUnit.HOURS)
                .toEpochMilli();
        Kit kit = new Kit(UUID.randomUUID(), seller, player.getName(), priceCents, expiresAt, data);
        long now = System.currentTimeMillis();
        int maxListings = config.getMaxListingsPerPlayer();
        int cooldown = config.getListingCooldown();
        db(() -> kits.prepare(kit, now, maxListings, cooldown)).whenComplete((prepared, error) -> {
            if (error != null || !prepared) {
                sellerOperations.remove(seller);
                if (error != null) fail(player, "preparing kit " + kit.id(), error);
                else onMain(player, () -> message(player, "listing-limit"));
                return;
            }
            nextTick(() -> captureItems(player, kit, captured));
        });
    }

    private void captureItems(Player player, Kit kit, Map<Integer, ItemStack> selected) {
        if (!player.isOnline() || !canUseKits(player, true) || !matchesInventory(player, selected)
                || !validStacks(selected)) {
            db(() -> {
                kits.discardPreparations(kit.seller());
                return null;
            }).whenComplete((ignored, error) -> {
                sellerOperations.remove(kit.seller());
                if (error != null) fail(player, "discarding kit " + kit.id(), error);
                else onMain(player, () -> message(player, "selection-changed"));
            });
            return;
        }

        var inventory = player.getInventory();
        var persistentData = player.getPersistentDataContainer();
        String receipt = kit.id().toString();
        Map<Integer, ItemStack> originals = new LinkedHashMap<>();
        selected.forEach((slot, stack) -> {
            ItemStack original = inventory.getItem(slot).clone();
            originals.put(slot, original);
            int left = original.getAmount() - stack.getAmount();
            ItemStack remainder = left == 0 ? null : original.clone();
            if (remainder != null) remainder.setAmount(left);
            inventory.setItem(slot, remainder);
        });
        persistentData.set(receiptKey, PersistentDataType.STRING, receipt);
        try {
            // The inventory and receipt are persisted together in the player snapshot.
            player.saveData();
        } catch (RuntimeException error) {
            originals.forEach(inventory::setItem);
            persistentData.remove(receiptKey);
            sellerOperations.remove(kit.seller());
            fail(player, "saving the inventory receipt for kit " + kit.id(), error);
            return;
        }

        db(() -> kits.activate(kit.id(), kit.seller())).whenComplete((activated, error) -> {
            sellerOperations.remove(kit.seller());
            if (error != null) {
                fail(player, "activating recoverable kit " + kit.id(), error);
                return;
            }
            clearReceipt(player, receipt);
            onMain(player, () -> message(player, activated ? "published" : "unavailable"));
        });
    }

    public void buy(Player player, Kit kit) {
        if (!canUseKits(player, false) || kit.seller().equals(player.getUniqueId())) return;
        if (!purchaseOperations.add(kit.id())) {
            message(player, "busy");
            return;
        }
        UUID buyer = player.getUniqueId();
        long proceeds = Math.max(0, Math.min(kit.priceCents(), EconomyManager.toCents(plugin.getTransactionService()
                .calculateListingEarnings(EconomyManager.toDouble(kit.priceCents())))));
        var chargeAttempted = new AtomicBoolean();
        plugin.getEconomyManager().getBalanceCents(buyer).thenCompose(balance -> {
            if (balance < kit.priceCents()) return CompletableFuture.completedFuture("insufficient-funds");
            return db(() -> kits.reservePurchase(kit, buyer, proceeds, System.currentTimeMillis()))
                    .thenCompose(reserved -> reserved ? chargeIfAllowed(player, kit, chargeAttempted)
                            : CompletableFuture.completedFuture("unavailable"));
        }).whenComplete((outcome, error) -> {
            purchaseOperations.remove(kit.id());
            if (error != null) {
                logFailure("buying kit " + kit.id(), error);
                onMain(player, () -> purchaseMessage(player, kit, chargeAttempted.get() ? "charge-pending" : "error"));
                return;
            }
            onMain(player, () -> {
                purchaseMessage(player, kit, outcome);
                if (outcome.equals("bought") && plugin.getConfigManager().isNotifyOnSale()) {
                    Player seller = Bukkit.getPlayer(kit.seller());
                    if (seller != null && proceeds > 0) {
                        seller.sendMessage(plugin.getMessageManager().getPrefixedP(seller, "kit-menu.sold",
                                "price", plugin.getMessageManager().formatCurrencyCents(proceeds)));
                    }
                }
            });
        });
    }

    private CompletableFuture<String> chargeIfAllowed(Player player, Kit kit, AtomicBoolean attempted) {
        UUID buyer = player.getUniqueId();
        var allowed = new CompletableFuture<Boolean>();
        nextTick(() -> allowed.complete(player.isOnline() && isEnabled() && player.hasPermission("market.use")
                && player.hasPermission("market.community") && kit.expiresAt() > System.currentTimeMillis()));
        return allowed.thenCompose(canCharge -> {
            if (!canCharge) {
                return db(() -> {
                    kits.releasePurchase(kit.id(), buyer);
                    return "unavailable";
                });
            }
            attempted.set(true);
            String reference = "Market kit " + kit.id();
            plugin.getLogger().info(() -> "Charging " + buyer + " " + kit.priceCents() + " cents for " + reference);
            return plugin.getEconomyManager().withdrawCents(buyer, kit.priceCents(), reference).thenCompose(paid -> {
                if (!paid) {
                    // The provider can return false for an uncertain external failure. Never retry a debit blindly.
                    plugin.getLogger().warning(reference + " needs charge reconciliation for " + buyer);
                    return CompletableFuture.completedFuture("charge-pending");
                }
                return db(() -> kits.finishPurchase(kit.id(), buyer) ? "bought" : "charge-pending");
            });
        });
    }

    public void cancel(Player player, Kit kit) {
        UUID seller = player.getUniqueId();
        if (!player.hasPermission("market.use") || !kit.seller().equals(seller)) return;
        db(() -> kits.cancel(kit.id(), seller)).whenComplete((cancelled, error) -> {
            if (error != null) fail(player, "cancelling kit " + kit.id(), error);
            else onMain(player, () -> {
                message(player, cancelled ? "returned" : "unavailable");
                if (isKitMenuOpen(player)) openMyKits(player);
            });
        });
    }

    public CompletableFuture<Optional<KitRepository.PendingPurchase>> inspectPurchase(UUID id) {
        return db(() -> kits.inspectPurchase(id));
    }

    public CompletableFuture<Boolean> resolvePurchase(UUID id, boolean charged) {
        if (!purchaseOperations.add(id)) return CompletableFuture.completedFuture(false);
        return db(() -> {
            var pending = kits.inspectPurchase(id);
            if (pending.isEmpty()) return false;
            UUID buyer = pending.get().buyer();
            return charged ? kits.finishPurchase(id, buyer) : kits.releasePurchase(id, buyer);
        }).whenComplete((ok, error) -> purchaseOperations.remove(id));
    }

    private boolean canUseKits(Player player, boolean selling) {
        if (!isEnabled()) {
            message(player, "disabled");
            return false;
        }
        if (!player.hasPermission("market.use") || !player.hasPermission("market.community")
                || (selling && !player.hasPermission("market.sell"))) {
            player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "messages.no-permission"));
            return false;
        }
        return true;
    }

    private boolean validStacks(Map<Integer, ItemStack> selected) {
        for (ItemStack stack : selected.values()) {
            if (stack.getAmount() <= 0 || stack.getAmount() > stack.getMaxStackSize()
                    || !plugin.getTransactionService().validateItem(stack).isValid()) return false;
        }
        return true;
    }

    private static boolean matchesInventory(Player player, Map<Integer, ItemStack> selected) {
        int storageSize = player.getInventory().getStorageContents().length;
        for (var entry : selected.entrySet()) {
            int slot = entry.getKey();
            if (slot < 0 || slot >= storageSize) return false;
            ItemStack current = player.getInventory().getItem(slot);
            ItemStack requested = entry.getValue();
            if (current == null || current.getAmount() < requested.getAmount() || !requested.isSimilar(current)) {
                return false;
            }
        }
        return true;
    }

    private static List<ItemStack> decode(Kit kit) {
        List<ItemStack> items = new ArrayList<>();
        for (String encoded : kit.serializedStacks()) {
            ItemStack stack = ItemSerializer.deserializeSafe(encoded);
            if (stack == null || stack.getType().isAir()) return Collections.emptyList();
            items.add(stack);
        }
        return items;
    }

    private void clearReceipt(Player player, String expected) {
        onMain(player, () -> {
            var data = player.getPersistentDataContainer();
            if (expected.equals(data.get(receiptKey, PersistentDataType.STRING))) data.remove(receiptKey);
        });
    }

    private void purchaseMessage(Player player, Kit kit, String outcome) {
        player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "kit-menu." + outcome,
                "id", kit.id().toString()));
        if (isKitMenuOpen(player)) open(player);
    }

    private static boolean isKitMenuOpen(Player player) {
        var top = player.getOpenInventory().getTopInventory();
        return top != null && top.getHolder() instanceof KitMenuGui;
    }

    public void message(Player player, String key) {
        player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "kit-menu." + key));
    }

    private void fail(Player player, String activity, Throwable error) {
        logFailure(activity, error);
        onMain(player, () -> message(player, "error"));
    }

    private void logFailure(String activity, Throwable error) {
        plugin.getLogger().log(Level.WARNING, "Failed while " + activity, error);
    }

    private void onMain(Player player, Runnable action) {
        nextTick(() -> {
            if (player.isOnline()) action.run();
        });
    }

    private void nextTick(Runnable action) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, action);
    }

    private static <T> CompletableFuture<T> db(SqlCall<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return operation.call();
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        });
    }

    @FunctionalInterface
    private interface SqlCall<T> {
        T call() throws SQLException;
    }
}
