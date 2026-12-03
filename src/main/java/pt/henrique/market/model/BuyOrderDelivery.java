package pt.henrique.market.model;

import java.util.List;
import java.util.UUID;

public record BuyOrderDelivery(UUID id, UUID orderId, UUID supplier, String supplierAccount,
                               int quantity, List<String> items, Status status) {
    public BuyOrderDelivery {
        items = List.copyOf(items);
    }

    public enum Status {
        RESERVED, REMOVED, COMMITTED, ABORTED
    }
}
