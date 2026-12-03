package pt.henrique.market.gui;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;

/** Vault economy with an unlimited balance, enough for Market to enable in a mock server. */
public class TestEconomy implements Economy {

    public String getName() {
        return "TestEconomy";
    }

    public double getBalance(OfflinePlayer player) {
        return 1_000_000;
    }

    public EconomyResponse withdrawPlayer(OfflinePlayer player, double amount) {
        return new EconomyResponse(true);
    }

    public EconomyResponse depositPlayer(OfflinePlayer player, double amount) {
        return new EconomyResponse(true);
    }
}
