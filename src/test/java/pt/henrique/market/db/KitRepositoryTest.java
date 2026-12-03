package pt.henrique.market.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pt.henrique.market.model.Kit;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KitRepositoryTest {

    @TempDir
    Path directory;
    private final UUID seller = UUID.randomUUID();
    private final UUID buyer = UUID.randomUUID();
    private final long now = 123_456L;
    private String sqlite;
    private KitRepository kits;

    @BeforeEach
    void setUp() throws SQLException {
        sqlite = "jdbc:sqlite:" + directory.resolve("market.db");
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE listings (seller_uuid TEXT, status TEXT)");
            sql.execute("CREATE TABLE player_data (player_uuid TEXT, last_listing_time INTEGER)");
            sql.execute("CREATE TABLE claim_storage (player_uuid TEXT, item_data TEXT, reason TEXT, source_info TEXT, created_at INTEGER)");
            sql.execute("CREATE TABLE pending_earnings (player_uuid TEXT, amount REAL, source TEXT, created_at INTEGER, withdrawn BOOLEAN)");
        }
        kits = new KitRepository(() -> DriverManager.getConnection(sqlite));
        kits.initialize();
    }

    @Test
    void preparationRemainsInvisibleAndAnExpiredKitReturnsToItsOwnerOnce() throws SQLException {
        Kit kit = kit();
        assertTrue(kits.prepare(kit, now, 2, 0));
        assertTrue(kits.browse(null, now, 45, 0).isEmpty());
        assertTrue(kits.browse(seller, now, 45, 0).isEmpty());
        assertFalse(kits.prepare(kit(), now, 2, 0));
        assertFalse(kits.activate(kit.id(), buyer));
        assertTrue(kits.activate(kit.id(), seller));
        assertEquals(kit.serializedStacks(), kits.findActive(kit.id()).orElseThrow().serializedStacks());
        assertFalse(kits.cancel(kit.id(), buyer));

        kits.expire(kit.expiresAt());
        kits.expire(kit.expiresAt());
        assertTrue(kits.browse(null, now, 45, 0).isEmpty());
        assertEquals(kit.serializedStacks(), claims(seller));
        assertTrue(claims(buyer).isEmpty());
        assertFalse(kits.cancel(kit.id(), seller));
    }

    @Test
    void configuredKitLimitIsIndependentOfFixedPriceListings() throws SQLException {
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.prepareStatement(
                "INSERT INTO listings (seller_uuid, status) VALUES (?, 'ACTIVE')")) {
            sql.setString(1, seller.toString());
            sql.executeUpdate();
        }
        Kit kit = kit();
        assertTrue(kits.prepare(kit, now, 1, 0));
        assertTrue(kits.activate(kit.id(), seller));
        assertFalse(kits.prepare(kit(), now, 1, 0));
    }

    @Test
    void competingBuyersCanReserveAndSettleOnlyOnce() throws SQLException {
        Kit kit = activeKit();
        UUID competitor = UUID.randomUUID();
        assertFalse(kits.reservePurchase(kit, seller, 1000, now));
        assertTrue(kits.reservePurchase(kit, buyer, 900, now));
        assertFalse(kits.reservePurchase(kit, competitor, 900, now));
        assertFalse(kits.cancel(kit.id(), seller));
        assertEquals(new KitRepository.PendingPurchase(kit.id(), buyer, 1000, now),
                kits.inspectPurchase(kit.id()).orElseThrow());
        assertFalse(kits.finishPurchase(kit.id(), competitor));

        assertTrue(kits.finishPurchase(kit.id(), buyer));
        assertFalse(kits.finishPurchase(kit.id(), buyer));
        assertFalse(kits.releasePurchase(kit.id(), buyer));
        assertTrue(kits.inspectPurchase(kit.id()).isEmpty());
        assertEquals(kit.serializedStacks(), claims(buyer));
        assertTrue(claims(competitor).isEmpty());
        assertEquals(List.of(9.0), earnings(seller));
    }

    @Test
    void failedSettlementRollsBackClaimsAndLeavesPurchaseForReconciliation() throws SQLException {
        Kit kit = activeKit();
        assertTrue(kits.reservePurchase(kit, buyer, 900, now));
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TRIGGER reject_earnings BEFORE INSERT ON pending_earnings
                BEGIN SELECT RAISE(FAIL, 'test failure'); END
                """);
        }
        assertThrows(SQLException.class, () -> kits.finishPurchase(kit.id(), buyer));
        assertTrue(claims(buyer).isEmpty());
        assertTrue(earnings(seller).isEmpty());
        assertTrue(kits.inspectPurchase(kit.id()).isPresent());
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.createStatement()) {
            sql.execute("DROP TRIGGER reject_earnings");
        }
        assertTrue(kits.finishPurchase(kit.id(), buyer));
        assertEquals(kit.serializedStacks(), claims(buyer));
        assertEquals(List.of(9.0), earnings(seller));
    }

    @Test
    void preparedReceiptCanReturnItemsWhenKitsAreDisabled() throws SQLException {
        Kit kit = kit();
        assertTrue(kits.prepare(kit, now, 2, 0));
        assertFalse(kits.returnPrepared(kit.id(), buyer));
        assertTrue(kits.returnPrepared(kit.id(), seller));
        assertFalse(kits.returnPrepared(kit.id(), seller));
        assertFalse(kits.activate(kit.id(), seller));
        assertEquals(kit.serializedStacks(), claims(seller));
    }

    private Kit activeKit() throws SQLException {
        Kit kit = kit();
        assertTrue(kits.prepare(kit, now, 5, 0));
        assertTrue(kits.activate(kit.id(), seller));
        return kit;
    }

    private Kit kit() {
        return new Kit(UUID.randomUUID(), seller, "Seller", 1000L, now + 30_000,
                List.of("stack A with metadata", "stack B with metadata"));
    }

    private List<String> claims(UUID owner) throws SQLException {
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.prepareStatement(
                "SELECT item_data FROM claim_storage WHERE player_uuid = ? ORDER BY rowid")) {
            sql.setString(1, owner.toString());
            try (var rows = sql.executeQuery()) {
                var result = new ArrayList<String>();
                while (rows.next()) result.add(rows.getString(1));
                return result;
            }
        }
    }

    private List<Double> earnings(UUID owner) throws SQLException {
        try (var connection = DriverManager.getConnection(sqlite); var sql = connection.prepareStatement(
                "SELECT amount FROM pending_earnings WHERE player_uuid = ?")) {
            sql.setString(1, owner.toString());
            try (var rows = sql.executeQuery()) {
                var result = new ArrayList<Double>();
                while (rows.next()) result.add(rows.getDouble(1));
                return result;
            }
        }
    }
}
