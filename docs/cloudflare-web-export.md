# Cloudflare Website HTTPS Export Guide / Cloudflare 网站 HTTPS 导出指南

> **Shareable API Page / 可直接分享或托管的 API 文档页:** Open [docs/web-export-api.html](web-export-api.html) in any browser (zero external dependencies; can also be deployed straight to Cloudflare Pages).

HowToGo includes a dedicated-server-safe **HTTPS Web Exporter** (`[web_export]` in `config/howtogo-common.toml`). Every **2 hours** by default (`interval_minutes = 120`), the Forge 1.20.1 server incrementally renders changed world chunks into `512×512` transparent PNG landscape tiles (1 pixel = 1 block) and packages your server road network JSON, pushing only modified files over **HTTPS** to your website backend (such as a **Cloudflare Worker + D1**).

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

  # Include administrative divisions (chunk/polygon zones) and resolved POI addresses in roads.json
  export_divisions = true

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

2. **Road Network & Administrative Divisions** (`application/json; charset=utf-8`):
   ```http
   PUT {endpoint_url}/v1/dimensions/{dimSlug}/roads.json
   ```
   - Standard `RoadMapSnapshot` v3 JSON (`nodes`, `segments`, `places` with optional resolved `address`, `divisions` with chunk pairs `[[cx, cz], ...]` / polygon `points` / `color` / `levelId`, `classes`, `bounds`, `stats`).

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
           "segments": 51,
           "divisions": 6
         }
       }
     ]
   }
   ```

---

## 3. Ready-to-Use Cloudflare Worker + D1 Example

> **Cloudflare D1 Notes**: D1's free tier includes **100,000 row writes/day** and **5,000,000 row reads/day**, making it well suited for full-world initial region uploads as well as incremental 2-hour syncs. Each `512×512` tile PNG is typically `15–120 KB`, well below D1's `2 MB` max row/BLOB limit. Because HowToGo caches hashes in `web_export_state.json`, regular syncs only write modified regions, changed `roads.json`, and `manifest.json`.

### Create D1 Database, `schema.sql`, & `wrangler.toml`

Create `schema.sql`:
```sql
CREATE TABLE IF NOT EXISTS howtogo_objects (
  key TEXT PRIMARY KEY,
  content_type TEXT NOT NULL,
  sha256 TEXT NOT NULL DEFAULT '',
  body BLOB NOT NULL,
  bytes INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
```

Create the D1 database, initialize the table, and configure your secret token:
```bash
npx wrangler d1 create howtogo-map
# Paste the returned database_id into wrangler.toml below, then apply schema.sql:
npx wrangler d1 execute howtogo-map --remote --file=schema.sql
npx wrangler secret put HOWTOGO_TOKEN
```

```toml
name = "howtogo-map-sync"
main = "worker.js"
compatibility_date = "2025-01-01"

[[d1_databases]]
binding = "HOWTOGO_DB"
database_name = "howtogo-map"
database_id = "REPLACE_WITH_YOUR_D1_DATABASE_ID"
```

### `worker.js`
```js
const INGEST_PREFIX = "/api/howtogo/v1/";
const PUBLIC_PREFIX = "/map/";
const MAX_D1_ROW_BYTES = 1_900_000; // Leave headroom under D1's 2,000,000-byte row/BLOB limit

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
      if (body.byteLength > MAX_D1_ROW_BYTES) {
        return json({ error: "Payload Too Large for D1 (max ~2 MB per row)" }, 413);
      }
      const contentType =
        request.headers.get("Content-Type") ||
        (key.endsWith(".png") ? "image/png" : "application/json; charset=utf-8");
      const sha256 = request.headers.get("X-HowToGo-Sha256") || "";

      await env.HOWTOGO_DB.prepare(
        `INSERT INTO howtogo_objects (key, content_type, sha256, body, bytes, updated_at)
         VALUES (?, ?, ?, ?, ?, ?)
         ON CONFLICT(key) DO UPDATE SET
           content_type = excluded.content_type,
           sha256 = excluded.sha256,
           body = excluded.body,
           bytes = excluded.bytes,
           updated_at = excluded.updated_at`
      )
        .bind(key, contentType, sha256, new Uint8Array(body), body.byteLength, Date.now())
        .run();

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

      const isHead = request.method === "HEAD";
      const sql = isHead
        ? "SELECT content_type, sha256 FROM howtogo_objects WHERE key = ?"
        : "SELECT content_type, sha256, body FROM howtogo_objects WHERE key = ?";
      const row = await env.HOWTOGO_DB.prepare(sql).bind(key).first();
      if (!row) {
        return new Response("Not Found", { status: 404, headers: corsHeaders() });
      }

      const contentType =
        row.content_type ||
        (key.endsWith(".png") ? "image/png" : "application/json; charset=utf-8");
      const cacheControl = key.endsWith(".png")
        ? (url.searchParams.has("v") ? "public, max-age=86400, immutable" : "public, max-age=7200")
        : "public, max-age=120";

      const headers = new Headers(corsHeaders());
      headers.set("Content-Type", contentType);
      headers.set("Cache-Control", cacheControl);

      if (row.sha256) {
        const etag = `"${row.sha256}"`;
        headers.set("ETag", etag);
        if (request.headers.get("If-None-Match") === etag) {
          return new Response(null, { status: 304, headers });
        }
      }

      const payload = isHead
        ? null
        : row.body instanceof Uint8Array
          ? row.body
          : new Uint8Array(row.body);

      return new Response(payload, {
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

  // 2) Draw administrative divisions between terrain tiles and roads
  if (!roads) return;
  for (const div of roads.divisions || []) {
    ctx.fillStyle = `${div.color}38`;
    for (const [cx, cz] of div.chunks || []) {
      const sx = toScreenX(cx * 16);
      const sy = toScreenY(cz * 16);
      const sz = 16 * view.pixelsPerBlock;
      if (sx + sz < 0 || sy + sz < 0 || sx > view.width || sy > view.height) continue;
      ctx.fillRect(sx, sy, sz, sz);
    }
    if ((div.chunks || []).length === 0 && (div.points || []).length >= 3) {
      ctx.beginPath();
      ctx.moveTo(toScreenX(div.points[0][0]), toScreenY(div.points[0][1]));
      for (let i = 1; i < div.points.length; i++) {
        ctx.lineTo(toScreenX(div.points[i][0]), toScreenY(div.points[i][1]));
      }
      ctx.closePath();
      ctx.fill();
    }
  }

  // 3) Overlay HowToGo roads and places from roads.json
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
