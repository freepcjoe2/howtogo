package bili.dongsz.howtogo.place;

/**
 * How the destination search box interprets multi-part address queries.
 * Configurable in the in-game GUI (Destination Picker search chip & Settings).
 */
public enum AddressQueryMode {

    /** Supports free-text tokens, comma queries, hierarchy queries, and field prefixes (city:, district:, etc.). */
    FLEXIBLE("flexible"),

    /** Comma-separated small-to-large address matching (e.g. "128 Main St, Central, Capital"). */
    COMMA("comma"),

    /** Large-to-small hierarchy matching (e.g. "East > North > Capital > Central > Main St"). */
    HIERARCHY("hierarchy");

    private final String id;

    AddressQueryMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public AddressQueryMode next() {
        AddressQueryMode[] values = values();
        return values[(ordinal() + 1) % values.length];
    }

    public static AddressQueryMode byId(String id) {
        if (id == null) {
            return null;
        }
        for (AddressQueryMode mode : values()) {
            if (mode.id.equalsIgnoreCase(id) || mode.name().equalsIgnoreCase(id)) {
                return mode;
            }
        }
        return null;
    }

    public static AddressQueryMode defaultMode() {
        return FLEXIBLE;
    }
}
