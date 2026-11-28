# Joe City How To Go *(1.20.1 Forge Server & Web Edition Fork)*

**English** | [简体中文](README_zh.md)

```
始于问道，继以寻道，终以行道。问而不迷，寻而不辍，行而不止。道在问中，道在寻中，道在行中。
```

> **Fork Notice**
>
> **Joe City How To Go (`freepcjoe2/howtogo`) is an independent, substantially diverged fork** of the original upstream [Dong-awa/howtogo](https://github.com/Dong-awa/howtogo) project.
>
> It has been rebuilt as a standalone **Minecraft 1.20.1 (Forge 47.1.0+)** codebase tailored for **TerraFirmaGreg-Modern (TFG)** and modpack servers, with built-in server road synchronization, scheduled HTTPS terrain & road export for Cloudflare D1, partial-map filtering, Walk boat routing over `WATER`, and grid-city road editing upgrades that are **not present in upstream**. Please report issues or pull requests for this fork here rather than to the upstream repository.

---

## What Makes This Fork Different

1. **Standalone Minecraft 1.20.1 Forge `47.1.0+` Port** — Drops Stonecutter / Fabric / NeoForge multi-loader complexity (as well as unused MTR, RoadWeaver, and MCPhone integrations) for a clean single-target LegacyForge (`net.neoforged.moddev.legacyforge`) Java 17 project.
2. **Updated Xaero Compatibility** — Built directly against **Xaero's World Map `1.47.0`** and **Xaero's Minimap `26.4.2`**.
3. **TerraFirmaGreg-Modern (TFG) Ready** — Supports **Create + Create: Steam 'n' Rails** (`#create:tracks`, `railways:track_*`, `railways:track_station`), recognizes **TerraFirmaCraft** water fluids (`tfc:fluid/salt_water`, `spring_water`, `river_water`) in web-map tile rendering, and exports/syncs custom dimensions (`beneath:the_beneath`, `ad_astra:*`) by default (`dimensions = []`).
4. **Built-in Optional Server-to-Client Road Sync (`[sync]`)** — Dedicated-server-safe `howtogo:sync` channel (with `IGNORE_ALL_VERSION` so vanilla/unmodded clients and servers stay unaffected), automatic client download from `config/howtogo/server/`, and OP-only manual upload via `/htg upload`.
5. **Unified Embedded HTTP Map Export (`[web_export]` + Merged `tfg-online/helper`)** — Embeds a zero-dependency pull HTTP server (port `8788`, Bearer auth, `ETag`/`304`, CORS, 2-hour `<world>/tfgonline-cache` pre-bake) serving compact gzipped `512×512` **`TFGT v3`** terrain snapshots (`.mca` + live non-generating loaded chunks, Nether ceiling & TFC water depth aware), **Roadmap** (`RoadMapSnapshot` v3 JSON), and **Administration Map** (`admin-map` v1 hierarchy + chunk/polygon boundaries + resolved POI addresses) — 100% compatible with `Histar4522/tfg-online` Cloudflare Workers and partial-map bounds filtering (`bounds_*`, `only_regions_near_roads`).
6. **Grid-City Editor & Boat Routing Upgrades** — Manual **`roadId`** grouping (`J` join / `U` split) for grid cities, direct **single-segment deletion** (`Delete` / `Shift + Delete`) without deleting junction dots, and **`RoadClass.WATER` boat routing** enabled in **Walk** mode without requiring Transit Lines (with `Drive` mode removed as TFG has no cars).

---

## Requirements & Compatibility

| Component | Version | Side | Notes |
|---|---|---|---|
| **Minecraft** | `1.20.1` | Client & Server | Standalone 1.20.1 Forge fork (TerraFirmaGreg-Modern compatible) |
| **Minecraft Forge** | `47.1.0+` (`[47.1.0, 48)`) | Client & Server | Requires Java `17` |
| **Xaero's World Map** | `1.40.0+` (built against `1.47.0`) | **Client Required** | Bundles `xaerolib` (`1.1.0+`); renders roads, routes, and labels; not needed on server |
| **Xaero's Minimap** | `26.4.2` | Optional (Client) | Enables `xaero_minimap` overlay mode & waypoint destinations |
| **Create / Steam 'n' Rails** | 1.20.1 Forge | Optional (Client) | Reads `#create:tracks`, `railways:track_*`, and stations (`create:track_station`, `railways:track_station`) into the rail layer |

> **Multiplayer Compatibility**: Installing Joe City How To Go on a server never breaks unmodded clients, and clients with Joe City How To Go can join vanilla servers (`displayTest = "IGNORE_ALL_VERSION"` and optional `howtogo:sync` channel).

---

## Features & Controls

### In-World & Screens
- **`K`** *(no screen open)* or **`/htg terminal`** — Open the **Destination Picker** directly for searching destinations, comparing unified routes across roads, waterways (`WATER`), ice roads (`ICE`), airways (`AIR`), and explicit Transit Lines configured in the `L` editor, with a top-right **Main screen** button to access the overview map, settings, map archives, and self-test.
- **Road Labels & Categories** — Customize road label rendering (`name`, `sign`, or `mixed`) in **Settings → Appearance → Road labels** (`road_label_style`) and define custom road categories/colors in **Road categories**; see [docs/road-categories.md](docs/road-categories.md).
- **Administrative Divisions & Real-Life Addresses** — Define hierarchical zones (`Region` > `Province` > `City` > `District`) via the homepage **Divisions** button (**Main screen → Divisions**), **Settings → Administrative divisions**, or `/htg divisions` — open **Chunk map** directly on **Xaero's World Map** (or the **Edit divisions** switch in Xaero's map filter panel) to create/edit/delete zones (`+ New` / `Edit` with searchable parent assignment), paint (`1×1`, `3×3`, `5×5` brush) or **Box**-select 16×16 chunks clipped to parent bounds with undo (`Ctrl+Z`) over terrain, roads, and places — assign per-POI street numbers or overrides (with 1-click **Auto** reset) in Place Details, and search POIs by free-text, comma (`128 Main St, Central, Capital`), hierarchy (`East > North > Capital`), or scoped prefixes (`city:`, `district:`, `street:`, `no:`) — switchable right next to the Destination Picker search box.
- **Voice & Text-to-Speech (TTS)** — Configure spoken turn-by-turn guidance and test your OS speech engine in **Settings → Voice & Text-to-Speech (TTS)** or via `/htg tts [on|off|test]`.
- **Navigation HUD & Minimap Overlay** — Defaults to drawing routes and turn prompts directly onto **Xaero's Minimap** (`xaero_minimap`, falling back automatically to the built-in corner `hud` panel if absent; configurable in **Settings → Navigation HUD** including HUD map size/zoom and GUI map scale); see [docs/map-display-mode.md](docs/map-display-mode.md).
- **Map Archives** — Export or import per-world `.zip` archives via `/htg data` / `/htg export` / `/htg import`.

### Xaero's World Map Editor
Open Xaero's World Map (`M`), then click **Edit roads** beside **Edit divisions** in the map filter panel (or press **`R`**) to toggle **Road Editing Mode**:

#### Mouse Controls (Left & Right Click)
- **Outside Edit Mode (`R` off)**: Normal Xaero map panning and right-click menus stay active; **`Ctrl + Left Click`** starts navigation to the cursor position.
- **Left Click (Edit Mode `R`)**:
  - **Left Click** — Place a road point or continue drawing; snaps to existing dots/segments (splits a segment when clicked on one). Hold **`Alt`** to disable snapping.
  - **`Ctrl + Left Click`** — Navigate to cursor position.
  - **`Shift + Left Drag` *(on a dot)*** — Move an existing dot/node (connected road endpoints & transit stops move with it).
  - **`Shift + Left Click` *(on a road)*** — Select the whole road (or Create rail line); **double `Shift + Left Click`** selects only that single segment; clicking empty space clears selection.
- **Right Click (Edit Mode `R`)**:
  - **Right Click *(while drawing)*** — Finish the current road.
  - **Right Click *(not drawing)*** — Clear current selection (Xaero's right-click menu is suppressed while editing).
  - **Right Drag *(not drawing)*** — Pan the map (replaces left-drag panning while editing).
  - **`Shift + Right Click` *(not drawing, on a road)*** — Toggle a road in/out of multi-selection; **double `Shift + Right Click`** toggles only that single segment.

#### Keyboard Shortcuts
- **`R`** — Toggle **Road Editing Mode**
- **`N`** — Edit selected road's name, storey, category, number, and direction
- **`P`** — Place or edit a landmark / POI / station / airport
- **`O`** / **`B`** — Cycle one-way direction / toggle road closed
- **`J`** / **`U`** — Join selected segments into one road (`roadId`) / split a road or segment into separate roads
- **`,` / `.`** — Cycle active road class (`highway`, `road`, `path`, `rail`, `water`, `ice`, `air`)
- **`-` / `=`** — Step active storey layer down / up
- **`L`** — Open the Transit Line editor
- **`Delete` / `Backspace`** — Delete selection or hovered segment (`Shift + Delete` deletes only one segment)
- **`Ctrl + Z` / `Ctrl + Y`** — Undo / Redo

---

## Built-in Server Road Sync

Install the same Joe City How To Go jar on both the **Forge 1.20.1 server** (no Xaero mods needed on the server) and **clients** to share a single authoritative road network per dimension:

1. Start the server once to generate `<server>/config/howtogo/server/` and `<server>/config/howtogo-common.toml`.
2. Clients joining the server or switching dimensions **automatically download** and apply updated server road networks (creating a one-time `.local.bak` backup of any pre-existing local file; singleplayer worlds are never auto-overwritten).
3. Pushing changes back to the server is **manual-only and requires OP permission** (`upload_permission_level`, default `2`):
   - Drop per-dimension JSON files (`minecraft_overworld.json`, `minecraft_the_nether.json`, `minecraft_the_end.json`, or mapped via `dimensions.json`) into `<server>/config/howtogo/server/`, or edit roads on Xaero's World Map (`R`) and run `/htg upload` to push the current dimension to the server and broadcast it to all online clients (local edits are never auto-pushed).

---

## Unified Web Export HTTP API (`TFGT v3` + Roadmap + Administration Map) *(v0.4.3)*

HowToGo merges `Histar4522/tfg-online/helper` into an embedded pull-based HTTP server inside the Forge server (`config/howtogo-common.toml` `[web_export]` or `TFG_HELPER_*` env vars), exposing:

- **`GET /health`**, **`GET /api/v1/dimensions`** — Server readiness, capabilities, and dimension summaries.
- **Terrain (`TFGT v3`)**: **`GET /api/v1/regions?dim=<dim>`**, **`GET /api/v1/regions/:dim/:rx/:rz`** — Gzipped `512×512` (`1 px = 1 block`) 6-plane terrain binaries (`cover`, exact Y, `waterDepth`, `MapColor`, seabed `floorMapColor`) with live loaded-chunk overlay and `ETag`/`304`.
- **Roadmap**: **`GET /api/v1/roadmap?dim=<dim>`** *(or `/api/v1/roads`)* — Full `RoadMapSnapshot` v3 semi-vector roads, classes, graph nodes, and POIs with resolved addresses.
- **Administration Map**: **`GET /api/v1/admin-map?dim=<dim>`** *(or `/api/v1/divisions`)* — Full `Region > Province > City > District` hierarchy, ancestor/child links, chunk & polygon geometry, colors, and POI-to-division bindings.
- **Partial-map filtering**: `bounds_enabled` + `bounds_min_x/max_x/min_z/max_z`, `only_regions_near_roads` + `road_tile_padding_regions`, and `max_tile_radius_regions`.
- Trigger snapshots or manage the HTTP listener anytime with `/htgexport [status|refresh|now|full|start|stop]` or `/tfghelper [status|refresh]`.
- **Full API reference, `TFGT v3` binary spec, Cloudflare Worker pull proxy (`cloudflare:sockets` note), and Canvas rendering guide**:
  - Markdown (best for reading on GitHub): [docs/cloudflare-web-export.md](docs/cloudflare-web-export.md)
  - Standalone offline HTML API page: [docs/web-export-api.html](docs/web-export-api.html)

---

## Commands

### Client Commands (`/howtogo` or `/htg`)
| Command | Description |
|---|---|
| `/htg` | Show command usage |
| `/htg terminal` | Open destination picker |
| `/htg stop` | Stop current navigation |
| `/htg data` | Open map export/import screen |
| `/htg export` | Export current world's map archive |
| `/htg import [archive]` | Inspect and import a map archive |
| `/htg upload` | Upload the current dimension's roads to the server (OP only) |
| `/htg sync [status]` | View server road sync status |
| `/htg divisions` | Open the administrative divisions manager & interactive chunk map (`Region` / `Province` / `City` / `District`) |
| `/htg division [list\|here\|add\|remove]` | Inspect, query, or edit administrative divisions in chat |
| `/htg tts [on\|off\|test]` | Toggle or test text-to-speech (TTS) navigation announcements |
| `/htg selftest` | Run built-in self-checks on the open world |

### Server OP Commands (`/htgexport`, `/tfghelper`)
- `/htgexport [status|refresh|now|full|start|stop]` — Inspect status, rebuild `TFGT v3` / roadmap / admin-map caches, or start/stop the HTTP server.
- `/tfghelper [status|refresh]` — Compatible TFG Online Helper command aliases.

---

## Configuration & Data Paths

- **Client config**: `config/howtogo-client.toml` (colors, HUD mode/size/zoom, GUI map scale, road label style, routing tolerances, mod integrations)
- **Common / Server config**: `config/howtogo-common.toml`
  - `[sync]`: `enabled`, `poll_interval_seconds`, `upload_permission_level`, `max_network_bytes`
  - `[web_export]`: `enabled`, `bind_address`, `port`, `auth_token`, `cache_ttl_seconds`, `snapshot_interval_seconds`, `snapshot_dimensions`, `include_live_loaded_chunks`, `dimensions`, `export_landscape`, `export_roads`, `export_divisions`, `max_tile_radius_regions`, `bounds_enabled`, `bounds_min_x/max_x/min_z/max_z`, `only_regions_near_roads`, `road_tile_padding_regions`, `command_permission_level` *(overridable via `TFG_HELPER_*` env vars)*
- **Client world & dimension data**: `config/howtogo/<world>/<dimension>.json`
- **Server sync & snapshot cache**: `config/howtogo/server/` and `<world>/tfgonline-cache/`

---

## Building from Source

This repository uses **ModDevGradle (`net.neoforged.moddev.legacyforge`)** with a **Java 17** toolchain:

```powershell
.\gradlew.bat build
```

- Output jar: `build/libs/howtogo-forge-1.20.1-<mod_version>+1.20.1.jar` (SRG-reobfuscated via `reobfJar`).
- Xaero's World Map (`1.47.0`) and Xaero's Minimap (`26.4.2`) resolve from Modrinth Maven via [gradle.properties](gradle.properties), or can be overridden locally in `libs/` (see [libs/README.md](libs/README.md)).

---

## License & Credits

- **License**: MIT — see [LICENSE](LICENSE).
- **Upstream & Credits**: **Joe City How To Go** is a diverged fork maintained at `freepcjoe2/howtogo`. Original HowToGo mod by **DongSZ** and **mc506lw** ([Dong-awa/howtogo](https://github.com/Dong-awa/howtogo)); server road-sync concept inspired by **moshushi_mjs** (`HowToGo_Connect`).
- Minecraft and Xaero's World Map / Minimap are proprietary software; their jars are referenced strictly as `modCompileOnly` during build and are **not** bundled or redistributed with this mod.
