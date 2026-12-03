package pt.henrique.market.service;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import pt.henrique.market.db.PriceAlertRepository.Alert;
import pt.henrique.market.model.Listing;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceAlertServiceTest {
    private final UUID watcher = UUID.randomUUID();
    private final UUID seller = UUID.randomUUID();
    private final List<Alert> alerts = List.of(new Alert(Material.IRON_INGOT, 100));

    @BeforeEach
    void startServer() {
        MockBukkit.mock();
    }

    @AfterEach
    void stopServer() {
        MockBukkit.unmock();
    }

    @Test
    void comparesExactUnitCeilingForStackListings() {
        Listing listing = listing(3, 3.01);
        assertEquals(101, PriceAlertService.unitCents(listing));
        assertFalse(PriceAlertService.matches(watcher, alerts, listing));
        listing.setPrice(3.00);
        assertEquals(100, PriceAlertService.unitCents(listing));
        assertTrue(PriceAlertService.matches(watcher, alerts, listing));
        listing.setPrice(Double.NaN);
        assertFalse(PriceAlertService.matches(watcher, alerts, listing));
    }

    @Test
    void ignoresOwnExpiredSoldAndUnmatchedListings() {
        Listing listing = listing(4, 3);
        assertFalse(PriceAlertService.matches(seller, alerts, listing));
        listing.setExpiresAt(Instant.now().minusSeconds(1));
        assertFalse(PriceAlertService.matches(watcher, alerts, listing));
        listing.setExpiresAt(Instant.now().plusSeconds(30));
        listing.setStatus(Listing.ListingStatus.SOLD);
        assertFalse(PriceAlertService.matches(watcher, alerts, listing));
        listing.setStatus(Listing.ListingStatus.ACTIVE);
        listing.setItem(new ItemStack(Material.GOLD_INGOT));
        assertFalse(PriceAlertService.matches(watcher, alerts, listing));
    }

    private Listing listing(int amount, double price) {
        Listing listing = new Listing(seller, "Seller", new ItemStack(Material.IRON_INGOT),
                amount, price, Instant.now().plusSeconds(30));
        listing.setId(1);
        return listing;
    }
}
