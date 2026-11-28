package bili.dongsz.howtogo.place;

import bili.dongsz.howtogo.road.RoadNetwork;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fully resolved real-life address for a POI at (x, z), combining:
 * 1) per-POI overrides (and street number),
 * 2) nearest named road from {@link PlaceAddress}, and
 * 3) hierarchical {@link AdminDivision} point-in-polygon lookup + parent-chain inheritance.
 */
public record ResolvedPlaceAddress(
        String streetNumber,
        String street,
        String district,
        String city,
        String province,
        String region,
        PlaceAddress.Address nearestRoad) {

    public static final ResolvedPlaceAddress EMPTY =
            new ResolvedPlaceAddress("", "", "", "", "", "", PlaceAddress.Address.NONE);

    public ResolvedPlaceAddress {
        streetNumber = clean(streetNumber);
        street = clean(street);
        district = clean(district);
        city = clean(city);
        province = clean(province);
        region = clean(region);
        nearestRoad = nearestRoad == null ? PlaceAddress.Address.NONE : nearestRoad;
    }

    public static ResolvedPlaceAddress resolve(RoadNetwork network, int x, int z, double roadRadius,
                                               PlaceAddressRecord primaryOverride,
                                               PlaceAddressRecord secondaryOverride) {
        PlaceAddressRecord merged = (primaryOverride == null ? PlaceAddressRecord.EMPTY : primaryOverride)
                .mergeOver(secondaryOverride);
        PlaceAddress.Address road = PlaceAddress.nearest(network, x, z, roadRadius);

        String autoDistrict = "";
        String autoCity = "";
        String autoProvince = "";
        String autoRegion = "";

        if (network != null && network.divisionCount() > 0) {
            Map<Integer, AdminDivision> byId = new HashMap<>();
            Map<AdminDivision.Level, AdminDivision> containing = new HashMap<>();
            for (AdminDivision division : network.divisions()) {
                if (division == null) {
                    continue;
                }
                byId.put(division.id(), division);
                if (division.contains(x, z)) {
                    AdminDivision existing = containing.get(division.level());
                    if (existing == null || betterMatch(division, existing)) {
                        containing.put(division.level(), division);
                    }
                }
            }

            // Walk parent chain from the most specific containing division first so a child zone
            // inherits its ancestor city/province/region automatically.
            AdminDivision.Level[] specificFirst = {
                    AdminDivision.Level.DISTRICT,
                    AdminDivision.Level.CITY,
                    AdminDivision.Level.PROVINCE,
                    AdminDivision.Level.REGION
            };
            String[] resolvedLevels = new String[]{"", "", "", ""};
            for (AdminDivision.Level level : specificFirst) {
                AdminDivision seed = containing.get(level);
                if (seed == null) {
                    continue;
                }
                Set<Integer> visited = new HashSet<>();
                AdminDivision cursor = seed;
                while (cursor != null && visited.add(cursor.id()) && visited.size() <= 8) {
                    int idx = cursor.level().rank();
                    if (resolvedLevels[idx].isEmpty() && !cursor.name().isEmpty()) {
                        resolvedLevels[idx] = cursor.name();
                    }
                    cursor = cursor.hasParent() ? byId.get(cursor.parentId()) : null;
                }
            }
            autoRegion = resolvedLevels[AdminDivision.Level.REGION.rank()];
            autoProvince = resolvedLevels[AdminDivision.Level.PROVINCE.rank()];
            autoCity = resolvedLevels[AdminDivision.Level.CITY.rank()];
            autoDistrict = resolvedLevels[AdminDivision.Level.DISTRICT.rank()];
        }

        String finalNumber = clean(merged.streetNumber());
        String finalStreet = !merged.street().isBlank()
                ? clean(merged.street())
                : (road.onRoad() ? road.roadName() : "");
        String finalDistrict = !merged.district().isBlank() ? clean(merged.district()) : autoDistrict;
        String finalCity = !merged.city().isBlank() ? clean(merged.city()) : autoCity;
        String finalProvince = !merged.province().isBlank() ? clean(merged.province()) : autoProvince;
        String finalRegion = !merged.region().isBlank() ? clean(merged.region()) : autoRegion;

        return new ResolvedPlaceAddress(
                finalNumber, finalStreet, finalDistrict, finalCity, finalProvince, finalRegion, road);
    }

    private static boolean betterMatch(AdminDivision candidate, AdminDivision current) {
        double candArea = candidate.area();
        double currArea = current.area();
        if (candArea != currArea) {
            return candArea < currArea;
        }
        return candidate.id() < current.id();
    }

    public boolean hasStructuredFields() {
        return !streetNumber.isEmpty()
                || !street.isEmpty()
                || !district.isEmpty()
                || !city.isEmpty()
                || !province.isEmpty()
                || !region.isEmpty();
    }

    /** Formats the street + street number segment for Western display ("128 Main St"). */
    public String westernStreetLine() {
        if (!streetNumber.isEmpty() && !street.isEmpty()) {
            return streetNumber + " " + street;
        }
        if (!street.isEmpty()) {
            return street;
        }
        return streetNumber;
    }

    /** Formats this address using the requested style (or locale default when AUTO). */
    public String format(AddressFormatMode mode, boolean preferEasternByLocale) {
        if (!hasStructuredFields()) {
            return "";
        }
        AddressFormatMode effective = (mode == null || mode == AddressFormatMode.AUTO)
                ? (preferEasternByLocale ? AddressFormatMode.EASTERN_HIERARCHY : AddressFormatMode.WESTERN_COMMA)
                : mode;

        if (effective == AddressFormatMode.EASTERN_HIERARCHY) {
            List<String> parts = new ArrayList<>(6);
            addIfPresent(parts, region);
            addIfPresent(parts, province);
            addIfPresent(parts, city);
            addIfPresent(parts, district);
            addIfPresent(parts, street);
            if (!streetNumber.isEmpty()) {
                parts.add(formatEasternNumber(streetNumber, preferEasternByLocale));
            }
            String separator = preferEasternByLocale ? " " : " · ";
            return String.join(separator, parts);
        }

        List<String> parts = new ArrayList<>(5);
        addIfPresent(parts, westernStreetLine());
        addIfPresent(parts, district);
        addIfPresent(parts, city);
        addIfPresent(parts, province);
        addIfPresent(parts, region);
        return String.join(", ", parts);
    }

    private static String formatEasternNumber(String num, boolean cjk) {
        if (!cjk) {
            return "#" + num;
        }
        if (num.endsWith("号") || num.endsWith("號") || num.startsWith("#")) {
            return num;
        }
        return num + "号";
    }

    private static void addIfPresent(List<String> out, String value) {
        if (value != null && !value.isEmpty()) {
            out.add(value);
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }
}
