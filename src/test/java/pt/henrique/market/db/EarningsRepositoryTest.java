package pt.henrique.market.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EarningsRepositoryTest {

    @TempDir
    Path directory;
    private final UUID seller = UUID.randomUUID();
    private EarningsRepository repository;

    @BeforeEach
    void setUp() throws SQLException {
        try (var connection = connect(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE pending_earnings (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player_uuid VARCHAR(36) NOT NULL,
                        amount DOUBLE NOT NULL,
                        withdrawn BOOLEAN NOT NULL DEFAULT FALSE
                    )
                    """);
        }
        repository = new EarningsRepository(this::connect);
        repository.initialize();
    }

    @Test
    void payoutMarksOnlyTheRowsCapturedBeforeProviderCall() throws SQLException {
        UUID anotherSeller = UUID.randomUUID();
        credit(seller, 2.50);
        credit(seller, 7.25);
        credit(anotherSeller, 30);

        var payout = repository.reserve(seller, "MultiBank").orElseThrow();
        assertEquals(975L, payout.amountCents());
        assertTrue(repository.markSubmitted(payout, "MultiBank"));

        credit(seller, 4);
        assertTrue(repository.resolve(payout, true));
        assertFalse(repository.resolve(payout, true));
        assertEquals(4, pending(seller));
        assertEquals(30, pending(anotherSeller));
        assertEquals(400L, repository.reserve(seller, "MultiBank").orElseThrow().amountCents());
    }

    @Test
    void uncertainPayoutSurvivesRestartUntilAnAdministratorReleasesIt() throws SQLException {
        credit(seller, 12);
        var payout = repository.reserve(seller, "Vault").orElseThrow();
        assertTrue(repository.markSubmitted(payout, "Vault"));

        var afterRestart = new EarningsRepository(this::connect);
        var pendingPayout = afterRestart.reserve(seller, "MultiBank").orElseThrow();
        assertEquals(payout.id(), pendingPayout.id());
        assertEquals("Vault", pendingPayout.provider());
        assertEquals(EarningsRepository.Status.SUBMITTED, pendingPayout.status());
        assertFalse(afterRestart.markSubmitted(pendingPayout, "MultiBank"));
        assertEquals(12, pending(seller));

        assertTrue(afterRestart.resolve(pendingPayout, false));
        assertFalse(afterRestart.resolve(pendingPayout, true));
        var retry = afterRestart.reserve(seller, "MultiBank").orElseThrow();
        assertNotEquals(payout.id(), retry.id());
        assertEquals(1_200L, retry.amountCents());
    }

    @Test
    void emptyReservationDoesNotBlockLaterEarnings() throws SQLException {
        assertTrue(repository.reserve(seller, "MultiBank").isEmpty());
        assertTrue(repository.inspectPlayer(seller).isEmpty());
        credit(seller, 5);
        assertEquals(500L, repository.reserve(seller, "MultiBank").orElseThrow().amountCents());
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("earnings.db"));
    }

    private void credit(UUID player, double amount) throws SQLException {
        try (var connection = connect(); var statement = connection.prepareStatement(
                "INSERT INTO pending_earnings (player_uuid, amount) VALUES (?, ?)")) {
            statement.setString(1, player.toString());
            statement.setDouble(2, amount);
            statement.executeUpdate();
        }
    }

    private double pending(UUID player) throws SQLException {
        try (var connection = connect(); var statement = connection.prepareStatement("""
                SELECT COALESCE(SUM(amount), 0) FROM pending_earnings WHERE player_uuid = ? AND withdrawn = FALSE
                """)) {
            statement.setString(1, player.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getDouble(1) : 0;
            }
        }
    }
}
