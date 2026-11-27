package bili.dongsz.howtogo.export;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * HTTPS uploader targeting external static/object-backed websites (e.g. Cloudflare Worker + D1).
 * Uses Java 17's HttpClient with retries on transient 429/5xx/network errors and strict HTTPS
 * validation unless allowInsecureHttp is explicitly enabled for local testing.
 */
public final class WebExportUploader {

    private static final String USER_AGENT = "HowToGo-Forge-1.20.1";
    private static final String PROTOCOL_VERSION = "1";
    private static final int MAX_ATTEMPTS = 3;
    private static final long[] RETRY_BACKOFF_MS = new long[]{1000L, 3000L};

    private final HttpClient client;
    private final String baseUrl;
    private final String authToken;
    private final Duration requestTimeout;

    public WebExportUploader(String endpointUrl, String authToken, boolean allowInsecureHttp, int timeoutSeconds) {
        this.baseUrl = normalizeAndValidateEndpoint(endpointUrl, allowInsecureHttp);
        this.authToken = authToken == null ? "" : authToken.trim();
        int timeout = Math.max(5, timeoutSeconds);
        this.requestTimeout = Duration.ofSeconds(timeout);
        this.client = HttpClient.newBuilder()
                .connectTimeout(this.requestTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public String baseUrl() {
        return baseUrl;
    }

    public static String normalizeAndValidateEndpoint(String endpointUrl, boolean allowInsecureHttp) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            throw new IllegalArgumentException("web_export.endpoint_url is empty");
        }
        String trimmed = endpointUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri = URI.create(trimmed);
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("web_export.endpoint_url must include a URL scheme (https://)");
        }
        boolean isHttps = "https".equalsIgnoreCase(scheme);
        boolean isHttp = "http".equalsIgnoreCase(scheme);
        if (!isHttps && !(allowInsecureHttp && isHttp)) {
            throw new IllegalArgumentException(
                    "web_export.endpoint_url must use https:// (set allow_insecure_http = true only for local testing)");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("web_export.endpoint_url has no host");
        }
        return trimmed;
    }

    public void putTile(String dimSlug, int rx, int rz, byte[] png, String sha256)
            throws IOException, InterruptedException {
        String url = baseUrl + "/v1/dimensions/" + dimSlug + "/tiles/" + rx + "/" + rz + ".png";
        putWithRetry(url, "image/png", png, sha256);
    }

    public void putRoads(String dimSlug, byte[] jsonUtf8, String sha256)
            throws IOException, InterruptedException {
        String url = baseUrl + "/v1/dimensions/" + dimSlug + "/roads.json";
        putWithRetry(url, "application/json; charset=utf-8", jsonUtf8, sha256);
    }

    public void putManifest(byte[] jsonUtf8, String sha256)
            throws IOException, InterruptedException {
        String url = baseUrl + "/v1/manifest.json";
        putWithRetry(url, "application/json; charset=utf-8", jsonUtf8, sha256);
    }

    private void putWithRetry(String url, String contentType, byte[] body, String sha256)
            throws IOException, InterruptedException {
        IOException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(requestTimeout)
                    .header("Content-Type", contentType)
                    .header("User-Agent", USER_AGENT)
                    .header("X-HowToGo-Protocol", PROTOCOL_VERSION)
                    .header("X-HowToGo-Sha256", sha256 == null ? "" : sha256)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
            if (!authToken.isEmpty()) {
                req.header("Authorization", "Bearer " + authToken);
            }

            try {
                HttpResponse<String> response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return;
                }
                String detail = truncateBody(response.body());
                boolean retryable = status == 429 || status >= 500;
                IOException err = new IOException("PUT " + url + " returned HTTP " + status
                        + (detail.isEmpty() ? "" : ": " + detail));
                if (!retryable) {
                    throw err;
                }
                lastFailure = err;
            } catch (IOException e) {
                lastFailure = e;
            }

            if (attempt < MAX_ATTEMPTS) {
                Thread.sleep(RETRY_BACKOFF_MS[attempt - 1]);
            }
        }
        throw lastFailure != null ? lastFailure : new IOException("PUT " + url + " failed");
    }

    private static String truncateBody(String body) {
        if (body == null) {
            return "";
        }
        String singleLine = body.replace('\r', ' ').replace('\n', ' ').trim();
        return singleLine.length() > 200 ? singleLine.substring(0, 200) + "..." : singleLine;
    }
}
