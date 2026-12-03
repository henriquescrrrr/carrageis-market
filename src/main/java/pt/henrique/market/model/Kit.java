package pt.henrique.market.model;

import java.util.List;
import java.util.UUID;

public record Kit(UUID id, UUID seller, String sellerName, long priceCents, long expiresAt,
                  List<String> serializedStacks) {

    public Kit {
        serializedStacks = List.copyOf(serializedStacks);
    }
}
