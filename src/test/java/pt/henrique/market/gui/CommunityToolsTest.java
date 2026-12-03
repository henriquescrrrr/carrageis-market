package pt.henrique.market.gui;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Material;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import pt.henrique.market.Market;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class CommunityToolsTest {
    private static final int COMMUNITY_SLOT = 22;
    private static final int PRICE_ALERTS_SLOT = 33;
    private static final int KITS_SLOT = 40;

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
    void communityMenuHidesKitsUntilAnAdministratorEnablesThem() throws InterruptedException {
        var player = server.addPlayer("Buyer");
        assertFalse(plugin.getConfig().getBoolean("kits.enabled"));
        assertFalse(plugin.getBuyOrderService().isAvailable());
        Inventory community = openCommunity(player);
        assertEquals(Material.BELL, community.getItem(PRICE_ALERTS_SLOT).getType());
        assertEquals(Material.GRAY_STAINED_GLASS_PANE, community.getItem(KITS_SLOT).getType());

        plugin.getConfig().set("kits.enabled", true);
        plugin.saveConfig();
        plugin.reload();
        assertTrue(plugin.getConfig().getBoolean("kits.enabled"));
        community = openCommunity(player);
        assertEquals(Material.BUNDLE, community.getItem(KITS_SLOT).getType());

        plugin.getConfig().set("kits.enabled", false);
        plugin.saveConfig();
        plugin.reload();
        click(player, KITS_SLOT);
        server.getScheduler().performOneTick();
        assertSame(community, player.getOpenInventory().getTopInventory());
        assertEquals(Material.GRAY_STAINED_GLASS_PANE, openCommunity(player).getItem(KITS_SLOT).getType());
    }

    private Inventory openCommunity(PlayerMock player) throws InterruptedException {
        assertTrue(player.performCommand("market"));
        awaitGui(player, MarketGui.GuiType.MAIN_MENU);
        click(player, COMMUNITY_SLOT);
        return awaitGui(player, MarketGui.GuiType.COMMUNITY_MENU);
    }

    private Inventory awaitGui(PlayerMock player, MarketGui.GuiType type) throws InterruptedException {
        for (int attempts = 0; attempts < 120; attempts++) {
            server.getScheduler().performOneTick();
            var top = player.getOpenInventory().getTopInventory();
            if (top != null && top.getHolder() instanceof MarketGui gui && gui.getType() == type) return top;
            Thread.sleep(10L);
        }
        return fail("Market did not open " + type);
    }

    private void click(PlayerMock player, int slot) {
        var view = player.getOpenInventory();
        assertInstanceOf(MarketGui.class, view.getTopInventory().getHolder());
        server.getPluginManager().callEvent(new InventoryClickEvent(
                view, InventoryType.SlotType.CONTAINER, slot, ClickType.LEFT, InventoryAction.PICKUP_ALL));
    }
}
