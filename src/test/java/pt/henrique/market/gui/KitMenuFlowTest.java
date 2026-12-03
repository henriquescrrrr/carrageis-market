package pt.henrique.market.gui;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Material;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import pt.henrique.market.Market;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KitMenuFlowTest {

    private ServerMock server;
    private Market plugin;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        var vault = MockBukkit.createMockPlugin("Vault");
        server.getServicesManager().register(Economy.class, new TestEconomy(), vault, ServicePriority.Normal);
        plugin = MockBukkit.load(Market.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void kitsAreDisabledByDefaultAndOldMenusCannotBypassTheSwitch() {
        PlayerMock player = server.addPlayer("Seller");
        ItemStack diamonds = new ItemStack(Material.DIAMOND, 3);
        ItemStack bread = new ItemStack(Material.BREAD, 2);
        player.getInventory().setItem(0, diamonds.clone());
        player.getInventory().setItem(1, bread.clone());

        assertFalse(plugin.getKitService().isEnabled());
        plugin.getKitService().open(player);
        var disabledTop = player.getOpenInventory().getTopInventory();
        assertTrue(disabledTop == null || !(disabledTop.getHolder() instanceof KitMenuGui));

        plugin.getConfig().set("kits.enabled", true);
        plugin.getKitService().createMenu(player, Map.of(0, diamonds, 1, bread));
        var view = player.getOpenInventory();
        var menu = assertInstanceOf(KitMenuGui.class, view.getTopInventory().getHolder());
        plugin.getConfig().set("kits.enabled", false);

        var click = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, 49,
                ClickType.LEFT, InventoryAction.PICKUP_ALL);
        menu.handleClick(click);
        server.getScheduler().performOneTick();
        assertTrue(click.isCancelled());
        assertSame(menu, player.getOpenInventory().getTopInventory().getHolder());

        plugin.getKitService().publish(player, Map.of(0, diamonds, 1, bread), 10);
        assertEquals(diamonds, player.getInventory().getItem(0));
        assertEquals(bread, player.getInventory().getItem(1));
    }

    @Test
    void ironTemplatePreviewsEightStacksWithExactlyThirtyTwoSteaks() {
        PlayerMock player = server.addPlayer("Seller");
        Material[] iron = {Material.IRON_HELMET, Material.IRON_CHESTPLATE, Material.IRON_LEGGINGS,
                Material.IRON_BOOTS, Material.IRON_SWORD, Material.IRON_AXE, Material.IRON_PICKAXE};
        for (int slot = 0; slot < iron.length; slot++) {
            player.getInventory().setItem(slot, new ItemStack(iron[slot]));
        }
        player.getInventory().setItem(7, new ItemStack(Material.COOKED_BEEF, 64));

        plugin.getConfig().set("kits.enabled", true);
        plugin.getKitService().createMenu(player, Map.of());
        click(player, 47);
        assertEquals(8, player.getOpenInventory().getTopInventory().getItem(0).getItemMeta().lore().size());
        click(player, 0);

        var preview = player.getOpenInventory().getTopInventory();
        for (int index = 0; index < iron.length; index++) {
            assertEquals(iron[index], preview.getItem(9 + index).getType());
        }
        assertEquals(Material.COOKED_BEEF, preview.getItem(16).getType());
        assertEquals(32, preview.getItem(16).getAmount());
        assertEquals(64, player.getInventory().getItem(7).getAmount());
    }

    private void click(PlayerMock player, int slot) {
        var view = player.getOpenInventory();
        var menu = assertInstanceOf(KitMenuGui.class, view.getTopInventory().getHolder());
        menu.handleClick(new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, slot,
                ClickType.LEFT, InventoryAction.PICKUP_ALL));
        server.getScheduler().performOneTick();
    }
}
