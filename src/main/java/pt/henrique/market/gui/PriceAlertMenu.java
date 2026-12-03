package pt.henrique.market.gui;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import pt.henrique.market.Market;
import pt.henrique.market.util.ItemBuilder;
import pt.henrique.market.util.TextUtil;

import java.util.HashMap;
import java.util.Map;

public final class PriceAlertMenu implements MarketGui {
    public static final int GRID_SIZE = 45;
    private static final int INVENTORY_SIZE = 54;

    private final Market plugin;
    private final Player player;
    private final Inventory inventory;
    private final Map<Integer, Runnable> actions = new HashMap<>();

    public PriceAlertMenu(Market plugin, Player player, String title) {
        this.plugin = plugin;
        this.player = player;
        inventory = Bukkit.createInventory(this, INVENTORY_SIZE, TextUtil.colorize(title));
        ItemStack filler = new ItemBuilder(Material.GRAY_STAINED_GLASS_PANE).name(" ").build();
        for (int slot = GRID_SIZE; slot < INVENTORY_SIZE; slot++) {
            inventory.setItem(slot, filler);
        }
    }

    public void item(int slot, ItemStack item) {
        inventory.setItem(slot, item);
    }

    public void button(int slot, ItemStack item, Runnable action) {
        item(slot, item);
        actions.put(slot, action);
    }

    public void open() {
        player.openInventory(inventory);
        plugin.getGuiManager().registerGui(player.getUniqueId(), this);
    }

    @Override
    public void handleClick(InventoryClickEvent event) {
        event.setCancelled(true);
        int slot = event.getRawSlot();
        if (event.getWhoClicked() != player || slot < 0 || slot >= INVENTORY_SIZE
                || event.getClick() != ClickType.LEFT) {
            return;
        }

        Runnable action = actions.get(slot);
        if (action != null) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (player.isOnline() && player.hasPermission("market.use")
                        && player.hasPermission("market.community")
                        && player.getOpenInventory().getTopInventory().getHolder() == this) {
                    action.run();
                }
            });
        }
    }

    @Override
    public GuiType getType() {
        return GuiType.PRICE_ALERTS;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
