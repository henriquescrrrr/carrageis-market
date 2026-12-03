package pt.henrique.market.db;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pt.henrique.market.db.PriceAlertRepository.Alert;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceAlertRepositoryTest {
    @TempDir
    Path directory;

    @Test
    void persistsOwnerChangesAndNotifiesOncePerListing() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        PriceAlertRepository repository = repository();
        assertTrue(repository.save(owner, new Alert(Material.DIAMOND, 500)));
        assertTrue(repository.save(other, new Alert(Material.DIAMOND, 200)));
        assertTrue(repository.save(owner, new Alert(Material.DIAMOND, 450)));

        PriceAlertRepository reopened = repository();
        assertEquals(List.of(new Alert(Material.DIAMOND, 450)), reopened.list(owner));
        assertEquals(List.of(new Alert(Material.DIAMOND, 200)), reopened.list(other));
        var expires = Instant.now().plusSeconds(120);
        assertFalse(reopened.markNotified(owner, Material.DIAMOND, 1, 451, expires));
        assertTrue(reopened.markNotified(owner, Material.DIAMOND, 1, 450, expires));
        assertFalse(repository().markNotified(owner, Material.DIAMOND, 1, 450, expires));
        assertFalse(reopened.markNotified(other, Material.DIAMOND, 1, 450, expires));
        assertTrue(reopened.markNotified(other, Material.DIAMOND, 2, 200, expires));

        reopened.remove(owner, Material.DIAMOND);
        assertEquals(List.of(), reopened.list(owner));
        assertEquals(List.of(new Alert(Material.DIAMOND, 200)), reopened.list(other));
        assertFalse(reopened.markNotified(owner, Material.DIAMOND, 3, 100, expires));
    }

    @Test
    void capsNewAlertsAndLetsPlayersEditExistingOnes() throws Exception {
        UUID owner = UUID.randomUUID();
        PriceAlertRepository repository = repository();
        List<Material> materials = List.of(Material.DIAMOND, Material.COAL, Material.COPPER_INGOT,
                Material.IRON_INGOT, Material.GOLD_INGOT, Material.NETHERITE_INGOT,
                Material.AMETHYST_SHARD, Material.LAPIS_LAZULI, Material.EMERALD, Material.QUARTZ,
                Material.FLINT, Material.STICK, Material.STONE, Material.GRANITE, Material.DIORITE,
                Material.ANDESITE, Material.DEEPSLATE, Material.COBBLESTONE);
        assertEquals(PriceAlertRepository.MAX_ALERTS, materials.size());
        for (Material material : materials) {
            assertTrue(repository.save(owner, new Alert(material, 100)));
        }
        assertFalse(repository.save(owner, new Alert(Material.COBBLED_DEEPSLATE, 100)));
        assertTrue(repository.save(owner, new Alert(Material.DIAMOND, 200)));
        assertTrue(repository.list(owner).contains(new Alert(Material.DIAMOND, 200)));
        assertEquals(PriceAlertRepository.MAX_ALERTS, repository.list(owner).size());
    }

    private PriceAlertRepository repository() throws Exception {
        String path = directory.resolve("price-alerts.sqlite").toString();
        PriceAlertRepository repository = new PriceAlertRepository(
                () -> DriverManager.getConnection("jdbc:sqlite:" + path));
        repository.initialize();
        return repository;
    }
}
