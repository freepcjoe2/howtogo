package bili.dongsz.howtogo.export;

import bili.dongsz.howtogo.HowToGo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Persistent incremental-sync cache saved at config/howtogo/server/web_export_state.json so the
 * 2-hour exporter only re-renders and re-uploads region tiles and road files that changed.
 */
public final class WebExportState {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String endpointUrl = "";
    public String boundsSignature = "";
    public long lastExportEpochMs;
    public Map<String, DimensionState> dimensions = new LinkedHashMap<>();

    public static final class DimensionState {
        public String roadsSha256;
        public Map<String, TileState> tiles = new LinkedHashMap<>();
    }

    public static final class TileState {
        public long mcaLastModified;
        public long mcaSize;
        public String pngSha256;
        public int pngBytes;

        public TileState() {
        }

        public TileState(long mcaLastModified, long mcaSize, String pngSha256, int pngBytes) {
            this.mcaLastModified = mcaLastModified;
            this.mcaSize = mcaSize;
            this.pngSha256 = pngSha256;
            this.pngBytes = pngBytes;
        }
    }

    public static String tileKey(int rx, int rz) {
        return rx + "," + rz;
    }

    public DimensionState dimension(String dimId) {
        if (dimensions == null) {
            dimensions = new LinkedHashMap<>();
        }
        DimensionState state = dimensions.computeIfAbsent(dimId, k -> new DimensionState());
        if (state.tiles == null) {
            state.tiles = new LinkedHashMap<>();
        }
        return state;
    }

    /**
     * Loads cached export state from disk. If the normalized endpoint URL has changed since the
     * previous run, returns a fresh state so all tiles and roads are uploaded to the new target.
     */
    public static WebExportState load(Path file, String normalizedEndpointUrl) {
        return load(file, normalizedEndpointUrl, "");
    }

    /**
     * Loads cached export state from disk. If the normalized endpoint URL or configured bounds
     * signature has changed since the previous run, returns a fresh state so all affected tiles
     * and roads are re-rendered and uploaded.
     */
    public static WebExportState load(Path file, String normalizedEndpointUrl, String boundsSignature) {
        String normBounds = boundsSignature == null ? "" : boundsSignature;
        WebExportState empty = fresh(normalizedEndpointUrl, normBounds);
        if (file == null || !Files.isRegularFile(file)) {
            return empty;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            WebExportState loaded = GSON.fromJson(reader, WebExportState.class);
            if (loaded == null) {
                return empty;
            }
            String loadedBounds = loaded.boundsSignature == null ? "" : loaded.boundsSignature;
            if (!Objects.equals(loaded.endpointUrl, normalizedEndpointUrl)
                    || !Objects.equals(loadedBounds, normBounds)) {
                HowToGo.LOGGER.info("[HowToGo] web-export | endpoint or area filter changed; resetting incremental state");
                return empty;
            }
            if (loaded.dimensions == null) {
                loaded.dimensions = new LinkedHashMap<>();
            }
            return loaded;
        } catch (IOException | RuntimeException e) {
            HowToGo.LOGGER.warn("[HowToGo] web-export | could not read {}: {}", file, e.toString());
            return empty;
        }
    }

    public static WebExportState fresh(String normalizedEndpointUrl) {
        return fresh(normalizedEndpointUrl, "");
    }

    public static WebExportState fresh(String normalizedEndpointUrl, String boundsSignature) {
        WebExportState state = new WebExportState();
        state.endpointUrl = normalizedEndpointUrl == null ? "" : normalizedEndpointUrl;
        state.boundsSignature = boundsSignature == null ? "" : boundsSignature;
        return state;
    }

    public void save(Path file) {
        if (file == null) {
            return;
        }
        Path part = file.resolveSibling(file.getFileName() + ".part");
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            try (Writer writer = Files.newBufferedWriter(part, StandardCharsets.UTF_8)) {
                GSON.toJson(this, writer);
            }
            try {
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            HowToGo.LOGGER.warn("[HowToGo] web-export | could not save {}: {}", file, e.toString());
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
            }
        }
    }
}
