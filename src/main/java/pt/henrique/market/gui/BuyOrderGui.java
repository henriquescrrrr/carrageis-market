package pt.henrique.market.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import pt.henrique.market.Market;
import pt.henrique.market.model.BuyOrder;
import pt.henrique.market.servershop.gui.ShopSearch;
import pt.henrique.market.service.BuyOrderService;
import pt.henrique.market.util.ItemBuilder;
import pt.henrique.market.util.TextUtil;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

public final class BuyOrderGui {
    private static final int PAGE_SIZE = 45;
    private final Market plugin;
    private final BuyOrderService service;

    public BuyOrderGui(Market plugin, BuyOrderService service) {
        this.plugin = plugin;
        this.service = service;
    }

    public void open(Player player, boolean mine, int page) {
        Inventory previous = player.getOpenInventory().getTopInventory();
        service.list(mine ? player.getUniqueId() : null, PAGE_SIZE + 1, page * PAGE_SIZE)
                .whenComplete((rows, error) -> next(() -> {
                    if (!player.isOnline() || !service.canOpen(player)
                            || !player.getOpenInventory().getTopInventory().equals(previous)) return;
                    if (error != null) {
                        message(player, "unavailable");
                        return;
                    }
                    var menu = new Menu(player, mine ? "mine-title" : "title");
                    if (rows.isEmpty()) menu.info(22, Material.PAPER, "empty");
                    for (int slot = 0; slot < Math.min(rows.size(), PAGE_SIZE); slot++) {
                        BuyOrder order = rows.get(slot);
                        menu.action(slot, orderIcon(player, order), () -> details(player, order, mine, page));
                    }
                    if (page > 0) menu.previous(() -> open(player, mine, page - 1));
                    if (rows.size() > PAGE_SIZE) menu.more(() -> open(player, mine, page + 1));
                    if (service.canCreate(player)) {
                        menu.action(47, Material.WRITABLE_BOOK, "create-title",
                                () -> draft(player, new Draft(null, 64, 100, 24)));
                    }
                    menu.action(49, Material.BOOK, mine ? "title" : "mine-title", () -> open(player, !mine, 0));
                    menu.back(() -> plugin.getGuiManager().openCommunityMenu(player));
                    menu.show();
                }));
    }

    private void draft(Player player, Draft draft) {
        var menu = new Menu(player, "create-title");
        menu.action(10, draft.material() == null ? Material.CHEST : draft.material(), "choose-item",
                () -> materials(player, draft, "", 0));
        menu.action(12, new ItemBuilder(Material.PAPER).name(text(player, "quantity-title"))
                        .lore(String.valueOf(draft.quantity())).build(),
                () -> edit(player, "quantity-title", draft.quantity(), 1, BuyOrderService.MAX_QUANTITY, false,
                        () -> draft(player, draft),
                        value -> draft(player, new Draft(draft.material(), (int) value, draft.unitCents(), draft.hours()))));
        menu.action(14, new ItemBuilder(Material.GOLD_INGOT).name(text(player, "price-title"))
                        .lore(money(draft.unitCents())).build(),
                () -> edit(player, "price-title", draft.unitCents(), 1, BuyOrderService.MAX_UNIT_CENTS, true,
                        () -> draft(player, draft),
                        value -> draft(player, new Draft(draft.material(), draft.quantity(), value, draft.hours()))));
        menu.action(16, new ItemBuilder(Material.CLOCK).name(text(player, "duration-title"))
                        .lore(String.valueOf(draft.hours())).build(),
                () -> edit(player, "duration-title", draft.hours(), 1, 168, false,
                        () -> draft(player, draft),
                        value -> draft(player, new Draft(draft.material(), draft.quantity(), draft.unitCents(), (int) value))));
        if (draft.material() != null) {
            long total = draft.quantity() * draft.unitCents();
            menu.inventory.setItem(22, new ItemBuilder(draft.material())
                    .lore(line(player, "quantity", "quantity", draft.quantity()),
                            line(player, "escrow", "amount", money(total))).build());
            menu.action(49, Material.LIME_WOOL, "submit",
                    () -> complete(player, menu, service.create(player, draft.material(), draft.quantity(),
                            draft.unitCents(), draft.hours()), "posted", true));
        }
        menu.back(() -> open(player, false, 0));
        menu.show();
    }

    private void materials(Player player, Draft draft, String query, int page) {
        String normal = plugin.getMessageManager().getSearchAliasesP(player)
                .getOrDefault(query, query).toLowerCase(Locale.ROOT).replace(' ', '_');
        List<Material> materials = Arrays.stream(Material.values())
                .filter(service::allows)
                .filter(material -> material.name().toLowerCase(Locale.ROOT).contains(normal))
                .collect(Collectors.toList());
        var menu = new Menu(player, "choose-item");
        int lower = page * PAGE_SIZE;
        int upper = Math.min(materials.size(), lower + PAGE_SIZE);
        if (materials.isEmpty()) menu.info(22, Material.PAPER, "no-items");
        for (int index = lower; index < upper; index++) {
            var material = materials.get(index);
            menu.action(index - lower, new ItemStack(material),
                    () -> draft(player, new Draft(material, draft.quantity(), draft.unitCents(), draft.hours())));
        }
        if (page > 0) menu.previous(() -> materials(player, draft, query, page - 1));
        if (upper < materials.size()) menu.more(() -> materials(player, draft, query, page + 1));
        menu.action(49, Material.OAK_SIGN, "search", () -> ShopSearch.prompt(plugin, player,
                value -> materials(player, draft, value.trim().toLowerCase(Locale.ROOT), 0),
                () -> materials(player, draft, query, page)));
        menu.back(() -> draft(player, draft));
        menu.show();
    }

    private ItemStack orderIcon(Player player, BuyOrder order) {
        long minutes = Math.max(0, (order.expiresAt() - System.currentTimeMillis() + 59_999) / 60_000);
        return new ItemBuilder(order.material())
                .lore(line(player, "buyer", "name", order.buyerName()),
                        line(player, "remaining", "quantity", order.remaining()),
                        line(player, "per-unit", "amount", money(order.unitCents())),
                        line(player, "minutes-left", "minutes", minutes),
                        text(player, "state-" + order.status().name().toLowerCase(Locale.ROOT)))
                .build();
    }

    private void details(Player player, BuyOrder order, boolean mine, int page) {
        var menu = new Menu(player, "detail-title");
        menu.inventory.setItem(22, orderIcon(player, order));
        if (order.status() == BuyOrder.Status.ACTIVE) {
            if (order.buyer().equals(player.getUniqueId())) {
                menu.action(49, Material.RED_WOOL, "cancel-order",
                        () -> confirmCancel(player, order, mine, page));
            } else if (service.canDeliver(player) && service.allows(order.material())) {
                int deliverable = Math.min(order.remaining(), service.count(player, order.material()));
                if (deliverable > 0) {
                    menu.action(49, Material.LIME_WOOL, "deliver", () ->
                            edit(player, "deliver-title", deliverable, 1, deliverable, false,
                                    () -> details(player, order, mine, page),
                                    quantity -> confirmDelivery(player, order, mine, page, (int) quantity)));
                } else {
                    menu.info(49, Material.PAPER, "items");
                }
            }
        }
        menu.back(() -> open(player, mine, page));
        menu.show();
    }

    private void confirmDelivery(Player player, BuyOrder order, boolean mine, int page, int quantity) {
        var menu = new Menu(player, "deliver-title");
        menu.inventory.setItem(22, new ItemBuilder(order.material())
                .lore(line(player, "quantity", "quantity", quantity),
                        line(player, "payment", "amount", money(order.unitCents() * quantity))).build());
        menu.action(49, Material.LIME_WOOL, "deliver", () ->
                complete(player, menu, service.deliver(player, order.id(), quantity), "delivered", mine));
        menu.back(() -> details(player, order, mine, page));
        menu.show();
    }

    private void confirmCancel(Player player, BuyOrder order, boolean mine, int page) {
        var menu = new Menu(player, "cancel-order");
        menu.inventory.setItem(22, new ItemBuilder(order.material())
                .lore(line(player, "refund", "amount", money(order.remainingCents()))).build());
        menu.action(49, Material.RED_WOOL, "cancel-order",
                () -> complete(player, menu, service.cancel(player, order.id()), "cancelled", mine));
        menu.back(() -> details(player, order, mine, page));
        menu.show();
    }

    private void edit(Player player, String title, long value, long min, long max, boolean currency,
                      Runnable cancel, LongConsumer complete) {
        var menu = new Menu(player, title);
        long[] current = {value};
        Runnable render = () -> menu.inventory.setItem(13, new ItemBuilder(currency ? Material.GOLD_INGOT : Material.PAPER)
                .name(currency ? money(current[0]) : String.valueOf(current[0])).build());
        render.run();
        int[] steps = {1000, 100, 10, 1};
        for (int i = 0; i < steps.length; i++) {
            int step = steps[i];
            String label = currency ? money(step) : String.valueOf(step);
            menu.action(27 + i, new ItemBuilder(Material.RED_STAINED_GLASS_PANE).name("-" + label).build(), () -> {
                current[0] = Math.max(min, current[0] - step);
                render.run();
            });
            menu.action(35 - i, new ItemBuilder(Material.LIME_STAINED_GLASS_PANE).name("+" + label).build(), () -> {
                current[0] = Math.min(max, current[0] + step);
                render.run();
            });
        }
        menu.action(49, Material.LIME_WOOL, "confirm", () -> complete.accept(current[0]));
        menu.back(cancel);
        menu.show();
    }

    private void complete(Player player, Menu menu, CompletableFuture<BuyOrderService.Result> result,
                          String success, boolean mine) {
        menu.actions.remove(49);
        menu.info(49, Material.CLOCK, "pending");
        result.whenComplete((outcome, error) -> next(() -> {
            if (!player.isOnline()) return;
            message(player, error != null ? "pending" : outcome == BuyOrderService.Result.OK
                    ? success : outcome.name().toLowerCase(Locale.ROOT));
            if (menu.isOpen()) open(player, mine, 0);
        }));
    }

    private void next(Runnable action) {
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, action);
    }

    private String text(Player player, String key) {
        return plugin.getMessageManager().getRawP(player, "buy-orders." + key);
    }

    private String line(Player player, String key, String field, Object value) {
        return text(player, key).replace("{" + field + "}", String.valueOf(value));
    }

    private void message(Player player, String key) {
        player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "buy-orders." + key));
    }

    private String money(long cents) {
        return plugin.getMessageManager().formatCurrencyCents(cents);
    }

    private record Draft(Material material, int quantity, long unitCents, int hours) {}

    private final class Menu implements MarketGui {
        private final Player player;
        private final Inventory inventory;
        private final Map<Integer, Runnable> actions = new HashMap<>();

        private Menu(Player player, String title) {
            this.player = player;
            this.inventory = Bukkit.createInventory(this, 54, TextUtil.colorize(text(player, title)));
            ItemStack filler = new ItemBuilder(Material.GRAY_STAINED_GLASS_PANE).name(Component.empty()).build();
            for (int slot = PAGE_SIZE; slot < inventory.getSize(); slot++) inventory.setItem(slot, filler);
        }

        private void show() {
            if (!player.isOnline() || !service.canOpen(player)) return;
            player.openInventory(inventory);
            plugin.getGuiManager().registerGui(player.getUniqueId(), this);
        }

        private boolean isOpen() {
            return player.getOpenInventory().getTopInventory().getHolder() == this;
        }

        private void action(int slot, ItemStack icon, Runnable use) {
            inventory.setItem(slot, icon);
            actions.put(slot, use);
        }

        private void action(int slot, Material icon, String label, Runnable use) {
            action(slot, new ItemBuilder(icon).name(text(player, label)).build(), use);
        }

        private void info(int slot, Material icon, String label) {
            inventory.setItem(slot, new ItemBuilder(icon).name(text(player, label)).build());
        }

        private void previous(Runnable use) {
            action(45, Material.ARROW, "previous", use);
        }

        private void more(Runnable use) {
            action(51, Material.ARROW, "next", use);
        }

        private void back(Runnable use) {
            action(53, Material.BARRIER, "back", use);
        }

        @Override
        public void handleClick(InventoryClickEvent event) {
            event.setCancelled(true);
            if (event.getClick() != ClickType.LEFT || event.getRawSlot() < 0 || event.getRawSlot() >= inventory.getSize()
                    || !event.getWhoClicked().getUniqueId().equals(player.getUniqueId())) return;
            Runnable action = actions.get(event.getRawSlot());
            if (action == null) return;
            next(() -> {
                if (player.isOnline() && isOpen() && service.canOpen(player) && actions.get(event.getRawSlot()) == action) {
                    action.run();
                }
            });
        }

        @Override
        public GuiType getType() {
            return GuiType.BUY_ORDERS;
        }

        @Override
        public @NotNull Inventory getInventory() {
            return inventory;
        }
    }
}
