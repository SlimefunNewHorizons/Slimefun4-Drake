package io.github.thebusybiscuit.slimefun4.api.geo;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TestResourceManagerScanPagination {

    @Test
    @DisplayName("Test GEO scanner page count uses 28 resources per page")
    void testCalculatePagesMatchesSlotsPerPage() {
        Assertions.assertEquals(1, ResourceManager.calculatePages(0));
        Assertions.assertEquals(1, ResourceManager.calculatePages(1));
        Assertions.assertEquals(1, ResourceManager.calculatePages(28));
        Assertions.assertEquals(2, ResourceManager.calculatePages(29));
        Assertions.assertEquals(2, ResourceManager.calculatePages(31));
        Assertions.assertEquals(2, ResourceManager.calculatePages(36));
        Assertions.assertEquals(2, ResourceManager.calculatePages(56));
        Assertions.assertEquals(3, ResourceManager.calculatePages(57));
    }

    @Test
    @DisplayName("Test GEO scanner sort key ignores legacy color codes")
    void testSortKeyStripsColorCodes() {
        String enderEssence = ResourceManager.sortKey("\u00A75Ender Essence");
        String iron = ResourceManager.sortKey("Iron Ore Chunk");
        Assertions.assertEquals("ender essence", enderEssence);
        Assertions.assertTrue(enderEssence.compareTo(iron) < 0);
    }
}
