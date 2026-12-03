package pt.henrique.market.service;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import pt.henrique.market.Market;
import pt.henrique.market.gui.TestEconomy;
import pt.henrique.market.model.ClaimItem.ClaimReason;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimReceiptFlowTest {
    private ServerMock server;
    private Market market;
    private SavingPlayer player;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        var vault = MockBukkit.createMockPlugin("Vault");
        server.getServicesManager().register(Economy.class, new TestEconomy(), vault, ServicePriority.Normal);
        market = MockBukkit.load(Market.class);
        player = new SavingPlayer(server);
        server.addPlayer(player);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void twoClaimRequestsDeliverTheSameOrderOnlyOnce() throws Exception {
        var claims = market.getClaimService();
        int id = claims.addClaimItem(player.getUniqueId(), new ItemStack(Material.COPPER_BLOCK, 32),
                ClaimReason.BUY_ORDER, "test order").get(2, TimeUnit.SECONDS);

        var first = claims.claimItem(id, player);
        var second = claims.claimItem(id, player);
        tickUntil(CompletableFuture.allOf(first, second));

        assertTrue(first.join() == ClaimService.ClaimResult.SUCCESS || second.join() == ClaimService.ClaimResult.SUCCESS);
        assertEquals(32, copperInInventory());
        assertEquals(1, player.saves);
        assertTrue(claims.getPlayerClaimItems(player.getUniqueId()).get(2, TimeUnit.SECONDS).isEmpty());
    }

    @Test
    void savedKitDeliveryRetiresItsClaimWithoutGivingTheItemsAgain() throws Exception {
        var claims = market.getClaimService();
        int id = claims.addClaimItem(player.getUniqueId(), new ItemStack(Material.COPPER_BLOCK, 16),
                ClaimReason.KIT_PURCHASE, "test kit").get(2, TimeUnit.SECONDS);
        var receipt = new NamespacedKey(market, "claim-receipt");
        player.getInventory().addItem(new ItemStack(Material.COPPER_BLOCK, 16));
        player.getPersistentDataContainer().set(receipt, PersistentDataType.INTEGER_ARRAY, new int[]{id});

        var retry = claims.claimItem(id, player);
        tickUntil(retry);

        assertEquals(16, copperInInventory());
        assertEquals(0, player.saves);
        assertFalse(player.getPersistentDataContainer().has(receipt));
        assertTrue(claims.getPlayerClaimItems(player.getUniqueId()).get(2, TimeUnit.SECONDS).isEmpty());
    }

    private int copperInInventory() {
        return Arrays.stream(player.getInventory().getStorageContents())
                .filter(item -> item != null && item.getType() == Material.COPPER_BLOCK)
                .mapToInt(ItemStack::getAmount).sum();
    }

    private void tickUntil(CompletableFuture<?> future) throws Exception {
        for (int attempt = 0; attempt < 150 && !future.isDone(); attempt++) {
            server.getScheduler().performOneTick();
            Thread.sleep(10L);
        }
        future.get(1, TimeUnit.SECONDS);
    }

    private static final class SavingPlayer extends PlayerMock {
        int saves;

        private SavingPlayer(ServerMock server) {
            super(server, "Buyer");
        }

        @Override
        public void saveData() {
            saves++;
        }
    }
}
