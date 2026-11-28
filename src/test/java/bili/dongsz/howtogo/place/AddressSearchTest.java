package bili.dongsz.howtogo.place;

import bili.dongsz.howtogo.road.RoadClass;
import bili.dongsz.howtogo.road.RoadNetwork;
import bili.dongsz.howtogo.road.RoadNode;
import bili.dongsz.howtogo.road.RoadSegment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AddressSearchTest {

    @Test
    void divisionContainmentAndAddressResolutionInheritAndOverride() {
        RoadNetwork network = new RoadNetwork();
        AdminDivision region = AdminDivision.ofRect(1, AdminDivision.Level.REGION, "East", 0,
                -500, -500, 500, 500);
        AdminDivision city = AdminDivision.ofRect(2, AdminDivision.Level.CITY, "Capital", region.id(),
                -200, -200, 200, 200);
        AdminDivision district = AdminDivision.ofRect(3, AdminDivision.Level.DISTRICT, "Central", city.id(),
                -100, -100, 100, 100);
        network.putDivision(region);
        network.putDivision(city);
        network.putDivision(district);

        RoadNode s1 = network.addNode(-50, 64, 0, RoadNode.Type.JUNCTION, null);
        RoadNode s2 = network.addNode(50, 64, 0, RoadNode.Type.JUNCTION, null);
        RoadSegment street = network.newSegment(RoadClass.ROAD, 64, 2);
        street.addVertex(-50, 0);
        street.addVertex(50, 0);
        street.setFromNode(s1.id());
        street.setToNode(s2.id());
        street.setName("Main St");
        network.addSegment(street);

        PlaceAddressRecord override = PlaceAddressRecord.of("128", "", "", "", "North", "");
        ResolvedPlaceAddress resolved = ResolvedPlaceAddress.resolve(
                network, 10, 4, 24.0, override, null);

        assertEquals("128", resolved.streetNumber());
        assertEquals("Main St", resolved.street());
        assertEquals("Central", resolved.district());
        assertEquals("Capital", resolved.city());
        assertEquals("North", resolved.province());
        assertEquals("East", resolved.region());
    }

    @Test
    void matchesCommaHierarchyAndScopedPrefixes() {
        ResolvedPlaceAddress address = new ResolvedPlaceAddress(
                "128", "Main St", "Central", "Capital", "North", "East",
                PlaceAddress.Address.NONE);
        PlaceDetails details = PlaceDetails.EMPTY;

        assertTrue(AddressSearch.match("128 Main St, Central, Capital",
                AddressQueryMode.COMMA, "Town Hall", "10, 4", address, details, false).matched());
        assertTrue(AddressSearch.match("East > North > Capital > Central",
                AddressQueryMode.HIERARCHY, "Town Hall", "10, 4", address, details, true).matched());
        assertTrue(AddressSearch.match("city:Capital district:Central no:128",
                AddressQueryMode.FLEXIBLE, "Town Hall", "10, 4", address, details, false).matched());
        assertTrue(AddressSearch.match("市:Capital 区:Central",
                AddressQueryMode.FLEXIBLE, "Town Hall", "10, 4", address, details, true).matched());

        assertFalse(AddressSearch.match("city:Harbor",
                AddressQueryMode.FLEXIBLE, "Town Hall", "10, 4", address, details, false).matched());
    }

    @Test
    void chunkBasedDivisionContainmentAndResolutionWorkWithNegativeAndBoundaryCoords() {
        assertEquals(-1, AdminDivision.blockToChunk(-0.1));
        assertEquals(0, AdminDivision.blockToChunk(15.9));
        assertEquals(1, AdminDivision.blockToChunk(16.0));

        AdminDivision province = AdminDivision.ofChunks(10, AdminDivision.Level.PROVINCE, "Bay Area", 0,
                List.of(AdminDivision.chunkKey(0, 0), AdminDivision.chunkKey(-1, 0)));
        AdminDivision district = AdminDivision.ofChunks(11, AdminDivision.Level.DISTRICT, "Harbor Ward",
                province.id(), List.of(AdminDivision.chunkKey(0, 0)));

        assertTrue(district.hasChunks());
        assertEquals(1, district.chunkCount());
        assertTrue(district.contains(15.9, 15.9));
        assertFalse(district.contains(16.0, 8.0));
        assertTrue(province.contains(-1.0, 2.0));
        assertEquals(Set.of(AdminDivision.chunkKey(0, 0)), district.coveredChunks(100));

        RoadNetwork network = new RoadNetwork();
        network.putDivision(province);
        network.putDivision(district);

        ResolvedPlaceAddress resolved = ResolvedPlaceAddress.resolve(network, 15, 15, 16.0, null, null);
        assertEquals("Bay Area", resolved.province());
        assertEquals("Harbor Ward", resolved.district());
    }

    @Test
    void divisionEditorBoxPaintEraseAndPolygonConversionBehaveCleanly() {
        List<Long> box = AdminDivisionEditor.boxChunks(-1, 0, 1, 1, 100);
        assertEquals(6, AdminDivisionEditor.boxChunkCount(-1, 0, 1, 1));
        assertEquals(6, box.size());

        RoadNetwork network = new RoadNetwork();
        AdminDivision north = AdminDivision.ofChunks(1, AdminDivision.Level.DISTRICT, "North", 0, List.of());
        AdminDivision south = AdminDivision.ofRect(2, AdminDivision.Level.DISTRICT, "South", 0,
                0, 0, 47, 31);
        AdminDivision metro = AdminDivision.ofChunks(3, AdminDivision.Level.CITY, "Metro", 0, box);
        network.putDivision(north);
        network.putDivision(south);
        network.putDivision(metro);

        // Box-paint into North across (-1..1, 0..1): carves overlapping chunks from South, leaves Metro untouched.
        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.DISTRICT, north.id(), box, false));
        AdminDivision updatedNorth = network.division(north.id());
        AdminDivision updatedSouth = network.division(south.id());
        assertEquals(6, updatedNorth.chunkCount());
        assertTrue(updatedNorth.hasChunk(-1, 0));
        assertTrue(updatedNorth.hasChunk(1, 1));
        assertTrue(updatedSouth.hasChunks());
        assertEquals(2, updatedSouth.chunkCount());
        assertTrue(updatedSouth.hasChunk(2, 0));
        assertTrue(updatedSouth.hasChunk(2, 1));
        assertEquals(6, network.division(metro.id()).chunkCount());

        // Box-erase the two chunks at x=1 from North.
        List<Long> eraseBox = AdminDivisionEditor.boxChunks(1, 0, 1, 1, 100);
        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.DISTRICT, 0, eraseBox, true));
        AdminDivision afterErase = network.division(north.id());
        assertEquals(4, afterErase.chunkCount());
        assertFalse(afterErase.hasChunk(1, 0));
        assertFalse(afterErase.hasChunk(1, 1));
        assertTrue(afterErase.hasChunk(0, 0));
    }

    @Test
    void childDivisionPaintingIsClippedToParentAndAncestorBounds() {
        RoadNetwork network = new RoadNetwork();
        AdminDivision east = AdminDivision.ofChunks(1, AdminDivision.Level.REGION, "East", 0,
                AdminDivisionEditor.boxChunks(0, 0, 1, 1, 100));
        AdminDivision west = AdminDivision.ofChunks(2, AdminDivision.Level.REGION, "West", 0,
                AdminDivisionEditor.boxChunks(-2, 0, -1, 1, 100));
        AdminDivision north = AdminDivision.ofChunks(3, AdminDivision.Level.PROVINCE, "North", east.id(), List.of());
        AdminDivision south = AdminDivision.ofChunks(4, AdminDivision.Level.PROVINCE, "South", east.id(),
                List.of(AdminDivision.chunkKey(1, 1)));
        AdminDivision farWest = AdminDivision.ofChunks(5, AdminDivision.Level.PROVINCE, "FarWest", west.id(),
                List.of(AdminDivision.chunkKey(-1, 0)));
        network.putDivision(east);
        network.putDivision(west);
        network.putDivision(north);
        network.putDivision(south);
        network.putDivision(farWest);

        // Box-paint (-1..2, 0..1) into North (under East): only (0..1, 0..1) inside East apply.
        List<Long> box = AdminDivisionEditor.boxChunks(-1, 0, 2, 1, 100);
        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.PROVINCE, north.id(), box, false));

        AdminDivision updatedNorth = network.division(north.id());
        assertEquals(4, updatedNorth.chunkCount());
        assertTrue(updatedNorth.hasChunk(0, 0));
        assertTrue(updatedNorth.hasChunk(1, 1));
        assertFalse(updatedNorth.hasChunk(-1, 0));
        assertFalse(updatedNorth.hasChunk(2, 0));

        // Sibling inside the same parent loses overlapping chunk; sibling under another parent stays untouched.
        assertEquals(0, network.division(south.id()).chunkCount());
        assertEquals(1, network.division(farWest.id()).chunkCount());
        assertTrue(network.division(farWest.id()).hasChunk(-1, 0));

        // Completely outside parent returns false and reports East as blocking ancestor.
        assertFalse(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.PROVINCE, north.id(),
                List.of(AdminDivision.chunkKey(5, 5)), false));
        assertEquals(east, AdminDivisionEditor.blockingAncestorAt(network, updatedNorth, 5, 5));

        // Empty parent blocks painting and is reported by blockingParentFor.
        AdminDivision emptyRegion = AdminDivision.ofChunks(6, AdminDivision.Level.REGION, "EmptyRegion", 0, List.of());
        AdminDivision orphanProv = AdminDivision.ofChunks(7, AdminDivision.Level.PROVINCE, "OrphanProv",
                emptyRegion.id(), List.of());
        network.putDivision(emptyRegion);
        network.putDivision(orphanProv);
        assertFalse(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.PROVINCE, orphanProv.id(),
                List.of(AdminDivision.chunkKey(0, 0)), false));
        assertEquals(emptyRegion, AdminDivisionEditor.blockingParentFor(network, orphanProv));

        // Polygon-backed parent + transitive ancestry + legacy rect child clipping on conversion.
        AdminDivision midProv = AdminDivision.ofRect(8, AdminDivision.Level.PROVINCE, "MidProv", east.id(),
                0, 0, 31, 15);
        AdminDivision capital = AdminDivision.ofRect(9, AdminDivision.Level.CITY, "Capital", midProv.id(),
                -16, 0, 15, 15);
        network.putDivision(midProv);
        network.putDivision(capital);

        assertTrue(AdminDivisionEditor.isChunkAllowedFor(network, capital, 0, 0));
        assertTrue(AdminDivisionEditor.isChunkAllowedFor(network, capital, 1, 0));
        assertFalse(AdminDivisionEditor.isChunkAllowedFor(network, capital, 1, 1));
        assertFalse(AdminDivisionEditor.isChunkAllowedFor(network, capital, -1, 0));

        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.CITY, capital.id(),
                List.of(AdminDivision.chunkKey(1, 0)), false));
        AdminDivision convertedCapital = network.division(capital.id());
        assertTrue(convertedCapital.hasChunks());
        assertEquals(2, convertedCapital.chunkCount());
        assertTrue(convertedCapital.hasChunk(0, 0));
        assertTrue(convertedCapital.hasChunk(1, 0));
        assertFalse(convertedCapital.hasChunk(-1, 0));

        // Erasing remains unrestricted across parent boundaries.
        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.PROVINCE, 0,
                List.of(AdminDivision.chunkKey(-1, 0)), true));
        assertEquals(0, network.division(farWest.id()).chunkCount());
    }

    @Test
    void poiAddressUpdatesAutomaticallyWhenChunkAssignedToDistrictAndWhenOverrideCleared() {
        RoadNetwork network = new RoadNetwork();
        int poiX = 36;
        int poiZ = -20; // chunk (2, -2)

        ResolvedPlaceAddress before = ResolvedPlaceAddress.resolve(
                network, poiX, poiZ, 16.0, PlaceAddressRecord.EMPTY, null);
        assertEquals("", before.district());
        assertEquals("", before.city());
        assertEquals("", before.province());
        assertEquals("", before.region());

        List<Long> area = List.of(AdminDivision.chunkKey(2, -2));
        AdminDivision east = AdminDivision.ofChunks(1, AdminDivision.Level.REGION, "East", 0, area);
        AdminDivision north = AdminDivision.ofChunks(2, AdminDivision.Level.PROVINCE, "North", east.id(), area);
        AdminDivision capital = AdminDivision.ofChunks(3, AdminDivision.Level.CITY, "Capital", north.id(), area);
        AdminDivision harbor = AdminDivision.ofChunks(4, AdminDivision.Level.DISTRICT, "Harbor", capital.id(), List.of());
        network.putDivision(east);
        network.putDivision(north);
        network.putDivision(capital);
        network.putDivision(harbor);

        assertTrue(AdminDivisionEditor.applyChunks(network, AdminDivision.Level.DISTRICT, harbor.id(), area, false));

        ResolvedPlaceAddress afterAssign = ResolvedPlaceAddress.resolve(
                network, poiX, poiZ, 16.0, PlaceAddressRecord.EMPTY, null);
        assertEquals("Harbor", afterAssign.district());
        assertEquals("Capital", afterAssign.city());
        assertEquals("North", afterAssign.province());
        assertEquals("East", afterAssign.region());

        PlaceAddressRecord staleOverride = PlaceAddressRecord.of("12", "", "Old", "", "", "");
        ResolvedPlaceAddress withOverride = ResolvedPlaceAddress.resolve(
                network, poiX, poiZ, 16.0, staleOverride, null);
        assertEquals("12", withOverride.streetNumber());
        assertEquals("Old", withOverride.district());

        PlaceAddressRecord clearedAuto = PlaceAddressRecord.of("12", "", "", "", "", "");
        ResolvedPlaceAddress afterReset = ResolvedPlaceAddress.resolve(
                network, poiX, poiZ, 16.0, clearedAuto, null);
        assertEquals("12", afterReset.streetNumber());
        assertEquals("Harbor", afterReset.district());
        assertEquals("Capital", afterReset.city());
        assertEquals("North", afterReset.province());
        assertEquals("East", afterReset.region());
    }

    @Test
    void parentCandidateSearchFiltersByLevelNameAncestorAndPinyin() {
        RoadNetwork network = new RoadNetwork();
        AdminDivision east = AdminDivision.ofChunks(1, AdminDivision.Level.REGION, "East", 0, List.of());
        AdminDivision west = AdminDivision.ofChunks(2, AdminDivision.Level.REGION, "West", 0, List.of());
        AdminDivision north = AdminDivision.ofChunks(3, AdminDivision.Level.PROVINCE, "North", east.id(), List.of());
        AdminDivision southCn = AdminDivision.ofChunks(4, AdminDivision.Level.PROVINCE, "南省", west.id(), List.of());
        AdminDivision capital = AdminDivision.ofChunks(5, AdminDivision.Level.CITY, "Capital", north.id(), List.of());
        AdminDivision harbor = AdminDivision.ofChunks(6, AdminDivision.Level.CITY, "Harbor", southCn.id(), List.of());
        AdminDivision central = AdminDivision.ofChunks(7, AdminDivision.Level.DISTRICT, "Central", capital.id(), List.of());
        network.putDivision(east);
        network.putDivision(west);
        network.putDivision(north);
        network.putDivision(southCn);
        network.putDivision(capital);
        network.putDivision(harbor);
        network.putDivision(central);

        // Blank query for DISTRICT excludes districts and orders CITY -> PROVINCE -> REGION.
        List<AdminDivision> allForDistrict = AdminDivisionEditor.filterParentCandidates(
                network, central.id(), AdminDivision.Level.DISTRICT, "",
                lvl -> lvl.id(), null);
        assertEquals(6, allForDistrict.size());
        assertFalse(allForDistrict.contains(central));
        assertEquals(AdminDivision.Level.CITY, allForDistrict.get(0).level());
        assertEquals(AdminDivision.Level.CITY, allForDistrict.get(1).level());
        assertEquals(AdminDivision.Level.PROVINCE, allForDistrict.get(2).level());
        assertEquals(AdminDivision.Level.REGION, allForDistrict.get(4).level());

        // Name prefix match.
        List<AdminDivision> capMatch = AdminDivisionEditor.filterParentCandidates(
                network, central.id(), AdminDivision.Level.DISTRICT, "cap",
                lvl -> lvl.id(), null);
        assertEquals(List.of(capital), capMatch);

        // Multi-token query spanning ancestor ("east") + candidate ("cap").
        List<AdminDivision> ancestorMatch = AdminDivisionEditor.filterParentCandidates(
                network, central.id(), AdminDivision.Level.DISTRICT, "east cap",
                lvl -> lvl.id(), null);
        assertEquals(List.of(capital), ancestorMatch);

        // Pinyin transliteration matches both 南省 (direct match ranked first) and Harbor (ancestor).
        List<AdminDivision> pinyinMatch = AdminDivisionEditor.filterParentCandidates(
                network, central.id(), AdminDivision.Level.DISTRICT, "nansheng",
                lvl -> lvl.id(), s -> "南省".equals(s) ? "nan sheng" : s);
        assertEquals(List.of(southCn, harbor), pinyinMatch);

        // Region has no higher level.
        assertTrue(AdminDivisionEditor.filterParentCandidates(
                network, east.id(), AdminDivision.Level.REGION, "",
                lvl -> lvl.id(), null).isEmpty());
    }
}
