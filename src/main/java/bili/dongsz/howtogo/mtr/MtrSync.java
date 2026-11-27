package bili.dongsz.howtogo.mtr;

// The same door on a node where the MTR sync is not implemented: every method is a no-op, so the
// rest of the mod compiles and behaves exactly as it did before this feature existed.
public final class MtrSync {

    private MtrSync() {
    }

    public static void onClientInit() {
    }

    public static void onServerInit() {
    }

    public static void sendHello() {
    }
}
