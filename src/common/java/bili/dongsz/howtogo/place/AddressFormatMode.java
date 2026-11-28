package bili.dongsz.howtogo.place;

/**
 * How a POI's full real-life address is formatted for display.
 */
public enum AddressFormatMode {

    /** Picks Western comma order for Latin locales and Eastern hierarchy order for CJK locales. */
    AUTO("auto"),

    /** Small-to-large comma-separated: "128 Main St, Central District, Capital, North Province, East Region". */
    WESTERN_COMMA("western"),

    /** Large-to-small hierarchy: "East Region North Province Capital Central District Main St 128号". */
    EASTERN_HIERARCHY("eastern");

    private final String id;

    AddressFormatMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static AddressFormatMode byId(String id) {
        if (id == null) {
            return null;
        }
        for (AddressFormatMode mode : values()) {
            if (mode.id.equalsIgnoreCase(id) || mode.name().equalsIgnoreCase(id)) {
                return mode;
            }
        }
        return null;
    }

    public static AddressFormatMode defaultMode() {
        return AUTO;
    }
}
