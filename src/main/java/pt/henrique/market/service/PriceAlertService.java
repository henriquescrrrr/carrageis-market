package pt.henrique.market.service;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import pt.henrique.market.Market;
import pt.henrique.market.config.MessageManager;
import pt.henrique.market.db.PriceAlertRepository;
import pt.henrique.market.db.PriceAlertRepository.Alert;
import pt.henrique.market.economy.EconomyManager;
import pt.henrique.market.gui.PriceAlertMenu;
import pt.henrique.market.model.Listing;
import pt.henrique.market.servershop.gui.ShopSearch;
import pt.henrique.market.util.ItemBuilder;

import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;

public final class PriceAlertService {
    private static final String PREFIX = "price-alerts.";
    private static final int NOTICE_LIMIT = 5;
    private static final int QUERY_LENGTH = 64;
    private static final int PREVIOUS = 45;
    private static final int SEARCH_OR_EDIT = 47;
    private static final int PRIMARY = 49;
    private static final int NEXT = 50;
    private static final int REMOVE = 51;
    private static final int BACK = 53;
    private static final long DEFAULT_CEILING = 1_000;
    private static final long MAX_CEILING = 100_000_000_000L;
    private static final int[] PRICE_STEPS = {1, 10, 100, 1_000, 10_000, 100_000};

    private final Market plugin;
    private final PriceAlertRepository repository;

    public PriceAlertService(Market plugin) {
        this.plugin = plugin;
        repository = new PriceAlertRepository(plugin.getDatabaseManager());
    }

    public void initialize() throws SQLException {
        repository.initialize();
    }

    public void open(Player player) {
        if (!allowed(player)) {
            return;
        }
        complete(player, load(player), alerts -> {
            PriceAlertMenu menu = menu(player, "menu");
            for (int i = 0; i < alerts.size(); i++) {
                Alert alert = alerts.get(i);
                menu.button(i, new ItemBuilder(alert.material())
                        .lore(label(player, "max-unit", money(alert.maxUnitCents())), label(player, "view"))
                        .build(), () -> openMatches(player, alert.material(), 0));
            }
            if (alerts.isEmpty()) {
                empty(player, menu, "no-alerts");
            }
            menu.button(PRIMARY, icon(player, Material.WRITABLE_BOOK, "add"), () -> openCatalog(player, "", 0));
            back(player, menu, () -> plugin.getGuiManager().openCommunityMenu(player));
            menu.open();
        });
    }

    private void openCatalog(Player player, String query, int requestedPage) {
        String filter = normalize(query);
        String alias = messages().getSearchAliasesP(player).getOrDefault(query.toLowerCase(Locale.ROOT), filter);
        String aliasFilter = normalize(alias);
        List<Material> materials = Arrays.stream(Material.values())
                .filter(material -> !material.isLegacy() && material.isItem() && !material.isAir())
                .filter(material -> normalize(material.name()).contains(filter)
                        || normalize(material.name()).contains(aliasFilter))
                .sorted(Comparator.comparing(Material::name))
                .toList();
        int page = page(requestedPage, materials.size());
        int start = page * PriceAlertMenu.GRID_SIZE;
        PriceAlertMenu menu = menu(player, "choose-item");
        for (int i = start; i < Math.min(start + PriceAlertMenu.GRID_SIZE, materials.size()); i++) {
            Material material = materials.get(i);
            menu.button(i - start, new ItemStack(material), () -> complete(player, load(player), alerts -> {
                long ceiling = find(alerts, material).map(Alert::maxUnitCents).orElse(DEFAULT_CEILING);
                editPrice(player, material, ceiling, () -> openCatalog(player, query, page));
            }));
        }
        if (materials.isEmpty()) {
            empty(player, menu, "no-items");
        }
        pages(player, menu, page, materials.size(), next -> openCatalog(player, query, next));
        menu.button(SEARCH_OR_EDIT, icon(player, Material.COMPASS, "search"),
                () -> ShopSearch.prompt(plugin, player, text -> {
                    if (allowed(player)) {
                        openCatalog(player, text.substring(0, Math.min(QUERY_LENGTH, text.length())), 0);
                    }
                }, () -> {
                    if (allowed(player)) {
                        openCatalog(player, query, page);
                    }
                }));
        back(player, menu, () -> open(player));
        menu.open();
    }

    private void editPrice(Player player, Material material, long ceiling, Runnable back) {
        PriceAlertMenu menu = menu(player, "choose-price");
        menu.item(22, new ItemBuilder(material).lore(label(player, "max-unit", money(ceiling))).build());
        for (int i = 0; i < PRICE_STEPS.length; i++) {
            long step = PRICE_STEPS[i];
            long lower = Math.max(1, ceiling - step);
            long higher = Math.min(MAX_CEILING, ceiling + step);
            if (lower != ceiling) {
                menu.button(28 + i, new ItemBuilder(Material.RED_STAINED_GLASS_PANE)
                        .name("&c-" + money(ceiling - lower)).build(),
                        () -> editPrice(player, material, lower, back));
            }
            if (higher != ceiling) {
                menu.button(10 + i, new ItemBuilder(Material.LIME_STAINED_GLASS_PANE)
                        .name("&a+" + money(higher - ceiling)).build(),
                        () -> editPrice(player, material, higher, back));
            }
        }
        UUID owner = player.getUniqueId();
        menu.button(PRIMARY, icon(player, Material.LIME_WOOL, "save"),
                () -> complete(player, query(() -> repository.save(owner, new Alert(material, ceiling))), saved -> {
                    send(player, saved ? "saved" : "limit");
                    open(player);
                }));
        back(player, menu, back);
        menu.open();
    }

    private void openMatches(Player player, Material material, int requestedPage) {
        UUID owner = player.getUniqueId();
        var matches = load(player).thenCompose(alerts -> {
            Optional<Alert> alert = find(alerts, material);
            if (alert.isEmpty()) {
                return CompletableFuture.completedFuture(new AlertListings(null, List.of()));
            }
            return plugin.getListingService().getActiveListings().thenApply(listings -> new AlertListings(
                    alert.get(), matchListings(owner, List.of(alert.get()), listings)));
        });
        complete(player, matches, entries -> {
            if (entries.alert() == null) {
                open(player);
                return;
            }
            PriceAlertMenu menu = menu(player, "matches");
            int page = page(requestedPage, entries.listings().size());
            int start = page * PriceAlertMenu.GRID_SIZE;
            for (int i = start; i < Math.min(start + PriceAlertMenu.GRID_SIZE, entries.listings().size()); i++) {
                Listing listing = entries.listings().get(i);
                menu.button(i - start, listingIcon(player, listing), () -> openListing(player, listing.getId()));
            }
            if (entries.listings().isEmpty()) {
                empty(player, menu, "no-matches");
            }
            pages(player, menu, page, entries.listings().size(), next -> openMatches(player, material, next));
            menu.button(SEARCH_OR_EDIT, icon(player, Material.WRITABLE_BOOK, "edit"),
                    () -> editPrice(player, material, entries.alert().maxUnitCents(),
                            () -> openMatches(player, material, page)));
            menu.button(REMOVE, icon(player, Material.RED_WOOL, "remove"), () -> complete(player, query(() -> {
                repository.remove(owner, material);
                return true;
            }), removed -> {
                send(player, "removed");
                open(player);
            }));
            back(player, menu, () -> open(player));
            menu.open();
        });
    }

    public void openListing(Player player, int listingId) {
        if (!allowed(player) || listingId <= 0) {
            return;
        }
        UUID owner = player.getUniqueId();
        var listing = plugin.getListingService().getListing(listingId).thenCombine(load(player),
                (found, alerts) -> found.filter(candidate -> matches(owner, alerts, candidate)));
        complete(player, listing, found -> {
            if (found.isEmpty()) {
                player.sendMessage(messages().getPrefixedP(player, "messages.listing-not-found"));
                return;
            }
            Listing offer = found.get();
            PriceAlertMenu menu = menu(player, "listing");
            menu.item(22, listingIcon(player, offer));
            menu.button(PRIMARY, new ItemBuilder(Material.LIME_WOOL).name(messages().getButtonP(player, "buy"))
                    .build(), () -> buy(player, offer));
            back(player, menu, () -> openMatches(player, offer.getItem().getType(), 0));
            menu.open();
        });
    }

    private void buy(Player player, Listing listing) {
        if (!listing.isActive()) {
            player.sendMessage(messages().getPrefixedP(player, "messages.listing-not-found"));
            return;
        }
        player.closeInventory();
        plugin.getListingService().purchaseListing(listing.getId(), player).whenComplete((result, failure) ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (failure != null) {
                        fail(player, failure);
                    } else if (player.isOnline()) {
                        switch (result) {
                            case SUCCESS -> player.sendMessage(messages().getPrefixedP(player,
                                    "messages.listing-purchased", Map.of(
                                            "item", listing.getItem().getType().name(),
                                            "amount", String.valueOf(listing.getAmount()),
                                            "price", messages().formatCurrency(listing.getPrice()))));
                            case INSUFFICIENT_FUNDS -> player.sendMessage(messages().getPrefixedP(player,
                                    "messages.listing-insufficient-funds", "price",
                                    messages().formatCurrency(listing.getPrice())));
                            default -> player.sendMessage(messages().getPrefixedP(player, "messages.listing-not-found"));
                        }
                    }
                }));
    }

    public void notifyOnJoin(Player player) {
        if (!allowed(player)) {
            return;
        }
        UUID owner = player.getUniqueId();
        load(player).thenCompose(alerts -> {
            if (alerts.isEmpty()) {
                return CompletableFuture.completedFuture(List.<Listing>of());
            }
            return plugin.getListingService().getActiveListings().thenCompose(listings -> query(() -> {
                List<Listing> notices = new ArrayList<>();
                for (Listing listing : matchListings(owner, alerts, listings)) {
                    if (repository.markNotified(owner, listing.getItem().getType(), listing.getId(),
                            unitCents(listing), listing.getExpiresAt())) {
                        notices.add(listing);
                    }
                    if (notices.size() == NOTICE_LIMIT) {
                        break;
                    }
                }
                return notices;
            }));
        }).whenComplete((notices, failure) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (failure != null) {
                fail(player, failure);
                return;
            }
            if (!allowed(player)) {
                query(() -> {
                    for (Listing notice : notices) {
                        repository.unmarkNotified(owner, notice.getId());
                    }
                    return true;
                }).exceptionally(error -> {
                    plugin.getLogger().log(Level.WARNING, "Could not release undelivered price alerts", error);
                    return false;
                });
                return;
            }
            for (Listing notice : notices) {
                if (notice.isActive()) {
                    var message = messages().getPrefixedP(player, PREFIX + "notice",
                                    "price", money(unitCents(notice)))
                            .replaceText(text -> text.matchLiteral("{item}")
                                    .replacement(Component.translatable(notice.getItem().translationKey())))
                            .clickEvent(ClickEvent.runCommand("/market alerts " + notice.getId()));
                    player.sendMessage(message);
                }
            }
        }));
    }

    private CompletableFuture<List<Alert>> load(Player player) {
        UUID owner = player.getUniqueId();
        return query(() -> repository.list(owner));
    }

    private static List<Listing> matchListings(UUID owner, List<Alert> alerts, List<Listing> listings) {
        return listings.stream()
                .filter(listing -> matches(owner, alerts, listing))
                .sorted(Comparator.comparingLong(PriceAlertService::unitCents).thenComparingInt(Listing::getId))
                .toList();
    }

    static boolean matches(UUID owner, List<Alert> alerts, Listing listing) {
        if (listing.getId() <= 0 || !listing.isActive() || owner.equals(listing.getSellerUuid())
                || listing.getItem() == null || listing.getAmount() < 1) {
            return false;
        }
        long price = unitCents(listing);
        return price > 0 && find(alerts, listing.getItem().getType())
                .filter(alert -> price <= alert.maxUnitCents()).isPresent();
    }

    static long unitCents(Listing listing) {
        if (!Double.isFinite(listing.getPrice()) || listing.getPrice() <= 0 || listing.getAmount() < 1) {
            return -1;
        }
        try {
            return Math.ceilDiv(EconomyManager.toCents(listing.getPrice()), listing.getAmount());
        } catch (ArithmeticException invalidPrice) {
            return -1;
        }
    }

    private static Optional<Alert> find(List<Alert> alerts, Material material) {
        return alerts.stream().filter(alert -> alert.material() == material).findFirst();
    }

    private static String normalize(String query) {
        return Normalizer.normalize(query.trim(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private PriceAlertMenu menu(Player player, String title) {
        return new PriceAlertMenu(plugin, player, label(player, title));
    }

    private void back(Player player, PriceAlertMenu menu, Runnable callback) {
        menu.button(BACK, new ItemBuilder(Material.BARRIER).name(messages().getButtonP(player, "back"))
                .build(), callback);
    }

    private void empty(Player player, PriceAlertMenu menu, String key) {
        menu.item(22, icon(player, Material.PAPER, key));
    }

    private static int page(int requestedPage, int size) {
        return Math.max(0, Math.min(requestedPage, (size - 1) / PriceAlertMenu.GRID_SIZE));
    }

    private void pages(Player player, PriceAlertMenu menu, int page, int size, Consumer<Integer> turn) {
        if (page > 0) {
            menu.button(PREVIOUS, new ItemBuilder(Material.ARROW)
                    .name(messages().getButtonP(player, "previous-page")).build(), () -> turn.accept(page - 1));
        }
        if ((page + 1) * PriceAlertMenu.GRID_SIZE < size) {
            menu.button(NEXT, new ItemBuilder(Material.ARROW)
                    .name(messages().getButtonP(player, "next-page")).build(), () -> turn.accept(page + 1));
        }
    }

    private ItemStack icon(Player player, Material material, String key) {
        return new ItemBuilder(material).name(label(player, key)).build();
    }

    private ItemStack listingIcon(Player player, Listing listing) {
        return new ItemBuilder(listing.getItem()).addLore(List.of(
                label(player, "seller", listing.getSellerName()),
                label(player, "amount", String.valueOf(listing.getAmount())),
                label(player, "total", messages().formatCurrency(listing.getPrice())),
                label(player, "unit", money(unitCents(listing))))).build();
    }

    private String label(Player player, String key) {
        return messages().getRaw(messages().getPlayerLanguage(player), PREFIX + key);
    }

    private String label(Player player, String key, String value) {
        return label(player, key).replace("{value}", value);
    }

    private void send(Player player, String key) {
        player.sendMessage(messages().getPrefixedP(player, PREFIX + key));
    }

    private MessageManager messages() {
        return plugin.getMessageManager();
    }

    private String money(long cents) {
        return messages().formatCurrencyCents(cents);
    }

    private static boolean allowed(Player player) {
        return player.isOnline() && player.hasPermission("market.use") && player.hasPermission("market.community");
    }

    private <T> void complete(Player player, CompletableFuture<T> result, Consumer<T> callback) {
        var inventory = player.getOpenInventory().getTopInventory();
        result.whenComplete((value, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (error != null) {
                fail(player, error);
            } else if (allowed(player) && Objects.equals(inventory, player.getOpenInventory().getTopInventory())) {
                callback.accept(value);
            }
        }));
    }

    private void fail(Player player, Throwable failure) {
        plugin.getLogger().log(Level.WARNING, "Price alert operation failed", failure);
        if (allowed(player)) {
            send(player, "error");
        }
    }

    private static <T> CompletableFuture<T> query(SqlQuery<T> work) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return work.run();
            } catch (SQLException failure) {
                throw new CompletionException(failure);
            }
        });
    }

    @FunctionalInterface
    private interface SqlQuery<T> {
        T run() throws SQLException;
    }

    private record AlertListings(Alert alert, List<Listing> listings) {}
}
