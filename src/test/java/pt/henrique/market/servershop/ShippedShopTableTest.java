package pt.henrique.market.servershop;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import pt.henrique.market.Market;
import pt.henrique.market.gui.TestEconomy;
import pt.henrique.market.servershop.config.ShopPriceManager;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One items.yml and one prices.yml ship in the jars for every supported Minecraft
 * version, so the older versions read rows for items they do not have. Those rows
 * must drop out without taking the rest of the table with them.
 */
class ShippedShopTableTest {

    private static final String ITEM_FROM_26_4 = "PACKED_ICE_BRICKS";
    private static final String POTION_FROM_26_4 = "POTION_FREEZING";

    private ShopPriceManager prices;

    @BeforeEach
    void setUp() {
        var server = MockBukkit.mock();
        var vault = MockBukkit.createMockPlugin("Vault");
        server.getServicesManager().register(Economy.class, new TestEconomy(), vault, ServicePriority.Normal);
        prices = MockBukkit.load(Market.class).getShopPriceManager();
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void rowsForItemsThisVersionLacksAreSkipped() {
        assertNull(Material.matchMaterial(ITEM_FROM_26_4), "the test server gained the item; pick a newer one");
        for (String id : List.of(ITEM_FROM_26_4, POTION_FROM_26_4)) {
            assertNull(prices.getShopItem(id));
            assertFalse(prices.isBuyable(id));
            assertFalse(prices.isSellable(id));
        }
    }

    @Test
    void everyListedItemThisVersionHasIsLoadedWithItsPrice() {
        YamlConfiguration items = resource("items.yml");
        YamlConfiguration rows = resource("prices.yml");
        List<String> missing = new ArrayList<>();
        int checked = 0;
        for (String category : items.getConfigurationSection("items").getKeys(false)) {
            for (String id : items.getStringList("items." + category)) {
                Material material = Material.getMaterial(id);
                if (material == null || !material.isItem()) {
                    continue;
                }
                checked++;
                var entry = prices.getPriceEntry(id);
                if (entry == null) {
                    missing.add(id);
                } else if (rows.contains("overrides." + id + ".buy-price")) {
                    assertEquals(rows.getDouble("overrides." + id + ".buy-price"), entry.buyPrice(), id);
                }
            }
        }
        assertEquals(List.of(), missing);
        assertTrue(checked > 1000, "only " + checked + " rows were read");
        assertNotNull(prices.getShopItem("POTION_POISON"));
    }

    private static YamlConfiguration resource(String name) {
        return YamlConfiguration.loadConfiguration(new InputStreamReader(
                ShippedShopTableTest.class.getClassLoader().getResourceAsStream(name), StandardCharsets.UTF_8));
    }
}
