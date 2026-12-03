package pt.henrique.market.gui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import pt.henrique.market.Market;
import pt.henrique.market.model.Kit;
import pt.henrique.market.service.KitService;
import pt.henrique.market.util.ItemBuilder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class KitMenuGui implements MarketGui {

    private static final int INVENTORY_SIZE = 54;
    private static final int SELECTION_FIRST_SLOT = 9;
    private static final int PREVIOUS_SLOT = 45;
    private static final int SWITCH_LIST_SLOT = 46;
    private static final int CLAIM_SLOT = 47;
    private static final int TEMPLATES_SLOT = 47;
    private static final int ACTION_SLOT = 49;
    private static final int NEXT_SLOT = 50;
    private static final int BACK_SLOT = 53;

    private final Market plugin;
    private final KitService service;
    private final Player player;
    private final Map<Integer, ItemStack> selected = new LinkedHashMap<>();
    private final Map<Integer, Runnable> actions = new LinkedHashMap<>();

    private Inventory inventory;
    private boolean selecting;
    private boolean scheduled;

    public KitMenuGui(Market plugin, KitService service, Player player) {
        this.plugin = plugin;
        this.service = service;
        this.player = player;
    }

    public void browse(List<Kit> kits, boolean own, int page) {
        setup(own ? "mine-title" : "title");
        for (int slot = 0; slot < Math.min(kits.size(), KitService.PAGE_SIZE); slot++) {
            Kit kit = kits.get(slot);
            add(slot, new ItemBuilder(Material.BUNDLE)
                    .name(label("listing", "seller", kit.sellerName()))
                    .lore(label("price", "price", price(kit)), label("view-contents"))
                    .build(), () -> service.detail(player, kit.id(), own, page));
        }
        if (kits.isEmpty()) {
            inventory.setItem(22, icon(Material.PAPER, own ? "empty-mine" : "empty"));
        }
        if (page > 0) {
            add(PREVIOUS_SLOT, icon(Material.ARROW, "previous"), () -> service.browse(player, own, page - 1));
        }
        if (kits.size() > KitService.PAGE_SIZE) {
            add(NEXT_SLOT, icon(Material.ARROW, "next"), () -> service.browse(player, own, page + 1));
        }
        if (!own || (service.isEnabled() && player.hasPermission("market.community"))) {
            add(SWITCH_LIST_SLOT, icon(Material.BOOK, own ? "browse" : "my-kits"),
                    () -> service.browse(player, !own, 0));
        }
        if (own && player.hasPermission("market.claim")) {
            add(CLAIM_SLOT, icon(Material.CHEST, "claim"), () -> {
                if (player.hasPermission("market.claim")) plugin.getGuiManager().openClaim(player);
            });
        }
        if (service.isEnabled() && player.hasPermission("market.community") && player.hasPermission("market.sell")) {
            add(ACTION_SLOT, icon(Material.WRITABLE_BOOK, "create"), () -> service.createMenu(player, Map.of()));
        }
        add(BACK_SLOT, back(), () -> plugin.getGuiManager().openCommunityMenu(player));
        show();
    }

    public void create(Map<Integer, ItemStack> previousSelection) {
        setup("create-title");
        selecting = true;
        selected.putAll(previousSelection);
        inventory.setItem(4, new ItemBuilder(Material.BOOK)
                .name(label("select-stacks"))
                .lore(label("select-hint"), label("remove-hint"))
                .build());
        renderSelection();
        if (!service.templates().isEmpty()) {
            add(TEMPLATES_SLOT, icon(Material.BOOK, "templates"),
                    () -> service.openTemplates(player, Map.copyOf(selected), 0));
        }
        add(BACK_SLOT, back(), () -> service.open(player));
        show();
    }

    public void templates(List<KitService.Template> templates, Map<Integer, ItemStack> previousSelection, int page) {
        setup("template-title");
        int first = page * KitService.PAGE_SIZE;
        int last = Math.min(templates.size(), first + KitService.PAGE_SIZE);
        for (int index = first; index < last; index++) {
            var template = templates.get(index);
            add(index - first, templateIcon(template), () -> service.selectTemplate(player, template.id()));
        }
        if (templates.isEmpty()) inventory.setItem(22, icon(Material.PAPER, "template-empty"));
        if (page > 0) {
            add(PREVIOUS_SLOT, icon(Material.ARROW, "previous"),
                    () -> service.openTemplates(player, previousSelection, page - 1));
        }
        if (last < templates.size()) {
            add(NEXT_SLOT, icon(Material.ARROW, "next"),
                    () -> service.openTemplates(player, previousSelection, page + 1));
        }
        add(BACK_SLOT, back(), () -> service.createMenu(player, previousSelection));
        show();
    }

    private ItemStack templateIcon(KitService.Template template) {
        String title = template.name();
        if (title.isBlank()) title = template.id().equals("iron-starter") ? label("iron-starter") : template.id();
        var firstItem = template.items().keySet().iterator().next();
        ItemStack icon = new ItemBuilder(firstItem).name(title).build();
        var meta = icon.getItemMeta();
        meta.lore(template.items().entrySet().stream()
                .map(entry -> Component.translatable(entry.getKey().translationKey())
                        .append(Component.text(" ×" + entry.getValue()))
                        .color(NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false))
                .toList());
        icon.setItemMeta(meta);
        return icon;
    }

    public void details(Kit kit, List<ItemStack> contents, boolean own, int page) {
        setup("detail-title");
        inventory.setItem(4, new ItemBuilder(Material.BUNDLE)
                .name(label("listing", "seller", kit.sellerName()))
                .lore(label("price", "price", price(kit)))
                .build());
        for (int slot = 0; slot < contents.size(); slot++) {
            inventory.setItem(SELECTION_FIRST_SLOT + slot, preview(contents.get(slot)));
        }
        if (kit.seller().equals(player.getUniqueId())) {
            add(ACTION_SLOT, icon(Material.BARRIER, "return-kit"), () -> service.cancel(player, kit));
        } else {
            add(ACTION_SLOT, new ItemBuilder(Material.EMERALD)
                    .name(label("buy"))
                    .lore(label("price", "price", price(kit)))
                    .build(), () -> service.buy(player, kit));
        }
        add(BACK_SLOT, back(), () -> service.browse(player, own, page));
        show();
    }

    private void setup(String title) {
        inventory = Bukkit.createInventory(this, INVENTORY_SIZE,
                plugin.getMessageManager().getP(player, "kit-menu." + title));
        ItemStack filler = filler();
        for (int slot = KitService.PAGE_SIZE; slot < INVENTORY_SIZE; slot++) inventory.setItem(slot, filler);
    }

    private void show() {
        player.openInventory(inventory);
        plugin.getGuiManager().registerGui(player.getUniqueId(), this);
    }

    private void renderSelection() {
        var slots = new ArrayList<>(selected.keySet());
        for (int i = 0; i < KitService.MAX_STACKS; i++) {
            int rawSlot = SELECTION_FIRST_SLOT + i;
            actions.remove(rawSlot);
            inventory.setItem(rawSlot, null);
            if (i < slots.size()) {
                int selectedSlot = slots.get(i);
                add(rawSlot, preview(selected.get(selectedSlot)), () -> {
                    selected.remove(selectedSlot);
                    renderSelection();
                });
            }
        }
        actions.remove(ACTION_SLOT);
        if (selected.size() < KitService.MIN_STACKS) {
            inventory.setItem(ACTION_SLOT, icon(Material.GRAY_DYE, "selection-count"));
        } else {
            add(ACTION_SLOT, icon(Material.GOLD_INGOT, "set-price"), this::askPrice);
        }
    }

    private void askPrice() {
        if (!service.isEnabled()) {
            service.message(player, "disabled");
            return;
        }
        double min = Math.max(0.01, plugin.getConfigManager().getMinPrice());
        double max = plugin.getConfigManager().getMaxPrice();
        Map<Integer, ItemStack> selection = Map.copyOf(selected);
        new NumberInputGui(plugin, plugin.getGuiManager(), value -> {
            if (value < 0) {
                Bukkit.getScheduler().runTask(plugin, () -> service.createMenu(player, selection));
            } else {
                Bukkit.getScheduler().runTask(plugin, () -> service.publish(player, selection, value));
            }
        }, min, min, max, label("price-title")).open(player);
    }

    private void toggleSelection(int playerSlot) {
        ItemStack item = player.getInventory().getItem(playerSlot);
        if (!service.isEnabled()) {
            service.message(player, "disabled");
        } else if (selected.remove(playerSlot) != null) {
            renderSelection();
        } else if (item != null && !item.getType().isAir()) {
            if (selected.size() >= KitService.MAX_STACKS) {
                service.message(player, "selection-full");
            } else if (!plugin.getTransactionService().validateItem(item).isValid()) {
                service.message(player, "invalid-item");
            } else {
                selected.put(playerSlot, item.clone());
                renderSelection();
            }
        }
    }

    @Override
    public void handleClick(InventoryClickEvent event) {
        event.setCancelled(true);
        if (!player.getUniqueId().equals(event.getWhoClicked().getUniqueId()) || scheduled
                || event.getClick() != ClickType.LEFT) return;
        int rawSlot = event.getRawSlot();
        if (rawSlot < 0) return;
        Runnable action = actions.get(rawSlot);
        if (rawSlot >= inventory.getSize() && selecting && event.getClickedInventory() != null) {
            int slot = event.getSlot();
            if (slot >= 0 && slot < player.getInventory().getStorageContents().length) {
                action = () -> toggleSelection(slot);
            }
        }
        if (action == null) return;
        Runnable selectedAction = action;
        scheduled = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            scheduled = false;
            var top = player.getOpenInventory().getTopInventory();
            if (player.isOnline() && top != null && top.getHolder() == this) {
                selectedAction.run();
            }
        });
    }

    private void add(int slot, ItemStack stack, Runnable action) {
        inventory.setItem(slot, stack);
        actions.put(slot, action);
    }

    private ItemStack preview(ItemStack stack) {
        return new ItemBuilder(stack).addLore(label("amount", "amount", Integer.toString(stack.getAmount()))).build();
    }

    private String price(Kit kit) {
        return plugin.getMessageManager().formatCurrencyCents(kit.priceCents());
    }

    private String label(String key, String placeholder, String value) {
        return label(key).replace("{" + placeholder + "}", value);
    }

    private String label(String key) {
        return plugin.getMessageManager().getRawP(player, "kit-menu." + key);
    }

    private ItemStack icon(Material material, String key) {
        return new ItemBuilder(material).name(label(key)).build();
    }

    private ItemStack filler() {
        return new ItemBuilder(Material.GRAY_STAINED_GLASS_PANE).name(" ").build();
    }

    private ItemStack back() {
        return new ItemBuilder(Material.BARRIER).name(plugin.getMessageManager().getButtonP(player, "back")).build();
    }

    @Override
    public GuiType getType() {
        return GuiType.KITS;
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventory;
    }
}
