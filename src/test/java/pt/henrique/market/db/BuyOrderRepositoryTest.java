package pt.henrique.market.db;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import pt.henrique.market.Market;
import pt.henrique.market.gui.TestEconomy;
import pt.henrique.market.model.BuyOrder;
import pt.henrique.market.model.BuyOrderDelivery;
import pt.henrique.market.model.ClaimItem;
import pt.henrique.market.util.ItemSerializer;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuyOrderRepositoryTest {
    private Market plugin;
    private BuyOrderRepository repository;

    @BeforeEach
    void setUp() {
        var server = MockBukkit.mock();
        var vault = MockBukkit.createMockPlugin("Vault");
        server.getServicesManager().register(Economy.class, new TestEconomy(), vault, ServicePriority.Normal);
        plugin = MockBukkit.load(Market.class);
        repository = new BuyOrderRepository(plugin.getDatabaseManager());
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void partialDeliveryReducesRemainingAndCannotDuplicateClaims() throws Exception {
        BuyOrder order = createFundedOrder();
        var ownDelivery = delivery(order, order.buyer());
        assertFalse(repository.reserveDelivery(ownDelivery, System.currentTimeMillis()));

        var delivery = delivery(order, UUID.randomUUID());
        assertTrue(repository.reserveDelivery(delivery, System.currentTimeMillis()));
        assertFalse(repository.reserveDelivery(delivery(order, UUID.randomUUID()), System.currentTimeMillis()));
        assertTrue(repository.markRemoved(delivery));
        assertTrue(repository.commitDelivery(order, delivery, System.currentTimeMillis()));
        assertFalse(repository.commitDelivery(order, delivery, System.currentTimeMillis()));

        assertEquals(192, repository.get(order.id()).remaining());
        assertEquals(BuyOrder.Status.ACTIVE, repository.get(order.id()).status());
        assertNull(repository.supplierDelivery(delivery.supplier()));
        var claims = plugin.getDatabaseManager().getPlayerClaimItems(order.buyer()).get();
        assertEquals(1, claims.size());
        assertEquals(ClaimItem.ClaimReason.BUY_ORDER, claims.getFirst().getReason());
        assertEquals(64, claims.getFirst().getItem().getAmount());
        assertTrue(plugin.getDatabaseManager().getPlayerClaimItems(delivery.supplier()).get().isEmpty());
    }

    @Test
    void unremovedDeliveryReleasesTheSupplierAndOrderWithoutChangingQuantity() throws Exception {
        BuyOrder order = createFundedOrder();
        var delivery = delivery(order, UUID.randomUUID());
        assertTrue(repository.reserveDelivery(delivery, System.currentTimeMillis()));
        assertTrue(repository.abortDelivery(order, delivery));
        assertFalse(repository.markRemoved(delivery));
        assertEquals(256, repository.get(order.id()).remaining());
        assertEquals(BuyOrder.Status.ACTIVE, repository.get(order.id()).status());
        assertNull(repository.supplierDelivery(delivery.supplier()));
    }

    private BuyOrder createFundedOrder() throws Exception {
        long now = System.currentTimeMillis();
        var order = new BuyOrder(UUID.randomUUID(), UUID.randomUUID(), "Builder", "buyer", "escrow",
                Material.COPPER_BLOCK, 256, 256, 800, now, now + 60_000, BuyOrder.Status.FUNDING);
        repository.insert(order);
        assertTrue(repository.markStatus(order, BuyOrder.Status.ACTIVE));
        return repository.get(order.id());
    }

    private BuyOrderDelivery delivery(BuyOrder order, UUID supplier) throws Exception {
        String item = ItemSerializer.serialize(new ItemStack(order.material(), 64));
        return new BuyOrderDelivery(UUID.randomUUID(), order.id(), supplier, "seller", 64,
                List.of(item), BuyOrderDelivery.Status.RESERVED);
    }
}
