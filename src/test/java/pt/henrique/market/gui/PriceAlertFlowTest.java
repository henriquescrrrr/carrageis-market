package pt.henrique.market.gui;

import net.kyori.adventure.text.event.ClickEvent;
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
import pt.henrique.market.db.PriceAlertRepository;
import pt.henrique.market.db.PriceAlertRepository.Alert;
import pt.henrique.market.model.Listing;

import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceAlertFlowTest {
    private ServerMock server;
    private Market plugin;

    @BeforeEach
    void startServer() {
        server = MockBukkit.mock();
        var vault = MockBukkit.createMockPlugin("Vault");
        server.getServicesManager().register(Economy.class, new TestEconomy(), vault, ServicePriority.Normal);
        plugin = MockBukkit.load(Market.class);
    }

    @AfterEach
    void stopServer() {
        MockBukkit.unmock();
    }

    @Test
    void savesThroughMenuAndOpensTheListingFromItsAlert() throws Exception {
        PlayerMock watcher = server.addPlayer("Watcher");
        PlayerMock seller = server.addPlayer("Seller");
        assertTrue(watcher.performCommand("market alerts"));
        until(() -> {
            var top = watcher.getOpenInventory().getTopInventory();
            return top != null && top.getHolder() instanceof PriceAlertMenu;
        });

        var savedAlerts = watcher.getOpenInventory().getTopInventory();
        click(watcher, 49);
        until(() -> watcher.getOpenInventory().getTopInventory() != savedAlerts);
        var catalog = watcher.getOpenInventory().getTopInventory();
        Material selected = catalog.getItem(0).getType();
        click(watcher, 0);
        until(() -> watcher.getOpenInventory().getTopInventory() != catalog);
        var price = watcher.getOpenInventory().getTopInventory();
        click(watcher, 49);
        until(() -> watcher.getOpenInventory().getTopInventory() != price);

        var repository = new PriceAlertRepository(plugin.getDatabaseManager());
        assertEquals(List.of(new Alert(selected, 1_000)), repository.list(watcher.getUniqueId()));
        int listingId = plugin.getDatabaseManager().createListing(new Listing(seller.getUniqueId(), seller.getName(),
                new ItemStack(selected), 1, 10.00, Instant.now().plusSeconds(120))).get();
        plugin.getPriceAlertService().notifyOnJoin(watcher);

        String listingCommand = "market alerts " + listingId;
        var expectedClick = ClickEvent.runCommand("/" + listingCommand);
        until(() -> {
            for (var message = watcher.nextComponentMessage(); message != null; message = watcher.nextComponentMessage()) {
                if (expectedClick.equals(message.clickEvent())) {
                    return true;
                }
            }
            return false;
        });
        var current = watcher.getOpenInventory().getTopInventory();
        assertTrue(watcher.performCommand(listingCommand));
        until(() -> watcher.getOpenInventory().getTopInventory() != current);
        var offer = watcher.getOpenInventory().getTopInventory();
        assertNotSame(current, offer);
        assertEquals(selected, offer.getItem(22).getType());
        assertEquals(Material.LIME_WOOL, offer.getItem(49).getType());
    }

    private void until(BooleanSupplier complete) throws Exception {
        for (int tick = 0; tick < 100; tick++) {
            if (complete.getAsBoolean()) {
                return;
            }
            server.getScheduler().performOneTick();
            Thread.sleep(20);
        }
        assertTrue(complete.getAsBoolean(), "Expected screen or notification did not arrive");
    }

    private static void click(PlayerMock player, int slot) {
        var view = player.getOpenInventory();
        var gui = (PriceAlertMenu) view.getTopInventory().getHolder();
        gui.handleClick(new InventoryClickEvent(
                view, InventoryType.SlotType.CONTAINER, slot, ClickType.LEFT, InventoryAction.PICKUP_ALL));
    }
}
