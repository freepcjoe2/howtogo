package bili.dongsz.howtogo.place;

import java.util.Objects;

/**
 * Per-POI optional real-life address fields: street number plus optional manual overrides for
 * street, district, city, province, and region. Blank strings mean "inherit automatically".
 */
public final class PlaceAddressRecord {

    public static final int MAX_NUMBER_LENGTH = 16;
    public static final int MAX_FIELD_LENGTH = 32;

    public static final PlaceAddressRecord EMPTY =
            new PlaceAddressRecord("", "", "", "", "", "");

    private final String streetNumber;
    private final String street;
    private final String district;
    private final String city;
    private final String province;
    private final String region;

    public PlaceAddressRecord(String streetNumber, String street, String district,
                              String city, String province, String region) {
        this.streetNumber = streetNumber == null ? "" : streetNumber;
        this.street = street == null ? "" : street;
        this.district = district == null ? "" : district;
        this.city = city == null ? "" : city;
        this.province = province == null ? "" : province;
        this.region = region == null ? "" : region;
    }

    public static PlaceAddressRecord of(String streetNumber, String street, String district,
                                          String city, String province, String region) {
        return new PlaceAddressRecord(streetNumber, street, district, city, province, region)
                .normalize();
    }

    public String streetNumber() {
        return streetNumber;
    }

    public String street() {
        return street;
    }

    public String district() {
        return district;
    }

    public String city() {
        return city;
    }

    public String province() {
        return province;
    }

    public String region() {
        return region;
    }

    public boolean isEmpty() {
        return streetNumber.isBlank()
                && street.isBlank()
                && district.isBlank()
                && city.isBlank()
                && province.isBlank()
                && region.isBlank();
    }

    public PlaceAddressRecord normalize() {
        String num = PlaceDetails.truncate(streetNumber.strip(), MAX_NUMBER_LENGTH);
        String st = PlaceDetails.truncate(street.strip(), MAX_FIELD_LENGTH);
        String dist = PlaceDetails.truncate(district.strip(), MAX_FIELD_LENGTH);
        String cty = PlaceDetails.truncate(city.strip(), MAX_FIELD_LENGTH);
        String prov = PlaceDetails.truncate(province.strip(), MAX_FIELD_LENGTH);
        String reg = PlaceDetails.truncate(region.strip(), MAX_FIELD_LENGTH);
        if (num.isEmpty() && st.isEmpty() && dist.isEmpty()
                && cty.isEmpty() && prov.isEmpty() && reg.isEmpty()) {
            return EMPTY;
        }
        return new PlaceAddressRecord(num, st, dist, cty, prov, reg);
    }

    /**
     * Combines this override with a fallback record, taking each non-blank field from {@code this}.
     */
    public PlaceAddressRecord mergeOver(PlaceAddressRecord fallback) {
        if (fallback == null || fallback.isEmpty()) {
            return this;
        }
        if (this.isEmpty()) {
            return fallback;
        }
        return new PlaceAddressRecord(
                pick(streetNumber, fallback.streetNumber),
                pick(street, fallback.street),
                pick(district, fallback.district),
                pick(city, fallback.city),
                pick(province, fallback.province),
                pick(region, fallback.region));
    }

    private static String pick(String primary, String secondary) {
        return primary != null && !primary.isBlank() ? primary : (secondary == null ? "" : secondary);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof PlaceAddressRecord that)) {
            return false;
        }
        return Objects.equals(streetNumber, that.streetNumber)
                && Objects.equals(street, that.street)
                && Objects.equals(district, that.district)
                && Objects.equals(city, that.city)
                && Objects.equals(province, that.province)
                && Objects.equals(region, that.region);
    }

    @Override
    public int hashCode() {
        return Objects.hash(streetNumber, street, district, city, province, region);
    }

    @Override
    public String toString() {
        return "PlaceAddressRecord[no=" + streetNumber + ", street=" + street
                + ", district=" + district + ", city=" + city
                + ", province=" + province + ", region=" + region + "]";
    }
}
