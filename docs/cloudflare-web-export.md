# Cloudflare Website HTTPS Export Guide / Cloudflare 网站 HTTPS 导出指南

> **Shareable API Page / 可直接分享或托管的 API 文档页:** Open [docs/web-export-api.html](web-export-api.html) in any browser (zero external dependencies; can also be deployed straight to Cloudflare Pages).

HowToGo includes a dedicated-server-safe **HTTPS Web Exporter** (`[web_export]` in `config/howtogo-common.toml`). Every **2 hours** by default (`interval_minutes = 120`), the Forge 1.20.1 server incrementally renders changed world chunks into `512×512` transparent PNG landscape tiles (1 pixel = 1 block) and packages your server road network JSON, pushing only modified files over **HTTPS** to your website backend (such as a **Cloudflare Worker + Workers KV**).

---

## 1. Server Configuration (`config/howtogo-common.toml`)

Start the server once to generate `[web_export]` in `config/howtogo-common.toml`, then configure:

```toml
[web_export]
  # Enable scheduled HTTPS export (default: false)
  enabled = true

  # Base HTTPS endpoint on your Cloudflare Worker / domain (trailing slash optional)
  endpoint_url = "https://map.example.com/api/howtogo"

  # Set false in production; only allow plain http:// for local testing
  allow_insecure_http = false

  # Shared secret sent as: Authorization: Bearer <auth_token>
  auth_token = "replace-with-a-long-random-secret"

  # Incremental export interval in minutes (120 = every 2 hours)
  interval_minutes = 120

  # Delay after server startup before the first run (seconds)
  startup_delay_seconds = 60

  # Dimensions to export ([] = all loaded dimensions, e.g. overworld, beneath:the_beneath, ad_astra:*)
  dimensions = []

  # Render and upload 512x512 landscape PNG tiles from .mca region files
  export_landscape = true

  # Upload RoadMapSnapshot JSON from config/howtogo/server/
  export_roads = true

  # Optional region radius limit around (0,0), e.g. 16 = [-8192..8703]; 0 = unlimited
  max_tile_radius_regions = 0

  # Partial-map bounding box filter (clips landscape pixels + filters roads/POIs)
  bounds_enabled = false
  bounds_min_x = -2048
  bounds_max_x = 2048
  bounds_min_z = -2048
  bounds_max_z = 2048

  # Partial-map road-proximity filter (only export tiles touching/near drawn roads)
  only_regions_near_roads = false
  road_tile_padding_regions = 1

  # Per-request HTTP timeout (seconds)
  request_timeout_seconds = 30

  # Minimum OP level for /htgexport
  command_permission_level = 2
```

### Server Commands (`/htgexport`)
- `/htgexport` or `/htgexport status` — Show configuration, endpoint URL (token is never printed), interval, and last export statistics.
- `/htgexport now` — Run an incremental export immediately (only modified `.mca` regions and changed road JSONs are uploaded).
- `/htgexport full` — Ignore cached hashes (`config/howtogo/server/web_export_state.json`) and re-upload all landscape tiles and roads.

---

## 2. HTTPS Push Protocol (`v1`)

All requests use `PUT` with TLS (`https://`) and these headers:
- `Authorization: Bearer <auth_token>` *(when `auth_token` is non-blank)*
- `X-HowToGo-Protocol: 1`
- `X-HowToGo-Sha256: <lowercase hex SHA-256 of body>`
- `User-Agent: HowToGo-Forge-1.20.1`

### Upload Sequence
1. **Landscape Tiles** (`image/png`, `512×512` RGBA, 1 px = 1 block):
   ```http
   PUT {endpoint_url}/v1/dimensions/{dimSlug}/tiles/{rx}/{rz}.png
   ```
   - `dimSlug`: sanitized dimension ID, e.g. `minecraft_overworld`, `minecraft_the_nether`, `minecraft_the_end`.
   - `rx`, `rz`: Minecraft Anvil region coordinates. Pixel `(px, pz)` (`0..511`) inside tile `(rx, rz)` corresponds to world block `(rx * 512 + px, rz * 512 + pz)`.
   - Ungenerated chunks within a region are transparent (`alpha = 0`).
   - Nether-like ceiling dimensions (`hasCeiling = true`) automatically scan beneath the `y = 127` bedrock roof.
   - Recognizes both `minecraft:water` and modded/TerraFirmaCraft water fluids (`tfc:fluid/salt_water`, `spring_water`, `river_water`) with bathymetric shading.

2. **Road Network** (`application/json; charset=utf-8`):
   ```http
   PUT {endpoint_url}/v1/dimensions/{dimSlug}/roads.json
   ```
   - Standard `RoadMapSnapshot` v3 JSON (`nodes`, `segments`, `places`, `classes`, `bounds`, `stats`).

3. **Manifest** (`application/json; charset=utf-8`) — **always uploaded last**:
   ```http
   PUT {endpoint_url}/v1/manifest.json
   ```
   ```json
   {
     "protocolVersion": 1,
     "exportedAtMs": 1764244800000,
     "exportedAtIso": "2025-11-27T12:00:00Z",
     "worldName": "world",
     "tileSize": 512,
     "blocksPerPixel": 1,
     "dimensions": [
       {
         "id": "minecraft:overworld",
         "slug": "minecraft_overworld",
         "landscape": {
           "tilePattern": "dimensions/minecraft_overworld/tiles/{rx}/{rz}.png",
           "tileCount": 1,
           "minRx": -1,
           "maxRx": 0,
           "minRz": -1,
           "maxRz": 0,
           "tiles": [
             { "rx": 0, "rz": 0, "sha256": "...", "bytes": 48210 }
           ]
         },
         "roads": {
           "path": "dimensions/minecraft_overworld/roads.json",
           "sha256": "...",
           "bytes": 12480,
           "nodes": 42,
           "segments": 51
         }
       }
     ]
   }
   ```

---

## 3. Ready-to-Use Cloudflare Worker + Workers KV Example

> **Workers KV Notes**: KV supports values up to `25 MiB` (each `512×512` tile PNG is typically `15–120 KB`) and keys up to `512` bytes. Because HowToGo skips unchanged `.mca` regions using `web_export_state.json`, regular 2-hour syncs only write modified regions + `manifest.json`.

### Create KV Namespace & `wrangler.toml`
```bash
npx wrangler kv namespace create HOWTOGO_KV
npx wrangler secret put HOWTOGO_TOKEN
```

```toml
name = "howtogo-map-sync"
main = "worker.js"
compatibility_date = "2025-01-01"

[[kv_namespaces]]
binding = "HOWTOGO_KV"
id = "REPLACE_WITH_YOUR_KV_NAMESPACE_ID"
```

### `worker.js`
```js
const INGEST_PREFIX = "/api/howtogo/v1/";
const PUBLIC_PREFIX = "/map/";

// Matches manifest.json, dimensions/<slug>/roads.json, dimensions/<slug>/tiles/<rx>/<rz>.png
const VALID_KEY_RE =
  /^(manifest\.json|dimensions\/[A-Za-z0-9._-]+\/(roads\.json|tiles\/-?\d+\/-?\d+\.png))$/;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    // 1) Ingest endpoint for the Minecraft Forge server (PUT only)
    if (url.pathname.startsWith(INGEST_PREFIX)) {
      if (request.method !== "PUT") {
        return json({ error: "Method Not Allowed" }, 405);
      }
      if (!authorized(request.headers.get("Authorization"), env.HOWTOGO_TOKEN)) {
        return json({ error: "Unauthorized" }, 401);
      }
      const key = url.pathname.slice(INGEST_PREFIX.length);
      if (!VALID_KEY_RE.test(key)) {
        return json({ error: "Invalid object key" }, 400);
      }

      const body = await request.arrayBuffer();
      const contentType =
        request.headers.get("Content-Type") ||
        (key.endsWith(".png") ? "image/png" : "application/json; charset=utf-8");
      const sha256 = request.headers.get("X-HowToGo-Sha256") || "";

      await env.HOWTOGO_KV.put(key, body, {
        metadata: {
          contentType,
          sha256,
          updatedAt: Date.now(),
        },
      });

      return json({ ok: true, key, sha256, bytes: body.byteLength }, 200);
    }

    // 2) Public read endpoint for your website frontend (GET/HEAD)
    if (url.pathname.startsWith(PUBLIC_PREFIX)) {
      if (request.method !== "GET" && request.method !== "HEAD") {
        return json({ error: "Method Not Allowed" }, 405);
      }
      const key = url.pathname.slice(PUBLIC_PREFIX.length) || "manifest.json";
      if (!VALID_KEY_RE.test(key)) {
        return new Response("Not Found", { status: 404, headers: corsHeaders() });
      }

      const { value, metadata } = await env.HOWTOGO_KV.getWithMetadata(key, "arrayBuffer");
      if (value === null) {
        return new Response("Not Found", { status: 404, headers: corsHeaders() });
      }

      const contentType =
        metadata?.contentType ||
        (key.endsWith(".png") ? "image/png" : "application/json; charset=utf-8");
      const cacheControl = key.endsWith(".png")
        ? (url.searchParams.has("v") ? "public, max-age=86400, immutable" : "public, max-age=7200")
        : "public, max-age=120";

      const headers = new Headers(corsHeaders());
      headers.set("Content-Type", contentType);
      headers.set("Cache-Control", cacheControl);

      if (metadata?.sha256) {
        const etag = `"${metadata.sha256}"`;
        headers.set("ETag", etag);
        if (request.headers.get("If-None-Match") === etag) {
          return new Response(null, { status: 304, headers });
        }
      }

      return new Response(request.method === "HEAD" ? null : value, {
        status: 200,
        headers,
      });
    }

    return new Response("Not Found", { status: 404 });
  },
};

function authorized(headerValue, expectedToken) {
  if (!expectedToken || !headerValue || !headerValue.startsWith("Bearer ")) {
    return false;
  }
  const actual = headerValue.slice("Bearer ".length);
  if (actual.length !== expectedToken.length) return false;
  let diff = 0;
  for (let i = 0; i < actual.length; i++) {
    diff |= actual.charCodeAt(i) ^ expectedToken.charCodeAt(i);
  }
  return diff === 0;
}

function corsHeaders() {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, If-None-Match",
  };
}

function json(data, status) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...corsHeaders() },
  });
}
```

---

## 4. Rendering Terrain + Roads on Your Website

Each tile image maps cleanly to world block coordinates (`1 pixel = 1 block`, `tileSize = 512`):

```js
async function loadDimensionMap(baseMapUrl, dimSlug) {
  const manifest = await fetch(`${baseMapUrl}/manifest.json`).then(r => r.json());
  const dim = manifest.dimensions.find(d => d.slug === dimSlug);
  const roads = dim?.roads
    ? await fetch(`${baseMapUrl}/${dim.roads.path}`).then(r => r.json())
    : null;
  return { manifest, dim, roads };
}

function drawWorldScene(ctx, view, tileImages, dim, roads, baseMapUrl) {
  // view: { centerX, centerZ, pixelsPerBlock, width, height }
  const toScreenX = (wx) => view.width / 2 + (wx - view.centerX) * view.pixelsPerBlock;
  const toScreenY = (wz) => view.height / 2 + (wz - view.centerZ) * view.pixelsPerBlock;

  // 1) Draw visible 512x512 landscape tiles
  ctx.imageSmoothingEnabled = view.pixelsPerBlock < 1;
  for (const tile of dim.landscape.tiles) {
    const wx0 = tile.rx * 512;
    const wz0 = tile.rz * 512;
    const sx = toScreenX(wx0);
    const sy = toScreenY(wz0);
    const sw = 512 * view.pixelsPerBlock;
    if (sx + sw < 0 || sy + sw < 0 || sx > view.width || sy > view.height) continue;

    const key = `${tile.rx},${tile.rz}`;
    let img = tileImages.get(key);
    if (!img) {
      img = new Image();
      img.crossOrigin = "anonymous";
      img.src = `${baseMapUrl}/dimensions/${dim.slug}/tiles/${tile.rx}/${tile.rz}.png?v=${tile.sha256.slice(0, 8)}`;
      tileImages.set(key, img);
    }
    if (img.complete && img.naturalWidth > 0) {
      ctx.drawImage(img, sx, sy, sw, sw);
    }
  }

  // 2) Overlay HowToGo roads and places from roads.json
  if (!roads) return;
  const classColors = Object.fromEntries(roads.classes.map(c => [c.id, c.color]));
  ctx.lineCap = "round";
  ctx.lineJoin = "round";
  for (const seg of roads.segments) {
    const pts = seg.curve && seg.curve.length >= 2 ? seg.curve : seg.points;
    if (!pts || pts.length < 2) continue;
    ctx.strokeStyle = classColors[seg.roadClass] || "#3FD07A";
    ctx.lineWidth = Math.max(2, view.pixelsPerBlock * 3);
    ctx.beginPath();
    ctx.moveTo(toScreenX(pts[0][0]), toScreenY(pts[0][1]));
    for (let i = 1; i < pts.length; i++) {
      ctx.lineTo(toScreenX(pts[i][0]), toScreenY(pts[i][1]));
    }
    ctx.stroke();
  }
}
```
