package bili.dongsz.howtogo.export.tfg;

/**
 * 20-class topographic land-cover enum matching TFG Online's TFGT v1/v2/v3 specification.
 */
public final class TerrainCover {
    public static final byte VOID = 0;
    public static final byte DEEP_WATER = 1;
    public static final byte WATER = 2;
    public static final byte RIVER = 3;
    public static final byte BEACH_SAND = 4;
    public static final byte DESERT = 5;
    public static final byte BADLANDS = 6;
    public static final byte PLAINS = 7;
    public static final byte SAVANNA = 8;
    public static final byte FOREST = 9;
    public static final byte TAIGA = 10;
    public static final byte JUNGLE = 11;
    public static final byte SWAMP = 12;
    public static final byte MOUNTAIN_ROCK = 13;
    public static final byte SNOW_PEAK = 14;
    public static final byte URBAN_BUILT = 15;
    public static final byte FARMLAND_CROPS = 16;
    public static final byte DIRT_SOIL = 17;
    public static final byte LAVA_MAGMA = 18;
    public static final byte ICE_FROZEN = 19;

    private TerrainCover() {}
}
