package pt.henrique.market.service;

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
import pt.henrique.multibank.api.MultiBankApi;
import pt.henrique.multibank.economy.TransactionResult;
import pt.henrique.multibank.model.Account;
import pt.henrique.multibank.model.AccountType;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class BuyOrderFlowTest {
    private ServerMock server;
    private Market plugin;
    private Bank bank;

    @BeforeEach
    void setUp() {
        server = MockBukkit.mock();
        bank = new Bank();
        server.getServicesManager().register(MultiBankApi.class, bank.api(),
                MockBukkit.createMockPlugin("MultiBank"), ServicePriority.Normal);
        plugin = MockBukkit.load(Market.class);
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    @Test
    void buyerReservesSupplierMakesPartialDeliveryAndCancelRefundsBalance() throws Exception {
        var buyer = server.addPlayer("Buyer");
        var supplier = new SavedPlayer(server, "Supplier");
        server.addPlayer(supplier);
        supplier.getInventory().setItem(0, new ItemStack(Material.COPPER_BLOCK, 64));
        var orders = plugin.getBuyOrderService();

        assertEquals(BuyOrderService.Result.OK,
                await(orders.create(buyer, Material.COPPER_BLOCK, 256, 800, 24)));
        assertEquals(95_200, bank.balance(buyer.getUniqueId()));
        var order = await(orders.list(null, 10, 0)).getFirst();
        assertEquals(204_800L, bank.balances.get(order.escrow()));

        assertEquals(BuyOrderService.Result.OK, await(orders.deliver(supplier, order.id(), 64)));
        assertEquals(0, orders.count(supplier, Material.COPPER_BLOCK));
        assertNotNull(supplier.savedMarker);
        assertEquals(351_200, bank.balance(supplier.getUniqueId()));
        var claims = plugin.getDatabaseManager().getPlayerClaimItems(buyer.getUniqueId()).get();
        assertEquals(64, claims.getFirst().getItem().getAmount());
        assertEquals(192, await(orders.list(null, 10, 0)).getFirst().remaining());

        assertEquals(BuyOrderService.Result.OK, await(orders.cancel(buyer, order.id())));
        assertEquals(248_800, bank.balance(buyer.getUniqueId()));
        assertEquals(0L, bank.balances.get(order.escrow()));
        assertEquals(0, await(orders.list(null, 10, 0)).size());
    }

    private <T> T await(CompletableFuture<T> result) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!result.isDone() && System.nanoTime() < deadline) {
            server.getScheduler().performOneTick();
            Thread.sleep(5);
        }
        return result.get(1, TimeUnit.SECONDS);
    }

    private static final class SavedPlayer extends PlayerMock {
        String savedMarker;

        SavedPlayer(ServerMock server, String name) {
            super(server, name);
        }

        @Override
        public void saveData() {
            savedMarker = getPersistentDataContainer().get(new NamespacedKey("market", "buy-order-delivery"),
                    PersistentDataType.STRING);
        }
    }

    private static final class Bank {
        static final long INITIAL = 300_000;
        final ConcurrentHashMap<String, Long> balances = new ConcurrentHashMap<>();

        MultiBankApi api() {
            return (MultiBankApi) Proxy.newProxyInstance(MultiBankApi.class.getClassLoader(),
                    new Class<?>[]{MultiBankApi.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getPersonalAccount" -> CompletableFuture.completedFuture(personal((UUID) args[0]));
                        case "createGroupAccount" -> CompletableFuture.completedFuture(escrow((UUID) args[0]));
                        case "getBalanceCents" -> CompletableFuture.completedFuture(balances.get(args[0]));
                        case "transfer" -> CompletableFuture.completedFuture(move(
                                (String) args[0], (String) args[1], (long) args[2]));
                        default -> throw new UnsupportedOperationException();
                    });
        }

        long balance(UUID player) {
            return balances.get("p-" + player);
        }

        private Account personal(UUID player) {
            String account = "p-" + player;
            balances.putIfAbsent(account, INITIAL);
            return new Account(account, AccountType.PERSONAL, player, "Personal", balances.get(account),
                    false, Instant.now());
        }

        private String escrow(UUID owner) {
            String account = "g-" + owner;
            balances.put(account, 0L);
            return account;
        }

        private TransactionResult move(String from, String to, long cents) {
            if (balances.get(from) < cents) {
                return TransactionResult.fail(TransactionResult.Status.INSUFFICIENT_FUNDS);
            }
            balances.compute(from, (key, old) -> old - cents);
            balances.compute(to, (key, old) -> old + cents);
            return TransactionResult.success(null);
        }
    }
}
