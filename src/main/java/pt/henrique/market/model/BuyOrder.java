package pt.henrique.market.model;

import org.bukkit.Material;

import java.util.UUID;

public record BuyOrder(UUID id, UUID buyer, String buyerName, String buyerAccount, String escrow,
                       Material material, int quantity, int remaining, long unitCents,
                       long createdAt, long expiresAt, Status status) {
    public long remainingCents() {
        return Math.multiplyExact(unitCents, remaining);
    }

    public enum Status {
        FUNDING, ACTIVE, DELIVERING, REFUNDING, CLOSED, REJECTED
    }
}
