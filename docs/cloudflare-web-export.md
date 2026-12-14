# HowToGo Web Export HTTP API Reference (v1)

> **Version:** **v0.4.3** (`0.4.3+1.20.1`)
>
> **Unified Pull Architecture (`Histar4522/tfg-online/helper` Merged)** — Built on an embedded Java `HttpServer` inside Minecraft **1.20.1 Forge**, exposing **Terrain (`TFGT v3`)**, **Roadmap (`RoadMapSnapshot v3`)**, and **Administration Map (`admin-map v1`)** over a single HTTP pull API with Bearer authentication, CORS, `ETag`/`304 Not Modified`, disk + memory caching, live loaded-chunk overlay, and scheduled background snapshot pre-baking.

---

## Table of Contents

1. [Architecture Overview](#architecture-overview)
2. [Server Configuration & Environment Overrides](#server-configuration--environment-overrides)
3. [OP Commands](#op-commands)
4. [Authentication, Headers, Caching & Error Responses](#authentication-headers-caching--error-responses)
5. [Dimension Identifiers](#dimension-identifiers)
6. [Endpoint Specifications & Exact Return Values](#endpoint-specifications--exact-return-values)
   - [`GET /health`](#1-health--get-health)
   - [`GET /api/v1/dimensions`](#2-dimensions-index--get-apiv1dimensions)
   - [`GET /api/v1/regions?dim=<dim>`](#3-terrain-region-index--get-apiv1regionsdimdimension)
   - [`GET /api/v1/regions/:dim/:rx/:rz` (`TFGT v3`)](#4-terrain-binary-region--get-apiv1regionsdimrxrz)
   - [`GET /api/v1/roadmap?dim=<dim>`](#5-roadmap-api--get-apiv1roadmapdimdimension)
   - [`GET /api/v1/admin-map?dim=<dim>` / `/api/v1/divisions`](#6-administration-map-api--get-apiv1admin-mapdimdimension)
7. [TypeScript Type Definitions](#typescript-type-definitions)
8. [Cloudflare Worker Integration (`cloudflare:sockets` & Edge Cache)](#cloudflare-worker-integration)
9. [Browser Client Decoding & Canvas Rendering](#browser-client-decoding--canvas-rendering)

---

## Architecture Overview

```
┌───────────────────────────────────────────────────────────────────────────┐
│  Minecraft 1.20.1 Forge Dedicated Server (Zero Client Mods Required)      │
│                                                                           │
│  • .mca region files + live non-generating loaded chunk overlay           │
│  • config/howtogo/server/<dim>.json  (roads, nodes, POIs, divisions)      │
│  • Disk cache: <world>/tfgonline-cache/<dim>/r.<rx>.<rz>.tfgt + .json     │
│                                                                           │
│  Embedded JDK HttpServer (0.0.0.0:8788, 2h pre-bake, Bearer + ETag/304)   │
└─────────────────────────────────────┬─────────────────────────────────────┘
                                      │ HTTP(S) GET/HEAD + Authorization: Bearer
                                      │ (Workers use fetch() on 80/443 or
                                      │  cloudflare:sockets on port 8788)
                                      ▼
┌───────────────────────────────────────────────────────────────────────────┐
│  Cloudflare Worker (Sync / Reverse Proxy / R2 / D1 / Edge Cache)          │
└─────────────────────────────────────┬─────────────────────────────────────┘
                                      │ HTTPS GET (CORS enabled)
                                      ▼
┌───────────────────────────────────────────────────────────────────────────┐
│  Web Frontend (TFGT v3 Terrain + Administration Map + Semi-Vector Roads)  │
└───────────────────────────────────────────────────────────────────────────┘
```

- **100% Backward Compatible with `Histar4522/tfg-online`**: `/health`, `/api/v1/regions?dim=...`, and `/api/v1/regions/:dim/:rx/:rz` preserve the exact TFG Online helper contract and `TFGT v3` binary specification.
- **Unified with HowToGo Maps**: `/api/v1/dimensions`, `/api/v1/roadmap` (aliases: `/api/v1/roads`), and `/api/v1/admin-map` (aliases: `/api/v1/divisions`) expose the full semi-vector road graph, resolved POI addresses, and hierarchical `Region > Province > City > District` boundaries using the exact same auth, ETag, and bounds-clipping pipeline.

---

## Server Configuration & Environment Overrides

Edit **`config/howtogo-common.toml`** on the Minecraft server (under `[web_export]`):

```toml
[web_export]
  # Enable the embedded pull HTTP server on startup
  enabled = true
  bind_address = "0.0.0.0"
  port = 8788
  auth_token = "YOUR_SHARED_BEARER_SECRET"

  # In-memory & disk (<world>/tfgonline-cache) snapshot caching (2 hours = 7200s)
  cache_ttl_seconds = 7200
  snapshot_interval_seconds = 7200
  # Pre-baked dimensions (use ["*"] for every permitted dimension)
  snapshot_dimensions = ["overworld"]
  # Overlay live loaded server chunks on top of saved .mca region files
  include_live_loaded_chunks = true

  # Empty ([]) exposes every loaded dimension (including beneath:the_beneath, ad_astra:*, etc.)
  dimensions = []
  export_landscape = true
  export_roads = true
  export_create_rails = true
  export_divisions = true

  # Optional partial-map filtering (applied consistently across Terrain, Roadmap & Admin Map)
  max_tile_radius_regions = 0
  bounds_enabled = false
  bounds_min_x = -2048
  bounds_max_x = 2048
  bounds_min_z = -2048
  bounds_max_z = 2048
  only_regions_near_roads = false
  road_tile_padding_regions = 1

  command_permission_level = 2
```

### Environment Variable Overrides (`tfg-online/helper` compatible)

| Environment Variable | Overrides | Behavior |
|---|---|---|
| `TFG_HELPER_ENABLED` | `web_export.enabled` | `"true"` / `"false"`. Also auto-enables if `TFG_HELPER_PORT` or `TFG_HELPER_TOKEN` is set (unless `TFG_HELPER_ENABLED="false"`). |
| `TFG_HELPER_BIND` | `web_export.bind_address` | Default `"0.0.0.0"`. |
| `TFG_HELPER_PORT` | `web_export.port` | Integer `1..65535` (default `8788`). |
| `TFG_HELPER_TOKEN` | `web_export.auth_token` | Shared Bearer secret matching Worker `MC_HELPER_TOKEN`. |
| `TFG_HELPER_SNAPSHOT_INTERVAL_SECONDS` | `web_export.snapshot_interval_seconds` | Integer `0..86400` (`0` disables background snapshot pre-bake). |

---

## OP Commands

Both `/htgexport` and `/tfghelper` are available on the server (default OP level `2`):

| Command | Effect |
|---|---|
| `/htgexport status` or `/tfghelper status` | Shows server state (`running` / `stopped`), bind address & port, auth mode (`open` / `bearer`), snapshot interval, active bounds filter, and last refresh summary. |
| `/htgexport refresh`, `/htgexport now`, or `/tfghelper refresh` | Asynchronously re-bakes `TFGT v3`, `roadmap.json`, and `admin-map.json` snapshots into `<world>/tfgonline-cache` and refreshes memory caches. |
| `/htgexport full` | Clears block-metadata caches + HTTP caches and performs a full rebuild of all snapshot targets. |
| `/htgexport start` / `/htgexport stop` | Starts or stops the embedded HTTP server at runtime without restarting Minecraft. |

---

## Authentication, Headers, Caching & Error Responses

- **HTTP Methods**: `GET`, `HEAD` (returns status + exact `Content-Length`, `ETag`, `Cache-Control`, and `Content-Type` headers with empty body), and `OPTIONS` (`204 No Content` CORS preflight). All other methods return `405`.
- **Authentication**:
  - `GET /health` and `OPTIONS *` are always public (unauthenticated).
  - All `/api/v1/*` routes require `Authorization: Bearer <auth_token>` when `auth_token` / `TFG_HELPER_TOKEN` is non-empty (compared via constant-time `MessageDigest.isEqual`). When `auth_token` is empty, `/api/v1/*` routes are open.
- **CORS Headers** (present on every response):
  - `Access-Control-Allow-Origin: *`
  - `Access-Control-Allow-Methods: GET, HEAD, OPTIONS`
  - `Access-Control-Allow-Headers: Authorization, If-None-Match`
  - `Access-Control-Expose-Headers: ETag, X-HowToGo-Content-Hash`
- **Conditional Requests (`ETag` / `If-None-Match`)**:
  - Supports single ETags, comma-separated candidate lists, and `*`.
  - When matched on `TFGT v3`, `/api/v1/roadmap`, or `/api/v1/admin-map`, returns `304 Not Modified` with `ETag` (and `X-HowToGo-Content-Hash` on JSON endpoints) and an empty body.
  - Roadmap and Administration Map content hashes are computed with `generatedAt = 0L`, so unchanged data returns the identical `ETag` even across restarts or timestamps.

### HTTP Status Codes & Error Payloads

All HTTP `4xx` / `5xx` errors return `Content-Type: application/json; charset=utf-8` with:

```json
{
  "error": {
    "code": "NOT_FOUND",
    "message": "Roadmap not available for dimension"
  }
}
```

| HTTP Status | `error.code` | Returned `error.message` Values / Conditions |
|---|---|---|
| `400 Bad Request` | `"BAD_REQUEST"` | `"Invalid dimension identifier"` — `dim` contains `..` or fails `^[a-zA-Z0-9_.:-]+$`. |
| `401 Unauthorized` | `"UNAUTHORIZED"` | `"Invalid Bearer token"` — missing or mismatched `Authorization: Bearer <token>` on `/api/v1/*`. |
| `404 Not Found` | `"NOT_FOUND"` | `"Route not found"` (unknown path), `"Region not found"` (missing `.mca` / no loaded chunks / clipped out / `export_landscape = false`), `"Roadmap not available for dimension"` (`export_roads = false` or unknown/disallowed dimension), `"Administration map not available for dimension"` (`export_divisions = false` or unknown/disallowed dimension). |
| `405 Method Not Allowed` | `"METHOD_NOT_ALLOWED"` | `"Use GET or HEAD"` — any method other than `GET`, `HEAD`, or `OPTIONS`. |
| `500 Internal Server Error` | `"INTERNAL_ERROR"` | Unexpected server I/O or serialization exception message. |

---

## Dimension Identifiers

All `:dim` path parameters and `?dim=` query parameters accept **short TFG aliases, underscore slugs, OR full namespaced ResourceLocation IDs** (omitting `?dim=` defaults to `"overworld"`):

| Accepted Input | Canonical Dimension (`id`) | Short Alias (`shortId`) | Safe File Slug (`slug`) |
|---|---|---|---|
| `overworld`, `minecraft:overworld`, `minecraft_overworld` | `"minecraft:overworld"` | `"overworld"` | `"minecraft_overworld"` |
| `the_nether`, `minecraft:the_nether`, `minecraft_the_nether` | `"minecraft:the_nether"` | `"the_nether"` | `"minecraft_the_nether"` |
| `the_end`, `minecraft:the_end`, `minecraft_the_end` | `"minecraft:the_end"` | `"the_end"` | `"minecraft_the_end"` |
| `beneath`, `beneath:the_beneath`, `beneath_the_beneath` | `"beneath:the_beneath"` *(or `"minecraft:the_nether"` if unloaded)* | `"beneath"` | `"beneath_the_beneath"` |
| `ad_astra:moon`, `ad_astra_moon`, or any mod dimension | `"<namespace>:<path>"` | `"<namespace>:<path>"` | `"<namespace>_<path>"` |

> Both raw (`/api/v1/roadmap/minecraft:overworld`) and URL-encoded (`/api/v1/roadmap/minecraft%3Aoverworld`) path segments are decoded and validated against `^[a-zA-Z0-9_.:-]+$` (without `..`).

---

## Endpoint Specifications & Exact Return Values

### 1. Health — `GET /health`

- **Auth**: Public (none required)
- **Status Codes**: `200 OK` · `405 Method Not Allowed` · `500 Internal Server Error`
- **Headers**: `Content-Type: application/json; charset=utf-8` + CORS headers

#### Exact Return Fields (`200 OK`)

| Key | JSON Type | Always Present | Exact Value / Domain |
|---|---|---|---|
| `ok` | `boolean` | Yes | Always `true`. |
| `mode` | `string` | Yes | Always `"forge"`. |
| `server` | `string` | Yes | Always `"howtogo"`. |
| `formatVersion` | `integer` | Yes | Always `3` (`TfgtFormat.VERSION_V3`). |
| `resolution` | `integer` | Yes | Always `512` (pixels/cells per region side; `512 × 512`). |
| `roadmapVersion` | `integer` | Yes | Always `3` (`RoadMapSnapshot.FORMAT_VERSION`). |
| `adminMapVersion` | `integer` | Yes | Always `1` (`MapExportPayloadBuilder.ADMIN_MAP_FORMAT_VERSION`). |
| `snapshotIntervalSec` | `integer` | Yes | Configured interval in seconds (`0..86400`; default `7200`; `0` = periodic snapshot disabled). |
| `uptimeSec` | `integer` | Yes | Non-negative seconds (`>= 0`) since embedded HTTP server started. |
| `minecraftVersion` | `string` | Yes | Server MC version string, e.g. `"1.20.1"`. |
| `worldName` | `string` | Yes | Level name from `server.properties` (`level-name`). |
| `liveOverlay` | `boolean` | Yes | Value of `web_export.include_live_loaded_chunks`. |
| `exportLandscape` | `boolean` | Yes | Value of `web_export.export_landscape`. |
| `exportRoads` | `boolean` | Yes | Value of `web_export.export_roads`. |
| `exportCreateRails` | `boolean` | Yes | Value of `web_export.export_create_rails` (automatic Create / Steam 'n' Rails server railway & station export). |
| `exportDivisions` | `boolean` | Yes | Value of `web_export.export_divisions`. |
| `boundsEnabled` | `boolean` | Yes | Value of `web_export.bounds_enabled`. |
| `capabilities` | `object` | Yes | `{ "terrain": boolean, "roadmap": boolean, "adminMap": boolean }` (mirrors the three `export_*` flags). |

```json
{
  "ok": true,
  "mode": "forge",
  "server": "howtogo",
  "formatVersion": 3,
  "resolution": 512,
  "roadmapVersion": 3,
  "adminMapVersion": 1,
  "snapshotIntervalSec": 7200,
  "uptimeSec": 1420,
  "minecraftVersion": "1.20.1",
  "worldName": "JoeCityWorld",
  "liveOverlay": true,
  "exportLandscape": true,
  "exportRoads": true,
  "exportDivisions": true,
  "boundsEnabled": false,
  "capabilities": {
    "terrain": true,
    "roadmap": true,
    "adminMap": true
  }
}
```

---

### 2. Dimensions Index — `GET /api/v1/dimensions`

- **Auth**: Bearer token (when configured)
- **Status Codes**: `200 OK` · `401 Unauthorized` · `405 Method Not Allowed` · `500 Internal Server Error`
- **Headers**: `Content-Type: application/json; charset=utf-8` + CORS headers

#### Exact Return Fields (`200 OK`)

| Key | JSON Type | Always Present | Exact Value / Domain |
|---|---|---|---|
| `dimensions` | `array` | Yes | Array of permitted dimension summaries (loaded `ServerLevel`s plus any dimensions stored in `config/howtogo/server/` matching `web_export.dimensions`). May be `[]`. |
| `dimensions[].id` | `string` | Yes | Canonical namespaced dimension ID (e.g. `"minecraft:overworld"`, `"beneath:the_beneath"`). |
| `dimensions[].shortId` | `string` | Yes | `"overworld"`, `"the_nether"`, `"the_end"`, `"beneath"`, or identical to `id` for other modded dimensions. |
| `dimensions[].slug` | `string` | Yes | Sanitized filename stem `[A-Za-z0-9._-]+` matching `config/howtogo/server/<slug>.json`. |
| `dimensions[].hasTerrain` | `boolean` | Yes | `true` iff `export_landscape = true` AND `regionCount > 0`. |
| `dimensions[].hasRoadmap` | `boolean` | Yes | `true` iff `export_roads = true` AND dimension exists on server or in `config/howtogo/server/`. |
| `dimensions[].hasDivisions` | `boolean` | Yes | `true` iff `export_divisions = true` AND dimension exists on server or in `config/howtogo/server/`. |
| `dimensions[].regionCount` | `integer` | Yes | `0` if `export_landscape = false`, else count of `.mca` regions `> 8192` bytes passing `max_tile_radius_regions`, `bounds_*`, and `only_regions_near_roads`. |
| `dimensions[].nodeCount` | `integer` | Yes | `0` if `export_roads = false` or no network file, else count of bounds-filtered graph nodes (`>= 0`). |
| `dimensions[].segmentCount` | `integer` | Yes | `0` if `export_roads = false` or no network file, else count of bounds-filtered road segments (`>= 0`). |
| `dimensions[].placeCount` | `integer` | Yes | Count of `POI` nodes extracted from bounds-filtered network (`>= 0`; note: this count is populated even if `export_roads = false` as long as a network exists). |
| `dimensions[].divisionCount` | `integer` | Yes | `0` if `export_divisions = false` or no network file, else count of bounds-filtered administrative divisions (`>= 0`). |

```json
{
  "dimensions": [
    {
      "id": "minecraft:overworld",
      "shortId": "overworld",
      "slug": "minecraft_overworld",
      "hasTerrain": true,
      "hasRoadmap": true,
      "hasDivisions": true,
      "regionCount": 24,
      "nodeCount": 148,
      "segmentCount": 162,
      "placeCount": 42,
      "divisionCount": 19
    }
  ]
}
```

---

### 3. Terrain Region Index — `GET /api/v1/regions?dim=<dimension>`

- **Query Parameters**: `dim` *(optional; defaults to `"overworld"`)*
- **Auth**: Bearer token (when configured)
- **Status Codes**: `200 OK` · `400 Bad Request` · `401 Unauthorized` · `405 Method Not Allowed` · `500 Internal Server Error`
- **Headers**: `Content-Type: application/json; charset=utf-8` + CORS headers

#### Exact Return Fields (`200 OK`)

| Key | JSON Type | Always Present | Exact Value / Domain |
|---|---|---|---|
| `dimensionId` | `string` | Yes | Echoes the requested `dim` query parameter (`"overworld"` if omitted). |
| `regions` | `array` | Yes | Sorted ascending by `(rx, rz)`. Returns `[]` if `export_landscape = false`, dimension is disallowed/uncreated, or no `.mca` file `> 8192` bytes matches filters. |
| `regions[].rx` | `integer` | Yes | Signed Anvil region X coordinate (`r.<rx>.<rz>.mca`). Block range: `[rx * 512 .. rx * 512 + 511]`. |
| `regions[].rz` | `integer` | Yes | Signed Anvil region Z coordinate. Block range: `[rz * 512 .. rz * 512 + 511]`. |
| `regions[].source` | `string` | Yes | Always `"forge"`. |
| `regions[].updatedAt` | `string` | Yes | ISO-8601 UTC timestamp of `.mca` last-modified time (e.g. `"2026-11-28T12:00:00Z"`). |

```json
{
  "dimensionId": "overworld",
  "regions": [
    { "rx": -1, "rz": 0, "source": "forge", "updatedAt": "2026-11-28T12:00:00Z" },
    { "rx": 0, "rz": 0, "source": "forge", "updatedAt": "2026-11-28T12:00:00Z" }
  ]
}
```

---

### 4. Terrain Binary Region — `GET /api/v1/regions/:dim/:rx/:rz`

- **Path Parameters**: `:dim` (dimension ID or alias), `:rx` (signed integer), `:rz` (signed integer)
- **Auth**: Bearer token (when configured)
- **Status Codes**:
  - `200 OK` — Gzipped `TFGT v3` binary payload
  - `304 Not Modified` — Empty body when `If-None-Match` matches `ETag`
  - `400 Bad Request` — Invalid `:dim` (`..` or disallowed chars)
  - `401 Unauthorized` — Missing/invalid Bearer token
  - `404 Not Found` — `"Region not found"` when `export_landscape = false`, `:dim` disallowed, region clipped by `bounds_*` / `max_tile_radius_regions` / `only_regions_near_roads`, or neither `.mca` (`> 8192` bytes) nor loaded in-memory chunks exist in `(rx, rz)`
  - `405 Method Not Allowed` / `500 Internal Server Error`
- **Response Headers (`200 OK`)**:
  - `Content-Type: application/octet-stream`
  - `ETag: "tfgt-<rx>-<rz>-<sha256_prefix16>"` *(first 16 hex chars of SHA-256 of the binary response)*
  - `Cache-Control: public, max-age=1800`
  - `Content-Length: <bytes>`

#### Exact `TFGT v3` Binary Structure

**1) Header (`20 bytes`, Little-Endian):**

| Offset | Size | Type | Exact Values |
|---|---|---|---|
| `0..3` | `4` | ASCII | `"TFGT"` (`0x54, 0x46, 0x47, 0x54`) |
| `4` | `1` | `uint8` | `3` (`TFGT v3`; note legacy decoder also supports `1` and `2`) |
| `5` | `1` | `uint8` | `1` (`FLAG_GZIP` set on HTTP responses) |
| `6..7` | `2` | `uint16` LE | `512` (`TERRAIN_RESOLUTION = 512`, i.e., `262,144` cells) |
| `8..11` | `4` | `int32` LE | Signed region `rx` |
| `12..15` | `4` | `int32` LE | Signed region `rz` |
| `16..19` | `4` | `uint32` LE | `generatedAtSec` (Unix epoch seconds, truncated to unsigned 32-bit) |

**2) Decompressed GZIP Body (`6 × 262,144 = 1,572,864 bytes`, row-major `idx = gz * 512 + gx`):**

| Plane | Byte Range | Value Range | Decoding & Exact Return Meaning |
|---|---|---|---|
| `cover` | `0 .. 262,143` | `0 .. 19` (`uint8`) | Topographic class ID (`TerrainCover`, full table below). Cells in ungenerated chunks or clipped outside `bounds_*` are `0` (`VOID`). |
| `heightLo` | `262,144 .. 524,287` | `0 .. 255` (`uint8`) | Low byte of `(clampY(exactY, -64, 320) + 64)`. `0` when `VOID`/clipped. |
| `heightHi` | `524,288 .. 786,431` | `0 .. 1` (`uint8`) | High byte of `(clampY(exactY, -64, 320) + 64)`. Exact block Y ∈ `[-64 .. 320]` = `(heightLo | (heightHi << 8)) - 64`. |
| `waterDepth` | `786,432 .. 1,048,575` | `0 .. 255` (`uint8`) | Fluid depth in blocks (`>= 1` for water/lava columns, clamped at `255`). `0` on dry land and `VOID` (decorative scatter like short grass / loose rocks / flowers is skipped cleanly). |
| `mapColor` | `1,048,576 .. 1,310,719` | `0 .. 61` (`uint8`) | Minecraft `MapColor.id` of top visible surface block (Water = `12`, Lava = `4`, Air/`VOID` = `0`). |
| `floorMapColor` | `1,310,720 .. 1,572,863` | `0 .. 61` (`uint8`) | `MapColor.id` of first solid/colored block underneath a water/lava column (fallback `11` if seabed has `mapColorId == 0` but doesn't occlude as air). `0` on dry land and `VOID`. |

#### Complete `TerrainCover` Table (`0..19`)

| ID | Constant | Triggered By (Minecraft 1.20.1 / TFC / TFG Blocks & Tags) |
|---|---|---|
| `0` | `VOID` | Ungenerated chunk or pixel clipped outside `bounds_*` |
| `1` | `DEEP_WATER` | Water with `waterDepth >= 10`, or salt water (`tfc:salt_water`, `*salt_water*`) with `waterDepth >= 6` |
| `2` | `WATER` | Shallow water / fresh water / rivers / waterlogged scatter with `waterDepth >= 1` |
| `3` | `RIVER` | Reserved legacy `TFGT v1` river value (v3 emits `1` or `2`) |
| `4` | `BEACH_SAND` | Sand/sandstone blocks at `exactY <= 67` |
| `5` | `DESERT` | Sand/sandstone blocks at `exactY > 67`, or `MapColor.id == 2` |
| `6` | `BADLANDS` | Terracotta, red sand, hematite |
| `7` | `PLAINS` | Grass blocks, `tfc:grass/*`, `tfc:clay_grass/*`, moss, mycelium, nylium, turf, `tfc:sand/green`, `MapColor.id == 1` |
| `8` | `SAVANNA` | Dry grass / steppe grass (`tfc:dry_grass`, `*dry_grass*`, `*savanna_grass*`, `*arid_grass*`) |
| `9` | `FOREST` | Deciduous leaves & logs (default tree species) |
| `10` | `TAIGA` | Conifer leaves (`pine`, `spruce`, `douglas_fir`, `sequoia`, `cedar`, `redwood`, `cypress`, `hemlock`, `larch`, `tamarack`, `araucaria`, `*_fir`) |
| `11` | `JUNGLE` | Tropical leaves (`kapok`, `palm`, `mahogany`, `teak`, `rosewood`, `eucalyptus`, `rubber`, `jungle`, `banana`, `bamboo`, `acacia`, `baobab`, `tualang`, `ironwood`, `fig`) |
| `12` | `SWAMP` | Mangrove, willow, lily pads, duckweed, cattails, papyrus, `tfc:mud`, `tfc:peat`, `*bog*` |
| `13` | `MOUNTAIN_ROCK` | Exposed rock, stone, gravel, ores, basalt, slate, granite, obsidian, `tfc:sand/black`, `MapColor.id ∈ {11, 14, 59}` |
| `14` | `SNOW_PEAK` | Snow layers, snow blocks, `MapColor.id == 8` |
| `15` | `URBAN_BUILT` | Bricks, concrete, planks, smooth/chiseled stone, rails, roads, asphalt, glass, wool, `create:*`, `gtceu:*`, `MapColor.id ∈ {6, 13}` |
| `16` | `FARMLAND_CROPS` | Farmland, `tfc:farmland`, crops, wild crops, berry bushes, planters |
| `17` | `DIRT_SOIL` | Exposed dirt, loam, silt, soil, podzol, clay, `tfc:sand/brown`, `MapColor.id ∈ {10, 34}` |
| `18` | `LAVA_MAGMA` | Lava fluids, magma blocks, `MapColor.id == 4` |
| `19` | `ICE_FROZEN` | Ice, packed ice, blue ice, `MapColor.id == 5` |

---

### 5. Roadmap API — `GET /api/v1/roadmap?dim=<dimension>`

- **Routes & Aliases**:
  - `GET /api/v1/roadmap?dim=<dim>&includeDivisions=<true|false>`
  - `GET /api/v1/roadmap/:dim?includeDivisions=<true|false>`
  - `GET /api/v1/roads?dim=<dim>&includeDivisions=<true|false>`
  - `GET /api/v1/roads/:dim?includeDivisions=<true|false>`
- **Query Parameters**:
  - `dim` *(optional; defaults to `"overworld"`)*
  - `includeDivisions` *(optional boolean `"true"|"1"|"false"|"0"`; defaults to `true`. Effective value is `includeDivisions && web_export.export_divisions`. Setting `false` clears `divisions[]` to `[]` while keeping full resolved `places[].address`.)*
- **Auth**: Bearer token (when configured)
- **Status Codes**: `200 OK` · `304 Not Modified` · `400 Bad Request` · `401 Unauthorized` · `404 Not Found` · `405 Method Not Allowed` · `500 Internal Server Error`
- **Response Headers (`200 OK`)**:
  - `Content-Type: application/json; charset=utf-8`
  - `ETag: "roadmap-<sha256_prefix16>"`
  - `X-HowToGo-Content-Hash: <sha256_64hex>`
  - `Cache-Control: public, max-age=120`

#### Exact Return Fields (`200 OK`)

**1) Root Object:**

| Key | JSON Type | Always Present | Exact Value / Domain |
|---|---|---|---|
| `version` | `integer` | Yes | Always `3`. |
| `generatedAt` | `integer` | Yes | Epoch milliseconds timestamp (`int64`). |
| `world` | `string` | Yes | Server world `level-name` (may be `""`). |
| `dimension` | `string` | Yes | Canonical dimension ID (e.g. `"minecraft:overworld"`). |
| `empty` | `boolean` | Yes | `true` iff `nodes.length === 0 && segments.length === 0 && places.length === 0 && divisions.length === 0`. |
| `theme` | `string` | Yes | Always `"dark"` on server exports (`"dark" \| "light"`). |
| `bounds` | `object` | Yes | `{ minX: int, minZ: int, maxX: int, maxZ: int }` spanning all exported nodes, segment points, curves, places, and divisions. All four are `0` when `empty === true`. |
| `classes` | `array` | Yes | Always all 7 `RoadClass` entries in enum order (see table below). |
| `nodes` | `array` | Yes | Graph vertices `Node[]` (may be `[]`). Export sanitization prunes isolated non-POI `ENDPOINT`/`JUNCTION` nodes with zero connected segments while preserving all `POI` landmarks. When `bounds_enabled = true`, keeps all nodes belonging to kept segments plus any `POI` nodes inside `bounds`. |
| `segments` | `array` | Yes | Road segments `Segment[]` (may be `[]`). Degenerate zero-length stubs are collapsed cleanly while preserving connectivity, missing names along degree-2 chains and unambiguous straight same-class/same-layer continuations are propagated, and when Create is installed with `export_create_rails = true`, server `TrackGraph` railways are folded in as `RAIL` segments with `source: "CREATE"` and smooth Bezier `curve` geometry. |
| `places` | `array` | Yes | POI landmarks `Place[]` extracted from `POI` nodes plus deduplicated Create train stations (`source: "create_station"`, `kind: "STATION"`, skipped if within 8 blocks horizontally of an existing `STATION` POI), sorted ascending by `(name, id)` (may be `[]`). |
| `divisions` | `array` | Yes | Administrative zones `Division[]` sorted ascending by `id`. Always `[]` when `includeDivisions=false` or `export_divisions=false`. |
| `stats` | `object` | Yes | `{ nodes: int, segments: int, places: int, divisions: int, lengthBlocks: number, layers: int[] }`. `layers` is sorted ascending with unique integer storey layers. |

**2) `classes[]` (Fixed 7 Built-In Entries):**

| `id` | Default `color` | Exact `width` | Purpose |
|---|---|---|---|
| `"HIGHWAY"` | `"#3FA9F5"` | `7.0` | Major multi-lane arterial highway |
| `"ROAD"` | `"#3FD07A"` | `5.0` | Standard street / city road |
| `"PATH"` | `"#C8A24A"` | `3.0` | Pedestrian / dirt footpath |
| `"RAIL"` | `"#FFA028"` | `4.0` | Railway corridor |
| `"WATER"` | `"#2F6FE0"` | `6.0` | Waterway / boat navigation channel |
| `"ICE"` | `"#9FE4FF"` | `5.0` | Ice-boat expressway |
| `"AIR"` | `"#A78BFA"` | `5.0` | Airway / shuttle corridor |

**3) `nodes[]` Element Fields:**

| Field | JSON Type | Nullability / Omission | Exact Values / Range |
|---|---|---|---|
| `id` | `integer` | Never omitted | Positive node ID from `RoadNetwork`. |
| `x`, `y`, `z` | `integer` | Never omitted | Block coordinates in world space. |
| `type` | `string` | Never omitted | Exact enum: `"JUNCTION"`, `"ENDPOINT"`, or `"POI"`. |
| `placeKind` | `string` | Never omitted | Exact enum: `"PLACE"`, `"RESOURCE"`, `"SHOP"`, `"STATION"`, or `"AIRPORT"`. (`"PLACE"` for non-POI nodes.) |
| `name` | `string` | **Omitted when null/blank** | Node display name when non-blank. |

**4) `segments[]` Element Fields:**

| Field | JSON Type | Nullability / Omission | Exact Values / Range |
|---|---|---|---|
| `id` | `integer` | Never omitted | Positive ID for server road segments (`< 0` for read-only addon layers if folded in). |
| `roadClass` | `string` | Never omitted | One of `"HIGHWAY"`, `"ROAD"`, `"PATH"`, `"RAIL"`, `"WATER"`, `"ICE"`, `"AIR"`. |
| `y` | `integer` | Never omitted | Nominal block Y elevation of the segment. |
| `layer` | `integer` | Never omitted | Integer storey / grade-separation level (`0` = ground level, `< 0` underground, `> 0` elevated). |
| `from`, `to` | `integer` | Never omitted | Connected endpoint `node.id` values (or `-1` if unattached). |
| `direction` | `string` | Never omitted | Exact enum: `"TWO_WAY"`, `"FORWARD"` (`from -> to`), or `"BACKWARD"` (`to -> from`). |
| `name` | `string` | **Omitted when null/blank** | Street / road name when non-blank. |
| `source` | `string` | **Omitted for player-drawn roads** | Read-only integration layer tag when present. |
| `points` | `int[2][]` | Never omitted | Control-point polyline `[[x, z], ...]` in world block coordinates. |
| `curve` | `number[2][]` | **Omitted when absent or `< 2` vertices** | Optional smoothed display curve `[[x, z], ...]`. |

**5) `places[]` Element Fields:**

| Field | JSON Type | Nullability / Omission | Exact Values / Range |
|---|---|---|---|
| `id` | `string` | Never omitted | Stringified `RoadNode.id` (e.g. `"1"`). |
| `name` | `string` | Never omitted | POI name (empty string `""` if unnamed). |
| `x`, `y`, `z` | `integer` | Never omitted | POI block coordinates. |
| `kind` | `string` | Never omitted | One of `"PLACE"`, `"RESOURCE"`, `"SHOP"`, `"STATION"`, `"AIRPORT"`. |
| `source` | `string` | Never omitted | Always `"howtogo"` for exported server POIs. |
| `tags` | `string[]` | Never omitted | Array of string tags (server exporter currently emits `[]`). |
| `favorite` | `boolean` | Never omitted | Always `false` in headless server export. |
| `description` | `string` | Never omitted | Always `""` in headless server export. |
| `descriptionTruncated` | `boolean` | Never omitted | Always `false` in headless server export. |
| `address` | `object` | **Omitted if all 6 structured fields are empty** | Contains only non-empty fields among: `streetNumber`, `street`, `district`, `city`, `province`, `region`, `western` (`"12 Dock Rd, Central, Joe City, Coastal, East"`), `eastern` (`"East Coastal Joe City Central Dock Rd 12号"`). Nearest road is resolved within `32.0` blocks; divisions are resolved via point-in-polygon + ancestor inheritance. |

**6) `divisions[]` Element Fields (inside `/api/v1/roadmap` when `includeDivisions=true`):**

| Field | JSON Type | Always Present | Exact Values / Range |
|---|---|---|---|
| `id` | `integer` | Yes | Positive division ID (`>= 1`). |
| `level` | `string` | Yes | `"REGION"`, `"PROVINCE"`, `"CITY"`, or `"DISTRICT"`. |
| `levelId` | `string` | Yes | `"region"`, `"province"`, `"city"`, or `"district"`. |
| `name` | `string` | Yes | Division name. |
| `parentId` | `integer` | Yes | Direct parent division ID, or `0` if root / parent clipped out. |
| `color` | `string` | Yes | Deterministic `#RRGGBB` from the 12-color palette below (`PALETTE[id % 12]`). |
| `bounds` | `object` | Yes | `{ minX, minZ, maxX, maxZ }` (`0`s if no geometry). |
| `area` | `number` | Yes | `double` area in square blocks (`chunks.length * 256` + polygon shoelace area). |
| `chunks` | `int[2][]` | Yes | Assigned `16×16` chunk coordinates `[[cx, cz], ...]`; `[]` for polygon-only divisions. |
| `points` | `int[2][]` | Yes | Polygon boundary vertices `[[x, z], ...]`; `[]` for chunk-backed divisions. |

#### Empty Dimension Example (`GET /api/v1/roadmap?dim=the_end` when unedited)

```json
{
  "version": 3,
  "generatedAt": 1764244800123,
  "world": "JoeCityWorld",
  "dimension": "minecraft:the_end",
  "empty": true,
  "theme": "dark",
  "bounds": { "minX": 0, "minZ": 0, "maxX": 0, "maxZ": 0 },
  "classes": [
    { "id": "HIGHWAY", "color": "#3FA9F5", "width": 7.0 },
    { "id": "ROAD", "color": "#3FD07A", "width": 5.0 },
    { "id": "PATH", "color": "#C8A24A", "width": 3.0 },
    { "id": "RAIL", "color": "#FFA028", "width": 4.0 },
    { "id": "WATER", "color": "#2F6FE0", "width": 6.0 },
    { "id": "ICE", "color": "#9FE4FF", "width": 5.0 },
    { "id": "AIR", "color": "#A78BFA", "width": 5.0 }
  ],
  "nodes": [],
  "segments": [],
  "places": [],
  "divisions": [],
  "stats": { "nodes": 0, "segments": 0, "places": 0, "divisions": 0, "lengthBlocks": 0.0, "layers": [] }
}
```

#### Populated Example (`GET /api/v1/roadmap?dim=overworld`)

```json
{
  "version": 3,
  "generatedAt": 1764244800123,
  "world": "JoeCityWorld",
  "dimension": "minecraft:overworld",
  "empty": false,
  "theme": "dark",
  "bounds": { "minX": -256, "minZ": -256, "maxX": 512, "maxZ": 512 },
  "classes": [
    { "id": "HIGHWAY", "color": "#3FA9F5", "width": 7.0 },
    { "id": "ROAD", "color": "#3FD07A", "width": 5.0 },
    { "id": "PATH", "color": "#C8A24A", "width": 3.0 },
    { "id": "RAIL", "color": "#FFA028", "width": 4.0 },
    { "id": "WATER", "color": "#2F6FE0", "width": 6.0 },
    { "id": "ICE", "color": "#9FE4FF", "width": 5.0 },
    { "id": "AIR", "color": "#A78BFA", "width": 5.0 }
  ],
  "nodes": [
    { "id": 1, "x": 8, "y": 64, "z": 8, "type": "POI", "placeKind": "PLACE", "name": "Harbor Gate" },
    { "id": 2, "x": 220, "y": 68, "z": 180, "type": "POI", "placeKind": "STATION", "name": "East Station" }
  ],
  "segments": [
    {
      "id": 1,
      "roadClass": "HIGHWAY",
      "y": 64,
      "layer": 0,
      "from": 1,
      "to": 2,
      "direction": "TWO_WAY",
      "name": "Dock Rd",
      "points": [[8, 8], [120, 48], [220, 180]]
    }
  ],
  "places": [
    {
      "id": "1",
      "name": "Harbor Gate",
      "x": 8,
      "y": 64,
      "z": 8,
      "kind": "PLACE",
      "source": "howtogo",
      "tags": [],
      "favorite": false,
      "description": "",
      "descriptionTruncated": false,
      "address": {
        "streetNumber": "12",
        "street": "Dock Rd",
        "district": "Central",
        "city": "Joe City",
        "province": "Coastal",
        "region": "East",
        "western": "12 Dock Rd, Central, Joe City, Coastal, East",
        "eastern": "East Coastal Joe City Central Dock Rd 12号"
      }
    }
  ],
  "divisions": [
    {
      "id": 4,
      "level": "DISTRICT",
      "levelId": "district",
      "name": "Central",
      "parentId": 3,
      "color": "#8B5CF6",
      "bounds": { "minX": 0, "minZ": 0, "maxX": 31, "maxZ": 15 },
      "area": 512.0,
      "chunks": [[0, 0], [1, 0]],
      "points": []
    }
  ],
  "stats": {
    "nodes": 2,
    "segments": 1,
    "places": 2,
    "divisions": 4,
    "lengthBlocks": 276.4,
    "layers": [0]
  }
}
```

---

### 6. Administration Map API — `GET /api/v1/admin-map?dim=<dimension>`

- **Routes & Aliases**:
  - `GET /api/v1/admin-map?dim=<dim>`
  - `GET /api/v1/admin-map/:dim`
  - `GET /api/v1/divisions?dim=<dim>`
  - `GET /api/v1/divisions/:dim`
- **Query Parameters**: `dim` *(optional; defaults to `"overworld"`)*
- **Auth**: Bearer token (when configured)
- **Status Codes**: `200 OK` · `304 Not Modified` · `400 Bad Request` · `401 Unauthorized` · `404 Not Found` · `405 Method Not Allowed` · `500 Internal Server Error`
- **Response Headers (`200 OK`)**:
  - `Content-Type: application/json; charset=utf-8`
  - `ETag: "adminmap-<sha256_prefix16>"`
  - `X-HowToGo-Content-Hash: <sha256_64hex>`
  - `Cache-Control: public, max-age=120`

#### Exact Return Fields (`200 OK`)

**1) Root Object:**

| Key | JSON Type | Always Present | Exact Value / Domain |
|---|---|---|---|
| `version` | `integer` | Yes | Always `1`. |
| `generatedAt` | `integer` | Yes | Epoch milliseconds timestamp (`int64`). |
| `world` | `string` | Yes | Server world `level-name` (may be `""`). |
| `dimension` | `string` | Yes | Canonical dimension ID (e.g. `"minecraft:overworld"`). |
| `empty` | `boolean` | Yes | `true` iff `divisions.length === 0 && places.length === 0`. |
| `bounds` | `object` | Yes | `{ minX, minZ, maxX, maxZ }` across all exported divisions & places (`{0,0,0,0}` if `empty === true`). |
| `levels` | `array` | Yes | Always 4 objects in order: `REGION` (`0`), `PROVINCE` (`1`), `CITY` (`2`), `DISTRICT` (`3`). Each: `{ id, levelId, rank, count }`. |
| `divisions` | `array` | Yes | Sorted ascending by `(levelRank, id)`. When `bounds_enabled = true`, chunk-backed divisions drop out-of-bounds chunks, and divisions whose parent is outside bounds have `parentId` reset to `0`. May be `[]`. |
| `places` | `array` | Yes | POIs inside bounds (strictly clipped to `bounds_*` when enabled), sorted ascending by `(name, id)`. May be `[]`. |
| `stats` | `object` | Yes | `{ totalDivisions: int, byLevel: { region: int, province: int, city: int, district: int }, totalChunks: int, places: int }`. |

**2) `divisions[]` Element Fields:**

| Field | JSON Type | Always Present | Exact Values / Domain |
|---|---|---|---|
| `id` | `integer` | Yes | Positive division ID (`>= 1`). |
| `level` | `string` | Yes | `"REGION"`, `"PROVINCE"`, `"CITY"`, or `"DISTRICT"`. |
| `levelId` | `string` | Yes | `"region"`, `"province"`, `"city"`, or `"district"`. |
| `levelRank` | `integer` | Yes | `0` (`REGION`), `1` (`PROVINCE`), `2` (`CITY`), or `3` (`DISTRICT`). |
| `name` | `string` | Yes | Division display name (may be `""`). |
| `parentId` | `integer` | Yes | Direct parent division ID, or `0` when root (or parent missing/clipped). |
| `ancestors` | `integer[]` | Yes | Ordered parent IDs from top-level root down to direct parent (max depth 8, cycle-guarded; `[]` for root divisions). |
| `childIds` | `integer[]` | Yes | Sorted ascending IDs of existing direct child divisions (`[]` when leaf). |
| `fullPath` | `string` | Yes | `" > "` breadcrumb joining non-empty names from root ancestor to this division (e.g. `"East > Coastal > Joe City > Central"`). `""` if all names in chain are empty. |
| `color` | `string` | Yes | `#RRGGBB` determined by `PALETTE[Math.floorMod(id, 12)]` (exact table below). |
| `geometryType` | `string` | Yes | `"chunks"` (`chunks.length > 0`), `"polygon"` (`chunks.length === 0 && points.length >= 3`), or `"empty"`. |
| `bounds` | `object` | Yes | `{ minX: int, minZ: int, maxX: int, maxZ: int }` (`{0,0,0,0}` when `"empty"`). |
| `center` | `object` | Yes | `{ x: int, z: int }` equal to `((minX + maxX) / 2, (minZ + maxZ) / 2)` (`{0,0}` when `"empty"`). |
| `area` | `number` | Yes | `double` square-block area (`chunkCount * 256.0` + polygon shoelace area). |
| `chunkCount` | `integer` | Yes | Exact number of `[cx, cz]` pairs in `chunks[]` (`>= 0`). |
| `chunks` | `int[2][]` | Yes | Sorted `[cx, cz]` chunk pairs (each covers blocks `[cx*16 .. cx*16+15, cz*16 .. cz*16+15]`). `[]` when polygon/empty. |
| `points` | `int[2][]` | Yes | Polygon boundary vertices `[[x, z], ...]`. `[]` when chunk-backed/empty. |

**3) Deterministic 12-Color Division Palette (`AdminDivisionEditor.colorRgbFor(id)`):**

| `id % 12` | Hex Returned | Name | `id % 12` | Hex Returned | Name |
|---|---|---|---|---|---|
| `0` | `"#3B82F6"` | Blue | `6` | `"#EC4899"` | Pink |
| `1` | `"#10B981"` | Emerald | `7` | `"#84CC16"` | Lime |
| `2` | `"#F59E0B"` | Amber | `8` | `"#F97316"` | Orange |
| `3` | `"#EF4444"` | Red | `9` | `"#14B8A6"` | Teal |
| `4` | `"#8B5CF6"` | Violet | `10` | `"#6366F1"` | Indigo |
| `5` | `"#06B6D4"` | Cyan | `11` | `"#EAB308"` | Yellow |

**4) `places[]` Element Fields (inside `/api/v1/admin-map`):**

| Field | JSON Type | Nullability / Omission | Exact Values / Range |
|---|---|---|---|
| `id` | `string` | Never omitted | Stringified `RoadNode.id` (e.g. `"1"`). |
| `name` | `string` | Never omitted | POI display name. |
| `x`, `y`, `z` | `integer` | Never omitted | POI block coordinates. |
| `kind` | `string` | Never omitted | `"PLACE"`, `"RESOURCE"`, `"SHOP"`, `"STATION"`, or `"AIRPORT"`. |
| `divisionId` | `integer` | Never omitted | ID of the most specific containing division (highest `levelRank`, ties broken by smallest `area`, then smallest `id`). `0` if outside every division. |
| `divisionIds` | `integer[]` | Never omitted | Full unique chain of containing division IDs + their ancestors, sorted by `(levelRank, id)`. `[]` if outside every division. |
| `address` | `object` | **Omitted if all 6 structured fields are empty** | Contains only non-empty fields from: `streetNumber`, `street`, `district`, `city`, `province`, `region`, `western`, `eastern`. |

#### Empty Dimension Example (`GET /api/v1/admin-map?dim=the_end` when unedited)

```json
{
  "version": 1,
  "generatedAt": 1764244800123,
  "world": "JoeCityWorld",
  "dimension": "minecraft:the_end",
  "empty": true,
  "bounds": { "minX": 0, "minZ": 0, "maxX": 0, "maxZ": 0 },
  "levels": [
    { "id": "REGION", "levelId": "region", "rank": 0, "count": 0 },
    { "id": "PROVINCE", "levelId": "province", "rank": 1, "count": 0 },
    { "id": "CITY", "levelId": "city", "rank": 2, "count": 0 },
    { "id": "DISTRICT", "levelId": "district", "rank": 3, "count": 0 }
  ],
  "divisions": [],
  "places": [],
  "stats": {
    "totalDivisions": 0,
    "byLevel": { "region": 0, "province": 0, "city": 0, "district": 0 },
    "totalChunks": 0,
    "places": 0
  }
}
```

#### Populated Example (`GET /api/v1/admin-map?dim=overworld`)

```json
{
  "version": 1,
  "generatedAt": 1764244800123,
  "world": "JoeCityWorld",
  "dimension": "minecraft:overworld",
  "empty": false,
  "bounds": { "minX": -256, "minZ": -256, "maxX": 512, "maxZ": 512 },
  "levels": [
    { "id": "REGION", "levelId": "region", "rank": 0, "count": 1 },
    { "id": "PROVINCE", "levelId": "province", "rank": 1, "count": 1 },
    { "id": "CITY", "levelId": "city", "rank": 2, "count": 1 },
    { "id": "DISTRICT", "levelId": "district", "rank": 3, "count": 1 }
  ],
  "divisions": [
    {
      "id": 1,
      "level": "REGION",
      "levelId": "region",
      "levelRank": 0,
      "name": "East",
      "parentId": 0,
      "ancestors": [],
      "childIds": [2],
      "fullPath": "East",
      "color": "#10B981",
      "geometryType": "polygon",
      "bounds": { "minX": -256, "minZ": -256, "maxX": 512, "maxZ": 512 },
      "center": { "x": 128, "z": 128 },
      "area": 589824.0,
      "chunkCount": 0,
      "chunks": [],
      "points": [[-256, -256], [512, -256], [512, 512], [-256, 512]]
    },
    {
      "id": 4,
      "level": "DISTRICT",
      "levelId": "district",
      "levelRank": 3,
      "name": "Central",
      "parentId": 3,
      "ancestors": [1, 2, 3],
      "childIds": [],
      "fullPath": "East > Coastal > Joe City > Central",
      "color": "#8B5CF6",
      "geometryType": "chunks",
      "bounds": { "minX": 0, "minZ": 0, "maxX": 31, "maxZ": 15 },
      "center": { "x": 15, "z": 7 },
      "area": 512.0,
      "chunkCount": 2,
      "chunks": [[0, 0], [1, 0]],
      "points": []
    }
  ],
  "places": [
    {
      "id": "1",
      "name": "Harbor Gate",
      "x": 8,
      "y": 64,
      "z": 8,
      "kind": "PLACE",
      "divisionId": 4,
      "divisionIds": [1, 2, 3, 4],
      "address": {
        "streetNumber": "12",
        "street": "Dock Rd",
        "district": "Central",
        "city": "Joe City",
        "province": "Coastal",
        "region": "East",
        "western": "12 Dock Rd, Central, Joe City, Coastal, East",
        "eastern": "East Coastal Joe City Central Dock Rd 12号"
      }
    }
  ],
  "stats": {
    "totalDivisions": 4,
    "byLevel": { "region": 1, "province": 1, "city": 1, "district": 1 },
    "totalChunks": 2,
    "places": 2
  }
}
```

---

## TypeScript Type Definitions

```ts
export type DivisionLevel = "REGION" | "PROVINCE" | "CITY" | "DISTRICT";
export type DivisionLevelId = "region" | "province" | "city" | "district";
export type RoadClassId = "HIGHWAY" | "ROAD" | "PATH" | "RAIL" | "WATER" | "ICE" | "AIR";
export type RoadNodeType = "JUNCTION" | "ENDPOINT" | "POI";
export type PlaceKindId = "PLACE" | "RESOURCE" | "SHOP" | "STATION" | "AIRPORT";
export type RoadDirectionId = "TWO_WAY" | "FORWARD" | "BACKWARD";

export interface ErrorResponse {
  error: {
    code: "BAD_REQUEST" | "UNAUTHORIZED" | "NOT_FOUND" | "METHOD_NOT_ALLOWED" | "INTERNAL_ERROR";
    message: string;
  };
}

export interface HealthResponse {
  ok: true;
  mode: "forge";
  server: "howtogo";
  formatVersion: 3;
  resolution: 512;
  roadmapVersion: 3;
  adminMapVersion: 1;
  snapshotIntervalSec: number;
  uptimeSec: number;
  minecraftVersion: string;
  worldName: string;
  liveOverlay: boolean;
  exportLandscape: boolean;
  exportRoads: boolean;
  exportDivisions: boolean;
  boundsEnabled: boolean;
  capabilities: {
    terrain: boolean;
    roadmap: boolean;
    adminMap: boolean;
  };
}

export interface DimensionsResponse {
  dimensions: Array<{
    id: string;
    shortId: string;
    slug: string;
    hasTerrain: boolean;
    hasRoadmap: boolean;
    hasDivisions: boolean;
    regionCount: number;
    nodeCount: number;
    segmentCount: number;
    placeCount: number;
    divisionCount: number;
  }>;
}

export interface RegionsIndexResponse {
  dimensionId: string;
  regions: Array<{
    rx: number;
    rz: number;
    source: "forge";
    updatedAt: string;
  }>;
}

export interface Bounds2D {
  minX: number;
  minZ: number;
  maxX: number;
  maxZ: number;
}

export interface ResolvedAddress {
  streetNumber?: string;
  street?: string;
  district?: string;
  city?: string;
  province?: string;
  region?: string;
  western?: string;
  eastern?: string;
}

export interface RoadmapResponse {
  version: 3;
  generatedAt: number;
  world: string;
  dimension: string;
  empty: boolean;
  theme: "dark" | "light";
  bounds: Bounds2D;
  classes: Array<{ id: RoadClassId; color: string; width: number }>;
  nodes: Array<{
    id: number;
    x: number;
    y: number;
    z: number;
    type: RoadNodeType;
    placeKind: PlaceKindId;
    name?: string;
  }>;
  segments: Array<{
    id: number;
    roadClass: RoadClassId;
    y: number;
    layer: number;
    from: number;
    to: number;
    direction: RoadDirectionId;
    name?: string;
    source?: string;
    points: [number, number][];
    curve?: [number, number][];
  }>;
  places: Array<{
    id: string;
    name: string;
    x: number;
    y: number;
    z: number;
    kind: PlaceKindId;
    source: string;
    tags: string[];
    favorite: boolean;
    description: string;
    descriptionTruncated: boolean;
    address?: ResolvedAddress;
  }>;
  divisions: Array<{
    id: number;
    level: DivisionLevel;
    levelId: DivisionLevelId;
    name: string;
    parentId: number;
    color: string;
    bounds: Bounds2D;
    area: number;
    chunks: [number, number][];
    points: [number, number][];
  }>;
  stats: {
    nodes: number;
    segments: number;
    places: number;
    divisions: number;
    lengthBlocks: number;
    layers: number[];
  };
}

export interface AdminMapResponse {
  version: 1;
  generatedAt: number;
  world: string;
  dimension: string;
  empty: boolean;
  bounds: Bounds2D;
  levels: Array<{
    id: DivisionLevel;
    levelId: DivisionLevelId;
    rank: 0 | 1 | 2 | 3;
    count: number;
  }>;
  divisions: Array<{
    id: number;
    level: DivisionLevel;
    levelId: DivisionLevelId;
    levelRank: 0 | 1 | 2 | 3;
    name: string;
    parentId: number;
    ancestors: number[];
    childIds: number[];
    fullPath: string;
    color: string;
    geometryType: "chunks" | "polygon" | "empty";
    bounds: Bounds2D;
    center: { x: number; z: number };
    area: number;
    chunkCount: number;
    chunks: [number, number][];
    points: [number, number][];
  }>;
  places: Array<{
    id: string;
    name: string;
    x: number;
    y: number;
    z: number;
    kind: PlaceKindId;
    divisionId: number;
    divisionIds: number[];
    address?: ResolvedAddress;
  }>;
  stats: {
    totalDivisions: number;
    byLevel: { region: number; province: number; city: number; district: number };
    totalChunks: number;
    places: number;
  };
}
```

---

## Cloudflare Worker Integration

In production, Cloudflare Workers' `fetch()` strips custom ports such as `:8788` and falls back to `:80` / `:443`.
- Expose the helper behind HTTPS/Cloudflare Tunnel on `:443` and use `fetch()`, **OR**
- Connect directly on port `8788` using `connect()` from `"cloudflare:sockets"` (matching `Histar4522/tfg-online`'s `fetchHelper`).

```ts
export interface Env {
  MC_HELPER_ORIGIN: string;
  MC_HELPER_TOKEN: string;
}

const ALLOWED_PROXY_ROUTES = [
  /^\/health$/,
  /^\/api\/v1\/dimensions$/,
  /^\/api\/v1\/regions$/,
  /^\/api\/v1\/regions\/[a-zA-Z0-9_.:-]+\/-?\d+\/-?\d+$/,
  /^\/api\/v1\/(?:roadmap|roads)(?:\/[a-zA-Z0-9_.:-]+)?$/,
  /^\/api\/v1\/(?:admin-map|divisions)(?:\/[a-zA-Z0-9_.:-]+)?$/,
];

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    if (request.method === "OPTIONS") return new Response(null, { status: 204, headers: corsHeaders() });
    if (request.method !== "GET" && request.method !== "HEAD") {
      return new Response("Method Not Allowed", { status: 405, headers: corsHeaders() });
    }
    const url = new URL(request.url);
    if (!ALLOWED_PROXY_ROUTES.some((re) => re.test(url.pathname))) {
      return new Response("Not Found", { status: 404, headers: corsHeaders() });
    }

    const cache = caches.default;
    const cacheKey = new Request(url.toString(), { method: "GET" });
    const cached = await cache.match(cacheKey);
    const clientEtag = request.headers.get("If-None-Match");
    if (cached) {
      if (clientEtag && cached.headers.get("ETag") === clientEtag) {
        return new Response(null, { status: 304, headers: cached.headers });
      }
      if (request.method === "HEAD") {
        return new Response(null, { status: cached.status, headers: cached.headers });
      }
      return cached;
    }

    const upstreamUrl = `${env.MC_HELPER_ORIGIN.replace(/\/+$/, "")}${url.pathname}${url.search}`;
    const headers = new Headers();
    if (env.MC_HELPER_TOKEN) headers.set("Authorization", `Bearer ${env.MC_HELPER_TOKEN}`);
    if (clientEtag) headers.set("If-None-Match", clientEtag);

    const resp = await fetch(upstreamUrl, { method: request.method, headers });
    const outHeaders = new Headers(resp.headers);
    for (const [k, v] of Object.entries(corsHeaders())) outHeaders.set(k, v);

    const out = new Response(request.method === "HEAD" ? null : resp.body, {
      status: resp.status,
      headers: outHeaders,
    });
    if (request.method === "GET" && resp.status === 200) {
      ctx.waitUntil(cache.put(cacheKey, out.clone()));
    }
    return out;
  },
};

function corsHeaders() {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, HEAD, OPTIONS",
    "Access-Control-Allow-Headers": "If-None-Match",
    "Access-Control-Expose-Headers": "ETag, X-HowToGo-Content-Hash",
  };
}
```

---

## Browser Client Decoding & Canvas Rendering

### Decoding `TFGT v3` (`DecompressionStream`)

```ts
export interface TfgtRegion {
  rx: number;
  rz: number;
  resolution: number;
  generatedAtSec: number;
  cover: Uint8Array;
  heightExact: Int16Array;
  waterDepth: Uint8Array;
  mapColor: Uint8Array;
  floorMapColor: Uint8Array;
}

export async function decodeTfgtV3(buffer: ArrayBuffer): Promise<TfgtRegion> {
  const view = new DataView(buffer);
  const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
  if (magic !== "TFGT") throw new Error(`Invalid TFGT magic: ${magic}`);
  const version = view.getUint8(4);
  if (version !== 3) throw new Error(`Expected TFGT v3, got v${version}`);

  const flags = view.getUint8(5);
  const resolution = view.getUint16(6, true);
  const rx = view.getInt32(8, true);
  const rz = view.getInt32(12, true);
  const generatedAtSec = view.getUint32(16, true);

  let raw = new Uint8Array(buffer, 20);
  if ((flags & 1) !== 0) {
    const stream = new Blob([raw]).stream().pipeThrough(new DecompressionStream("gzip"));
    raw = new Uint8Array(await new Response(stream).arrayBuffer());
  }

  const n = resolution * resolution;
  const cover = raw.subarray(0, n);
  const lo = raw.subarray(n, n * 2);
  const hi = raw.subarray(n * 2, n * 3);
  const waterDepth = raw.subarray(n * 3, n * 4);
  const mapColor = raw.subarray(n * 4, n * 5);
  const floorMapColor = raw.subarray(n * 5, n * 6);

  const heightExact = new Int16Array(n);
  for (let i = 0; i < n; i++) {
    heightExact[i] = ((lo[i] | (hi[i] << 8)) & 0xffff) - 64;
  }
  return { rx, rz, resolution, generatedAtSec, cover, heightExact, waterDepth, mapColor, floorMapColor };
}
```
