package pt.henrique.market.command;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import pt.henrique.market.Market;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Unified /market command (aliases: /m, /shop, /cmarket, /servershop).
 * Opens the Market Hub GUI. Supports "reload" subcommand for admins.
 */
public class MarketCommand implements CommandExecutor, TabCompleter {

    private final Market plugin;

    public MarketCommand(Market plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {

        // Handle reload subcommand
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            if (!sender.hasPermission("market.admin.reload")) {
                if (sender instanceof Player p) {
                    sender.sendMessage(plugin.getMessageManager().getPrefixedP(p, "messages.no-permission"));
                } else {
                    sender.sendMessage(plugin.getMessageManager().getPrefixed("messages.no-permission"));
                }
                return true;
            }
            plugin.reload();
            if (sender instanceof Player p) {
                sender.sendMessage(plugin.getMessageManager().getPrefixedP(p, "messages.reload-success"));
            } else {
                sender.sendMessage(plugin.getMessageManager().getPrefixed("messages.reload-success"));
            }
            return true;
        }

        if (args.length > 0 && args[0].equalsIgnoreCase("kitresolve")) {
            resolveKitPurchase(sender, args);
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("earningsresolve")) {
            resolveEarnings(sender, args);
            return true;
        }

        // Only players can open the GUI
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.getMessageManager().get("messages.player-only"));
            return true;
        }

        // Check basic permission
        if (!player.hasPermission("market.use")) {
            player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "messages.no-permission"));
            return true;
        }

        if (args.length > 0 && player.hasPermission("market.community") && openCommunityTool(player, args)) {
            return true;
        }
        plugin.getGuiManager().openMainMenu(player);
        return true;
    }

    private boolean openCommunityTool(Player player, String[] args) {
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "orders" -> {
                if (plugin.getBuyOrderService().isAvailable()) {
                    plugin.getBuyOrderService().open(player);
                } else {
                    player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "buy-orders.unavailable"));
                }
            }
            case "alerts" -> {
                if (args.length == 1) {
                    plugin.getPriceAlertService().open(player);
                } else {
                    try {
                        int id = Integer.parseInt(args[1]);
                        if (id > 0 && args.length == 2) {
                            plugin.getPriceAlertService().openListing(player, id);
                        } else {
                            invalidAlertLink(player);
                        }
                    } catch (NumberFormatException exception) {
                        invalidAlertLink(player);
                    }
                }
            }
            case "kits" -> plugin.getKitService().open(player);
            case "mykits" -> plugin.getKitService().openMyKits(player);
            default -> { return false; }
        }
        return true;
    }

    private void invalidAlertLink(Player player) {
        player.sendMessage(plugin.getMessageManager().getPrefixedP(player, "community-tools.invalid-alert-link"));
    }

    private void resolveKitPurchase(CommandSender sender, String[] args) {
        var messages = plugin.getMessageManager();
        UUID id = resolutionId(sender, args, "community-tools.kit-resolve-usage", List.of("inspect", "charged", "uncharged"));
        if (id == null) return;

        if (args[2].equals("inspect")) {
            plugin.getKitService().inspectPurchase(id).whenComplete((result, failure) ->
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (failure != null || result.isEmpty()) {
                            sender.sendMessage(messages.getPrefixed("community-tools.kit-resolve-no-change"));
                            return;
                        }
                        var pending = result.get();
                        sender.sendMessage(messages.getPrefixed("community-tools.kit-resolve-details", Map.of(
                                "kit", id.toString(), "buyer", pending.buyer().toString(),
                                "price", messages.formatCurrencyCents(pending.priceCents()))));
                    }));
            return;
        }
        plugin.getKitService().resolvePurchase(id, args[2].equals("charged")).whenComplete((updated, failure) ->
                plugin.getServer().getScheduler().runTask(plugin, () -> sender.sendMessage(messages.getPrefixed(
                        failure == null && Boolean.TRUE.equals(updated) ? "community-tools.kit-resolved"
                                : "community-tools.kit-resolve-no-change"))));
    }

    private void resolveEarnings(CommandSender sender, String[] args) {
        var messages = plugin.getMessageManager();
        UUID id = resolutionId(sender, args, "community-tools.earnings-resolve-usage", List.of("inspect", "paid", "unpaid"));
        if (id == null) return;

        if (args[2].equals("inspect")) {
            plugin.getEarningsService().inspectWithdrawal(id).whenComplete((result, failure) ->
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (failure != null || result.isEmpty()) {
                            sender.sendMessage(messages.getPrefixed("community-tools.earnings-resolve-no-change"));
                            return;
                        }
                        var pending = result.get();
                        sender.sendMessage(messages.getPrefixed("community-tools.earnings-resolve-details", Map.of(
                                "operation", pending.id().toString(), "provider", pending.provider(),
                                "amount", messages.formatCurrencyCents(pending.amountCents()))));
                    }));
            return;
        }
        plugin.getEarningsService().resolveWithdrawal(id, args[2].equals("paid")).whenComplete((updated, failure) ->
                plugin.getServer().getScheduler().runTask(plugin, () -> sender.sendMessage(messages.getPrefixed(
                        failure == null && Boolean.TRUE.equals(updated) ? "community-tools.earnings-resolved"
                                : "community-tools.earnings-resolve-no-change"))));
    }

    private UUID resolutionId(CommandSender sender, String[] args, String usage, List<String> operations) {
        var messages = plugin.getMessageManager();
        if (!sender.hasPermission("market.admin")) {
            sender.sendMessage(messages.getPrefixed("messages.no-permission"));
            return null;
        }
        if (args.length == 3 && operations.contains(args[2])) {
            try {
                return UUID.fromString(args[1]);
            } catch (IllegalArgumentException ignored) {
                // Give the same usage for a malformed ID and an incomplete command.
            }
        }
        sender.sendMessage(messages.getPrefixed(usage));
        return null;
    }

    @Override
    public @Nullable List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                                 @NotNull String label, @NotNull String[] args) {
        List<String> completions = new ArrayList<>();
        if (args.length != 1) return completions;
        if (sender.hasPermission("market.admin.reload")) completions.add("reload");
        if (sender.hasPermission("market.admin")) {
            completions.add("kitresolve");
            completions.add("earningsresolve");
        }
        if (sender instanceof Player && sender.hasPermission("market.community")) {
            completions.add("alerts");
            completions.add("mykits");
            if (plugin.getBuyOrderService().isAvailable()) completions.add("orders");
            if (plugin.getConfig().getBoolean("kits.enabled", false)) completions.add("kits");
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        completions.removeIf(candidate -> !candidate.startsWith(prefix));
        return completions;
    }
}
