package pt.henrique.market.db;

import org.bukkit.Material;
import pt.henrique.market.model.BuyOrder;
import pt.henrique.market.model.BuyOrderDelivery;
import pt.henrique.market.model.ClaimItem;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class BuyOrderRepository {
    private final DatabaseManager database;

    public BuyOrderRepository(DatabaseManager database) {
        this.database = database;
    }

    public void initialize() throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS buy_orders (
                        id VARCHAR(36) PRIMARY KEY,
                        buyer_uuid VARCHAR(36) NOT NULL,
                        buyer_name VARCHAR(16) NOT NULL,
                        buyer_account VARCHAR(64) NOT NULL,
                        escrow_account VARCHAR(64) NOT NULL UNIQUE,
                        material VARCHAR(100) NOT NULL,
                        quantity INTEGER NOT NULL,
                        remaining INTEGER NOT NULL,
                        unit_cents BIGINT NOT NULL,
                        created_at BIGINT NOT NULL,
                        expires_at BIGINT NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        delivery_id VARCHAR(36)
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS buy_order_deliveries (
                        id VARCHAR(36) PRIMARY KEY,
                        order_id VARCHAR(36) NOT NULL,
                        supplier_uuid VARCHAR(36) NOT NULL,
                        supplier_account VARCHAR(64) NOT NULL,
                        supplier_lock VARCHAR(36) UNIQUE,
                        quantity INTEGER NOT NULL,
                        item_data TEXT NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        FOREIGN KEY (order_id) REFERENCES buy_orders(id)
                    )
                    """);
        }
    }

    public int countOpen(UUID buyer) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("""
                     SELECT COUNT(*) FROM buy_orders
                     WHERE buyer_uuid = ? AND status IN ('FUNDING', 'ACTIVE', 'DELIVERING', 'REFUNDING')
                     """)) {
            statement.setString(1, buyer.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        }
    }

    public void insert(BuyOrder order) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("""
                     INSERT INTO buy_orders (id, buyer_uuid, buyer_name, buyer_account, escrow_account,
                         material, quantity, remaining, unit_cents, created_at, expires_at, status)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'FUNDING')
                     """)) {
            statement.setString(1, order.id().toString());
            statement.setString(2, order.buyer().toString());
            statement.setString(3, order.buyerName());
            statement.setString(4, order.buyerAccount());
            statement.setString(5, order.escrow());
            statement.setString(6, order.material().name());
            statement.setInt(7, order.quantity());
            statement.setInt(8, order.remaining());
            statement.setLong(9, order.unitCents());
            statement.setLong(10, order.createdAt());
            statement.setLong(11, order.expiresAt());
            statement.executeUpdate();
        }
    }

    public BuyOrder get(UUID id) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("SELECT * FROM buy_orders WHERE id = ?")) {
            statement.setString(1, id.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next() ? mapOrder(rows) : null;
            }
        }
    }

    public List<BuyOrder> list(UUID owner, long now, int limit, int offset) throws SQLException {
        String scope = owner == null
                ? "status = 'ACTIVE' AND expires_at > ?"
                : "buyer_uuid = ? AND status IN ('FUNDING', 'ACTIVE', 'DELIVERING', 'REFUNDING')";
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement(
                     "SELECT * FROM buy_orders WHERE " + scope + " ORDER BY created_at DESC, id LIMIT ? OFFSET ?")) {
            if (owner == null) {
                statement.setLong(1, now);
            } else {
                statement.setString(1, owner.toString());
            }
            statement.setInt(2, limit);
            statement.setInt(3, offset);
            return readOrders(statement);
        }
    }

    public List<BuyOrder> pending(long now) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("""
                     SELECT * FROM buy_orders
                     WHERE status IN ('FUNDING', 'DELIVERING', 'REFUNDING')
                        OR (status = 'ACTIVE' AND expires_at <= ?)
                     ORDER BY created_at, id
                     """)) {
            statement.setLong(1, now);
            return readOrders(statement);
        }
    }

    private List<BuyOrder> readOrders(PreparedStatement statement) throws SQLException {
        var result = new ArrayList<BuyOrder>();
        try (var rows = statement.executeQuery()) {
            while (rows.next()) result.add(mapOrder(rows));
        }
        return result;
    }

    private BuyOrder mapOrder(ResultSet rows) throws SQLException {
        return new BuyOrder(
                UUID.fromString(rows.getString("id")), UUID.fromString(rows.getString("buyer_uuid")),
                rows.getString("buyer_name"), rows.getString("buyer_account"), rows.getString("escrow_account"),
                Material.valueOf(rows.getString("material")), rows.getInt("quantity"), rows.getInt("remaining"),
                rows.getLong("unit_cents"), rows.getLong("created_at"), rows.getLong("expires_at"),
                BuyOrder.Status.valueOf(rows.getString("status")));
    }

    public boolean markStatus(BuyOrder order, BuyOrder.Status status) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement(
                     "UPDATE buy_orders SET status = ? WHERE id = ? AND status = ?")) {
            statement.setString(1, status.name());
            statement.setString(2, order.id().toString());
            statement.setString(3, order.status().name());
            return statement.executeUpdate() == 1;
        }
    }

    public boolean reserveDelivery(BuyOrderDelivery delivery, long now) throws SQLException {
        return transaction(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE buy_orders SET status = 'DELIVERING', delivery_id = ?
                    WHERE id = ? AND status = 'ACTIVE' AND expires_at > ?
                        AND remaining >= ? AND buyer_uuid <> ?
                    """)) {
                statement.setString(1, delivery.id().toString());
                statement.setString(2, delivery.orderId().toString());
                statement.setLong(3, now);
                statement.setInt(4, delivery.quantity());
                statement.setString(5, delivery.supplier().toString());
                if (statement.executeUpdate() != 1) return false;
            }
            try (var statement = connection.prepareStatement("""
                    INSERT INTO buy_order_deliveries (id, order_id, supplier_uuid, supplier_account,
                        supplier_lock, quantity, item_data, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'RESERVED')
                    """)) {
                statement.setString(1, delivery.id().toString());
                statement.setString(2, delivery.orderId().toString());
                statement.setString(3, delivery.supplier().toString());
                statement.setString(4, delivery.supplierAccount());
                statement.setString(5, delivery.supplier().toString());
                statement.setInt(6, delivery.quantity());
                statement.setString(7, String.join("\n", delivery.items()));
                statement.executeUpdate();
                return true;
            }
        });
    }

    public BuyOrderDelivery pendingDelivery(UUID orderId) throws SQLException {
        return lookupDelivery("SELECT d.* FROM buy_orders o JOIN buy_order_deliveries d ON d.id = o.delivery_id WHERE o.id = ?",
                orderId);
    }

    public BuyOrderDelivery supplierDelivery(UUID supplier) throws SQLException {
        return lookupDelivery("SELECT * FROM buy_order_deliveries WHERE supplier_lock = ?", supplier);
    }

    private BuyOrderDelivery lookupDelivery(String query, UUID id) throws SQLException {
        try (var connection = database.getConnection(); var statement = connection.prepareStatement(query)) {
            statement.setString(1, id.toString());
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                return new BuyOrderDelivery(
                        UUID.fromString(rows.getString("id")), UUID.fromString(rows.getString("order_id")),
                        UUID.fromString(rows.getString("supplier_uuid")), rows.getString("supplier_account"),
                        rows.getInt("quantity"), rows.getString("item_data").lines().toList(),
                        BuyOrderDelivery.Status.valueOf(rows.getString("status")));
            }
        }
    }

    public boolean markRemoved(BuyOrderDelivery delivery) throws SQLException {
        try (var connection = database.getConnection();
             var statement = connection.prepareStatement("""
                     UPDATE buy_order_deliveries SET status = 'REMOVED'
                     WHERE id = ? AND status = 'RESERVED' AND supplier_lock = ?
                     """)) {
            statement.setString(1, delivery.id().toString());
            statement.setString(2, delivery.supplier().toString());
            return statement.executeUpdate() == 1;
        }
    }

    public boolean commitDelivery(BuyOrder order, BuyOrderDelivery delivery, long now) throws SQLException {
        return transaction(connection -> {
            if (!finishDelivery(connection, delivery, "REMOVED", "COMMITTED")) return false;
            int remaining = order.remaining() - delivery.quantity();
            releaseOrder(connection, order.id(), delivery.id(), remaining, remaining == 0 ? "CLOSED" : "ACTIVE");
            for (String item : delivery.items()) {
                database.insertClaim(connection, order.buyer(), item, ClaimItem.ClaimReason.BUY_ORDER,
                        "Buy order " + order.id(), now);
            }
            return true;
        });
    }

    public boolean abortDelivery(BuyOrder order, BuyOrderDelivery delivery) throws SQLException {
        return transaction(connection -> {
            if (!finishDelivery(connection, delivery, "RESERVED", "ABORTED")) return false;
            releaseOrder(connection, order.id(), delivery.id(), order.remaining(), "ACTIVE");
            return true;
        });
    }

    private boolean finishDelivery(Connection connection, BuyOrderDelivery delivery, String expected, String status)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE buy_order_deliveries SET status = ?, supplier_lock = NULL
                WHERE id = ? AND status = ? AND supplier_lock = ?
                """)) {
            statement.setString(1, status);
            statement.setString(2, delivery.id().toString());
            statement.setString(3, expected);
            statement.setString(4, delivery.supplier().toString());
            return statement.executeUpdate() == 1;
        }
    }

    private void releaseOrder(Connection connection, UUID orderId, UUID deliveryId, int remaining, String status)
            throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE buy_orders SET status = ?, remaining = ?, delivery_id = NULL
                WHERE id = ? AND status = 'DELIVERING' AND delivery_id = ?
                """)) {
            statement.setString(1, status);
            statement.setInt(2, remaining);
            statement.setString(3, orderId.toString());
            statement.setString(4, deliveryId.toString());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Delivery no longer owns buy order " + orderId);
            }
        }
    }

    private boolean transaction(Transaction body) throws SQLException {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try {
                boolean changed = body.run(connection);
                if (changed) {
                    connection.commit();
                } else {
                    connection.rollback();
                }
                return changed;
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

    @FunctionalInterface
    private interface Transaction {
        boolean run(Connection connection) throws SQLException;
    }
}
