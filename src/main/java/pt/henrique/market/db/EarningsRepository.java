package pt.henrique.market.db;

import pt.henrique.market.economy.EconomyManager;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

public final class EarningsRepository {

    private final Connections connections;

    public EarningsRepository(DatabaseManager database) {
        this(database::getConnection);
    }

    EarningsRepository(Connections connections) {
        this.connections = connections;
    }

    public void initialize() throws SQLException {
        try (var connection = connections.get(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS market_earnings_payouts (
                        id VARCHAR(36) PRIMARY KEY,
                        player_uuid VARCHAR(36) NOT NULL,
                        player_lock VARCHAR(36) UNIQUE,
                        amount_cents BIGINT NOT NULL,
                        provider VARCHAR(32) NOT NULL,
                        created_at BIGINT NOT NULL,
                        status VARCHAR(16) NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS market_earnings_payout_rows (
                        payout_id VARCHAR(36) NOT NULL,
                        earnings_id INTEGER NOT NULL,
                        PRIMARY KEY (payout_id, earnings_id)
                    )
                    """);
        }
    }

    public Optional<Payout> reserve(UUID player, String provider) throws SQLException {
        return transaction(connection -> {
            Optional<Payout> active = inspect(connection, "WHERE player_lock = ?", player);
            if (active.isPresent()) return active;

            UUID id = UUID.randomUUID();
            long now = System.currentTimeMillis();
            try (var statement = connection.prepareStatement("""
                    INSERT INTO market_earnings_payouts
                        (id, player_uuid, player_lock, amount_cents, provider, created_at, status)
                    VALUES (?, ?, ?, 0, ?, ?, 'RESERVED')
                    """)) {
                statement.setString(1, id.toString());
                statement.setString(2, player.toString());
                statement.setString(3, player.toString());
                statement.setString(4, provider);
                statement.setLong(5, now);
                statement.executeUpdate();
            }
            try (var statement = connection.prepareStatement("""
                    INSERT INTO market_earnings_payout_rows (payout_id, earnings_id)
                    SELECT ?, id FROM pending_earnings WHERE player_uuid = ? AND withdrawn = FALSE
                    """)) {
                statement.setString(1, id.toString());
                statement.setString(2, player.toString());
                statement.executeUpdate();
            }

            long amount;
            try (var statement = connection.prepareStatement("""
                    SELECT COALESCE(SUM(e.amount), 0)
                    FROM pending_earnings e JOIN market_earnings_payout_rows r ON e.id = r.earnings_id
                    WHERE r.payout_id = ? AND e.player_uuid = ?
                    """)) {
                statement.setString(1, id.toString());
                statement.setString(2, player.toString());
                try (var rows = statement.executeQuery()) {
                    amount = rows.next() ? EconomyManager.toCents(rows.getDouble(1)) : 0;
                }
            }
            if (amount <= 0) {
                connection.rollback();
                return Optional.empty();
            }
            try (var statement = connection.prepareStatement(
                    "UPDATE market_earnings_payouts SET amount_cents = ? WHERE id = ?")) {
                statement.setLong(1, amount);
                statement.setString(2, id.toString());
                statement.executeUpdate();
            }
            return Optional.of(new Payout(id, player, amount, provider, now, Status.RESERVED));
        });
    }

    public Optional<Payout> inspectPlayer(UUID player) throws SQLException {
        try (var connection = connections.get()) {
            return inspect(connection, "WHERE player_lock = ?", player);
        }
    }

    public Optional<Payout> inspectPayout(UUID id) throws SQLException {
        try (var connection = connections.get()) {
            return inspect(connection, "WHERE id = ?", id);
        }
    }

    private Optional<Payout> inspect(Connection connection, String scope, UUID key) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT id, player_uuid, amount_cents, provider, created_at, status
                FROM market_earnings_payouts
                """ + scope)) {
            statement.setString(1, key.toString());
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                return Optional.of(readPayout(rows));
            }
        }
    }

    private static Payout readPayout(ResultSet rows) throws SQLException {
        return new Payout(UUID.fromString(rows.getString("id")), UUID.fromString(rows.getString("player_uuid")),
                rows.getLong("amount_cents"), rows.getString("provider"), rows.getLong("created_at"),
                Status.valueOf(rows.getString("status")));
    }

    public boolean markSubmitted(Payout payout, String provider) throws SQLException {
        try (var connection = connections.get(); var statement = connection.prepareStatement("""
                UPDATE market_earnings_payouts SET status = 'SUBMITTED', provider = ?
                WHERE id = ? AND player_lock = ? AND status = 'RESERVED'
                """)) {
            statement.setString(1, provider);
            statement.setString(2, payout.id().toString());
            statement.setString(3, payout.player().toString());
            return statement.executeUpdate() == 1;
        }
    }

    public boolean resolve(Payout payout, boolean paid) throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE market_earnings_payouts SET status = ?, player_lock = NULL
                    WHERE id = ? AND player_lock = ? AND status = 'SUBMITTED'
                    """)) {
                statement.setString(1, paid ? Status.PAID.name() : Status.RELEASED.name());
                statement.setString(2, payout.id().toString());
                statement.setString(3, payout.player().toString());
                if (statement.executeUpdate() != 1) return false;
            }
            if (paid) markRowsPaid(connection, payout);
            return true;
        });
    }

    private void markRowsPaid(Connection connection, Payout payout) throws SQLException {
        int expected;
        try (var statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM market_earnings_payout_rows WHERE payout_id = ?")) {
            statement.setString(1, payout.id().toString());
            try (var rows = statement.executeQuery()) {
                expected = rows.next() ? rows.getInt(1) : 0;
            }
        }
        try (var statement = connection.prepareStatement("""
                UPDATE pending_earnings SET withdrawn = TRUE
                WHERE player_uuid = ? AND withdrawn = FALSE AND id IN (
                    SELECT earnings_id FROM market_earnings_payout_rows WHERE payout_id = ?
                )
                """)) {
            statement.setString(1, payout.player().toString());
            statement.setString(2, payout.id().toString());
            if (expected <= 0 || statement.executeUpdate() != expected) {
                throw new SQLException("The earnings snapshot no longer matches payout " + payout.id());
            }
        }
    }

    private <T> T transaction(Work<T> work) throws SQLException {
        try (var connection = connections.get()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException error) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        }
    }

    public enum Status {
        RESERVED, SUBMITTED, PAID, RELEASED
    }

    public record Payout(UUID id, UUID player, long amountCents, String provider, long createdAt, Status status) {}

    @FunctionalInterface
    interface Connections {
        Connection get() throws SQLException;
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }
}
