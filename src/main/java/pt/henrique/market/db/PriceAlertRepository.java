package pt.henrique.market.db;

import org.bukkit.Material;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class PriceAlertRepository {
    public static final int MAX_ALERTS = 18;

    private final Connections connections;

    public PriceAlertRepository(DatabaseManager database) {
        this(database::getConnection);
    }

    PriceAlertRepository(Connections connections) {
        this.connections = connections;
    }

    public void initialize() throws SQLException {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS price_alerts (
                        player_uuid VARCHAR(36) NOT NULL,
                        material VARCHAR(100) NOT NULL,
                        max_unit_cents BIGINT NOT NULL,
                        PRIMARY KEY (player_uuid, material)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS price_alert_notices (
                        player_uuid VARCHAR(36) NOT NULL,
                        listing_id INTEGER NOT NULL,
                        expires_at BIGINT NOT NULL,
                        PRIMARY KEY (player_uuid, listing_id)
                    )
                    """);
            try (var prune = connection.prepareStatement(
                    "DELETE FROM price_alert_notices WHERE expires_at <= ?")) {
                prune.setLong(1, System.currentTimeMillis());
                prune.executeUpdate();
            }
        }
    }

    public List<Alert> list(UUID owner) throws SQLException {
        try (var connection = connections.open()) {
            return list(connection, owner);
        }
    }

    private List<Alert> list(Connection connection, UUID owner) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT material, max_unit_cents FROM price_alerts WHERE player_uuid = ? ORDER BY material
                """)) {
            query.setString(1, owner.toString());
            try (var rows = query.executeQuery()) {
                List<Alert> alerts = new ArrayList<>();
                while (rows.next()) {
                    Material material = Material.getMaterial(rows.getString("material"));
                    if (material != null) {
                        alerts.add(new Alert(material, rows.getLong("max_unit_cents")));
                    }
                }
                return alerts;
            }
        }
    }

    public synchronized boolean save(UUID owner, Alert alert) throws SQLException {
        if (alert.material().isAir() || alert.material().isLegacy() || alert.maxUnitCents() < 1) {
            throw new IllegalArgumentException("Invalid price alert");
        }
        try (var connection = connections.open()) {
            List<Alert> saved = list(connection, owner);
            boolean exists = saved.stream().anyMatch(current -> current.material() == alert.material());
            if (!exists && saved.size() >= MAX_ALERTS) {
                return false;
            }
            String sql = exists
                    ? "UPDATE price_alerts SET max_unit_cents = ? WHERE player_uuid = ? AND material = ?"
                    : "INSERT INTO price_alerts (max_unit_cents, player_uuid, material) VALUES (?, ?, ?)";
            try (var write = connection.prepareStatement(sql)) {
                write.setLong(1, alert.maxUnitCents());
                write.setString(2, owner.toString());
                write.setString(3, alert.material().name());
                write.executeUpdate();
            }
            return true;
        }
    }

    public synchronized void remove(UUID owner, Material material) throws SQLException {
        try (var connection = connections.open(); var delete = connection.prepareStatement("""
                DELETE FROM price_alerts WHERE player_uuid = ? AND material = ?
                """)) {
            delete.setString(1, owner.toString());
            delete.setString(2, material.name());
            delete.executeUpdate();
        }
    }

    public synchronized boolean markNotified(UUID owner, Material material, int listingId, long unitCents,
                                               Instant expiresAt) throws SQLException {
        try (var connection = connections.open(); var insert = connection.prepareStatement("""
                INSERT INTO price_alert_notices (player_uuid, listing_id, expires_at)
                SELECT alert.player_uuid, ?, ? FROM price_alerts alert
                WHERE alert.player_uuid = ? AND alert.material = ? AND alert.max_unit_cents >= ?
                AND NOT EXISTS (
                    SELECT 1 FROM price_alert_notices notice
                    WHERE notice.player_uuid = alert.player_uuid AND notice.listing_id = ?
                )
                """)) {
            insert.setInt(1, listingId);
            insert.setLong(2, expiresAt == null ? Long.MAX_VALUE : expiresAt.toEpochMilli());
            insert.setString(3, owner.toString());
            insert.setString(4, material.name());
            insert.setLong(5, unitCents);
            insert.setInt(6, listingId);
            return insert.executeUpdate() == 1;
        }
    }

    public void unmarkNotified(UUID owner, int listingId) throws SQLException {
        try (var connection = connections.open(); var delete = connection.prepareStatement("""
                DELETE FROM price_alert_notices WHERE player_uuid = ? AND listing_id = ?
                """)) {
            delete.setString(1, owner.toString());
            delete.setInt(2, listingId);
            delete.executeUpdate();
        }
    }

    @FunctionalInterface
    interface Connections {
        Connection open() throws SQLException;
    }

    public record Alert(Material material, long maxUnitCents) {}
}
