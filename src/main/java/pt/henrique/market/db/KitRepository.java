package pt.henrique.market.db;

import pt.henrique.market.model.Kit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class KitRepository {

    private final Connections connections;

    public KitRepository(DatabaseManager database) {
        this(database::getConnection);
    }

    KitRepository(Connections connections) {
        this.connections = connections;
    }

    public void initialize() throws SQLException {
        try (var connection = connections.get(); var statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS market_kits (
                    kit_id VARCHAR(36) PRIMARY KEY,
                    seller_uuid VARCHAR(36) NOT NULL,
                    seller_name VARCHAR(64) NOT NULL,
                    created_at BIGINT NOT NULL,
                    expires_at BIGINT NOT NULL,
                    price_cents BIGINT NOT NULL,
                    proceeds_cents BIGINT,
                    buyer_uuid VARCHAR(36),
                    charge_started_at BIGINT,
                    status VARCHAR(16) NOT NULL
                )
                """);
            statement.execute("""
                CREATE TABLE IF NOT EXISTS market_kit_stacks (
                    kit_id VARCHAR(36) NOT NULL,
                    stack_index INTEGER NOT NULL,
                    item_data TEXT NOT NULL,
                    PRIMARY KEY (kit_id, stack_index)
                )
                """);
        }
    }

    public boolean prepare(Kit kit, long now, int maxListings, int cooldownSeconds) throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                SELECT
                    (SELECT COUNT(*) FROM market_kits WHERE seller_uuid = ?
                     AND status IN ('PREPARED', 'ACTIVE', 'CHARGING')),
                    EXISTS (SELECT 1 FROM market_kits WHERE seller_uuid = ? AND status = 'PREPARED'),
                    EXISTS (SELECT 1 FROM player_data WHERE player_uuid = ? AND last_listing_time > ?)
                """)) {
                String seller = kit.seller().toString();
                statement.setString(1, seller);
                statement.setString(2, seller);
                statement.setString(3, seller);
                statement.setLong(4, now - 1000L * cooldownSeconds);
                try (var row = statement.executeQuery()) {
                    if (!row.next() || row.getInt(1) >= maxListings || row.getBoolean(2)
                            || (cooldownSeconds > 0 && row.getBoolean(3))) return false;
                }
            }
            try (var statement = connection.prepareStatement("""
                INSERT INTO market_kits (kit_id, seller_uuid, seller_name, created_at, expires_at, price_cents, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PREPARED')
                """)) {
                statement.setString(1, kit.id().toString());
                statement.setString(2, kit.seller().toString());
                statement.setString(3, kit.sellerName());
                statement.setLong(4, now);
                statement.setLong(5, kit.expiresAt());
                statement.setLong(6, kit.priceCents());
                statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement(
                    "INSERT INTO market_kit_stacks (kit_id, stack_index, item_data) VALUES (?, ?, ?)")) {
                for (int position = 0; position < kit.serializedStacks().size(); position++) {
                    statement.setString(1, kit.id().toString());
                    statement.setInt(2, position);
                    statement.setString(3, kit.serializedStacks().get(position));
                    statement.addBatch();
                }
                statement.executeBatch();
            }
            return true;
        });
    }

    public boolean activate(UUID id, UUID seller) throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE market_kits SET status = 'ACTIVE' WHERE kit_id = ? AND seller_uuid = ? AND status = 'PREPARED'
                """)) {
                setKitAndPlayer(statement, id, seller);
                if (statement.executeUpdate() == 0) return false;
            }
            long now = System.currentTimeMillis();
            try (var statement = connection.prepareStatement(
                    "UPDATE player_data SET last_listing_time = ? WHERE player_uuid = ?")) {
                statement.setLong(1, now);
                statement.setString(2, seller.toString());
                if (statement.executeUpdate() != 0) return true;
            }
            try (var statement = connection.prepareStatement("SELECT 1 FROM player_data WHERE player_uuid = ?")) {
                statement.setString(1, seller.toString());
                try (var row = statement.executeQuery()) {
                    if (row.next()) return true;
                }
            }
            try (var statement = connection.prepareStatement(
                    "INSERT INTO player_data (player_uuid, last_listing_time) VALUES (?, ?)")) {
                statement.setString(1, seller.toString());
                statement.setLong(2, now);
                statement.executeUpdate();
            }
            return true;
        });
    }

    public void discardPreparations(UUID seller) throws SQLException {
        transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE market_kits SET status = 'DISCARDED' WHERE seller_uuid = ? AND status = 'PREPARED'
                """)) {
                statement.setString(1, seller.toString());
                if (statement.executeUpdate() == 0) return null;
            }
            try (var statement = connection.prepareStatement("""
                DELETE FROM market_kit_stacks WHERE kit_id IN (
                    SELECT kit_id FROM market_kits WHERE seller_uuid = ? AND status = 'DISCARDED'
                )
                """)) {
                statement.setString(1, seller.toString());
                statement.executeUpdate();
            }
            return null;
        });
    }

    public List<Kit> browse(UUID ownKits, long now, int limit, int offset) throws SQLException {
        String scope = ownKits == null ? "expires_at > ?" : "seller_uuid = ?";
        try (var connection = connections.get(); var statement = connection.prepareStatement("""
            SELECT kit_id, seller_uuid, seller_name, price_cents, expires_at FROM market_kits
            WHERE status = 'ACTIVE' AND %s
            ORDER BY created_at DESC, kit_id LIMIT ? OFFSET ?
            """.formatted(scope))) {
            if (ownKits == null) {
                statement.setLong(1, now);
            } else {
                statement.setString(1, ownKits.toString());
            }
            statement.setInt(2, limit);
            statement.setInt(3, offset);
            List<Kit> kits = new ArrayList<>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) kits.add(readKit(rows, List.of()));
            }
            return kits;
        }
    }

    public Optional<Kit> findActive(UUID id) throws SQLException {
        try (var connection = connections.get()) {
            List<String> stacks = readStacks(connection, id);
            try (var statement = connection.prepareStatement("""
                SELECT kit_id, seller_uuid, seller_name, price_cents, expires_at FROM market_kits
                WHERE kit_id = ? AND status = 'ACTIVE'
                """)) {
                statement.setString(1, id.toString());
                try (var row = statement.executeQuery()) {
                    return row.next() ? Optional.of(readKit(row, stacks)) : Optional.empty();
                }
            }
        }
    }

    public boolean reservePurchase(Kit kit, UUID buyer, long proceedsCents, long now) throws SQLException {
        try (var connection = connections.get(); var statement = connection.prepareStatement("""
            UPDATE market_kits SET status = 'CHARGING', buyer_uuid = ?, proceeds_cents = ?, charge_started_at = ?
            WHERE kit_id = ? AND seller_uuid <> ? AND status = 'ACTIVE' AND expires_at > ?
            """)) {
            statement.setString(1, buyer.toString());
            statement.setLong(2, proceedsCents);
            statement.setLong(3, now);
            statement.setString(4, kit.id().toString());
            statement.setString(5, buyer.toString());
            statement.setLong(6, now);
            return statement.executeUpdate() != 0;
        }
    }

    public boolean releasePurchase(UUID id, UUID buyer) throws SQLException {
        try (var connection = connections.get(); var statement = connection.prepareStatement("""
            UPDATE market_kits SET status = 'ACTIVE', buyer_uuid = NULL, proceeds_cents = NULL, charge_started_at = NULL
            WHERE kit_id = ? AND buyer_uuid = ? AND status = 'CHARGING'
            """)) {
            setKitAndPlayer(statement, id, buyer);
            return statement.executeUpdate() != 0;
        }
    }

    public boolean finishPurchase(UUID id, UUID buyer) throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE market_kits SET status = 'SOLD' WHERE kit_id = ? AND buyer_uuid = ? AND status = 'CHARGING'
                """)) {
                setKitAndPlayer(statement, id, buyer);
                if (statement.executeUpdate() == 0) return false;
            }
            moveStacksToClaim(connection, id, buyer, "KIT_PURCHASE");
            try (var statement = connection.prepareStatement("""
                INSERT INTO pending_earnings (player_uuid, amount, source, created_at, withdrawn)
                SELECT seller_uuid, proceeds_cents / 100.0, ?, ?, FALSE
                FROM market_kits WHERE kit_id = ? AND proceeds_cents > 0
                """)) {
                statement.setString(1, "Kit " + id);
                statement.setLong(2, System.currentTimeMillis());
                statement.setString(3, id.toString());
                statement.executeUpdate();
            }
            return true;
        });
    }

    public Optional<PendingPurchase> inspectPurchase(UUID id) throws SQLException {
        try (var connection = connections.get(); var statement = connection.prepareStatement(
                "SELECT buyer_uuid, price_cents, charge_started_at FROM market_kits WHERE kit_id = ? AND status = 'CHARGING'")) {
            statement.setString(1, id.toString());
            try (var row = statement.executeQuery()) {
                return row.next() ? Optional.of(new PendingPurchase(id, UUID.fromString(row.getString(1)),
                        row.getLong(2), row.getLong(3))) : Optional.empty();
            }
        }
    }

    public boolean cancel(UUID id, UUID seller) throws SQLException {
        return returnKit(id, seller, "CANCELLED", "CANCELLED_KIT", "ACTIVE");
    }

    public boolean returnPrepared(UUID id, UUID seller) throws SQLException {
        return returnKit(id, seller, "CANCELLED", "CANCELLED_KIT", "PREPARED");
    }

    private boolean returnKit(UUID id, UUID seller, String nextStatus, String claimReason, String expectedStatus)
            throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                UPDATE market_kits SET status = ? WHERE kit_id = ? AND seller_uuid = ? AND status = ?
                """)) {
                statement.setString(1, nextStatus);
                statement.setString(2, id.toString());
                statement.setString(3, seller.toString());
                statement.setString(4, expectedStatus);
                if (statement.executeUpdate() == 0) return false;
            }
            moveStacksToClaim(connection, id, seller, claimReason);
            return true;
        });
    }

    public void expire(long now) throws SQLException {
        List<Kit> expired = new ArrayList<>();
        try (var connection = connections.get(); var statement = connection.prepareStatement("""
            SELECT kit_id, seller_uuid, seller_name, price_cents, expires_at FROM market_kits
            WHERE status = 'ACTIVE' AND expires_at <= ? ORDER BY expires_at LIMIT 100
            """)) {
            statement.setLong(1, now);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) expired.add(readKit(rows, List.of()));
            }
        }
        for (Kit kit : expired) {
            returnKit(kit.id(), kit.seller(), "EXPIRED", "EXPIRED_KIT", "ACTIVE");
        }
    }

    private static void moveStacksToClaim(Connection connection, UUID id, UUID player, String reason)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
            INSERT INTO claim_storage (player_uuid, item_data, reason, source_info, created_at)
            SELECT ?, item_data, ?, ?, ? FROM market_kit_stacks WHERE kit_id = ? ORDER BY stack_index
            """)) {
            statement.setString(1, player.toString());
            statement.setString(2, reason);
            statement.setString(3, "Kit " + id);
            statement.setLong(4, System.currentTimeMillis());
            statement.setString(5, id.toString());
            if (statement.executeUpdate() == 0) throw new SQLException("Kit without stored items: " + id);
        }
        try (var statement = connection.prepareStatement("DELETE FROM market_kit_stacks WHERE kit_id = ?")) {
            statement.setString(1, id.toString());
            statement.executeUpdate();
        }
    }

    private static List<String> readStacks(Connection connection, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT item_data FROM market_kit_stacks WHERE kit_id = ? ORDER BY stack_index")) {
            statement.setString(1, id.toString());
            try (var rows = statement.executeQuery()) {
                List<String> stacks = new ArrayList<>();
                while (rows.next()) stacks.add(rows.getString(1));
                return stacks;
            }
        }
    }

    private static Kit readKit(ResultSet row, List<String> stacks) throws SQLException {
        return new Kit(UUID.fromString(row.getString("kit_id")), UUID.fromString(row.getString("seller_uuid")),
                row.getString("seller_name"), row.getLong("price_cents"), row.getLong("expires_at"), stacks);
    }

    private static void setKitAndPlayer(PreparedStatement statement, UUID kit, UUID player) throws SQLException {
        statement.setString(1, kit.toString());
        statement.setString(2, player.toString());
    }

    private <T> T transaction(Work<T> work) throws SQLException {
        try (var connection = connections.get()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    exception.addSuppressed(rollbackError);
                }
                throw exception;
            }
        }
    }

    public record PendingPurchase(UUID kitId, UUID buyer, long priceCents, long startedAt) {}

    @FunctionalInterface
    interface Connections {
        Connection get() throws SQLException;
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }
}
