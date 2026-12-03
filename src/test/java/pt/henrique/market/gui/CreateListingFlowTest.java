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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * A listing created by one player must not stop the next player from listing.
 * <p>
 * Before 2.1.1 GuiManager handed every player the same CreateListingGui, and its
 * double-submit flag stayed set after a successful listing, so CONFIRM did nothing
 * for anyone until the server restarted.
 */
class CreateListingFlowTest {

    // ItemSelectionGui mirrors hotbar slot 0 at GUI slot 27; CreateListingGui confirms at 49.
    private static final int HOTBAR_0_IN_SELECTION = 27;
    private static final int CONFIRM_SLOT = 49;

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
    void secondPlayerCanListAfterFirstPlayerListed() throws Exception {
        PlayerMock first = server.addPlayer("Dust");
        PlayerMock second = server.addPlayer("tigx9875");

        assertEquals(1, listThroughGui(first, new ItemStack(Material.DIAMOND_SWORD)));
        assertEquals(1, listThroughGui(second, new ItemStack(Material.IRON_SWORD)));
    }

    @Test
    void playersGetTheirOwnCreateListingScreen() {
        PlayerMock first = server.addPlayer("Dust");
        PlayerMock second = server.addPlayer("tigx9875");
        first.getInventory().setItem(0, new ItemStack(Material.DIAMOND_SWORD));
        second.getInventory().setItem(0, new ItemStack(Material.IRON_SWORD));

        plugin.getGuiManager().openCreateListing(first);
        click(first, HOTBAR_0_IN_SELECTION);
        plugin.getGuiManager().openCreateListing(second);
        click(second, HOTBAR_0_IN_SELECTION);

        assertNotSame(openGui(first), openGui(second));
    }

    /** Walks item selection and CONFIRM, then returns the player's active listing count. */
    private int listThroughGui(PlayerMock player, ItemStack item) throws Exception {
        player.getInventory().setItem(0, item);

        plugin.getGuiManager().openCreateListing(player);
        click(player, HOTBAR_0_IN_SELECTION);
        assertInstanceOf(CreateListingGui.class, openGui(player));
        click(player, CONFIRM_SLOT);

        // The listing is written on a pool thread; the reply lands on the next tick.
        for (int i = 0; i < 100; i++) {
            server.getScheduler().performOneTick();
            int count = plugin.getListingService().countPlayerListings(player.getUniqueId()).get();
            if (count > 0) {
                return count;
            }
            Thread.sleep(20);
        }
        return plugin.getListingService().countPlayerListings(player.getUniqueId()).get();
    }

    private static MarketGui openGui(PlayerMock player) {
        return (MarketGui) player.getOpenInventory().getTopInventory().getHolder();
    }

    private static void click(PlayerMock player, int rawSlot) {
        var view = player.getOpenInventory();
        openGui(player).handleClick(new InventoryClickEvent(
                view, InventoryType.SlotType.CONTAINER, rawSlot, ClickType.LEFT, InventoryAction.PICKUP_ALL));
    }
}
