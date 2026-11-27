package bili.dongsz.howtogo.client;

import bili.dongsz.howtogo.road.RoadSegment;

/**
 * The machine-read rails a view draws (Create / Steam 'n' Rails tracks).
 */
public final class RailLayers {

    private RailLayers() {
    }

    /** Every segment of the rail track layer. */
    public static Iterable<RoadSegment> all() {
        return RailTrackStore.segments();
    }

    /** Whether the rail track layer has anything, for callers that only skip the pass. */
    public static boolean isEmpty() {
        return RailTrackStore.segments().isEmpty();
    }
}
