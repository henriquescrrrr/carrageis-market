package net.milkbowl.vault.economy;

/** Test stand-in for Vault's EconomyResponse. */
public class EconomyResponse {

    private final boolean success;

    public EconomyResponse(boolean success) {
        this.success = success;
    }

    public boolean transactionSuccess() {
        return success;
    }
}
