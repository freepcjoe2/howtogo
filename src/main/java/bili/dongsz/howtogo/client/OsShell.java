package bili.dongsz.howtogo.client;

import java.nio.file.Path;

/**
 * Hands a path or a URL to the operating system. Failures are the caller's to report.
 */
public final class OsShell {

    private OsShell() {
    }

    /** Opens a folder in the platform's file manager. The caller creates the directory first. */
    public static void openFolder(Path folder) {
        // 1.20.4 and 1.20.6 have no openPath, so the directory goes through openFile(File).
        net.minecraft.Util.getPlatform().openFile(folder.toFile());
    }

    /** Opens a URL in the player's default browser. */
    public static void openUrl(String url) {
        net.minecraft.Util.getPlatform().openUri(url);
    }
}
