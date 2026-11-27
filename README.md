# HowToGo | 问道 *(1.20.1 Forge Server & Web Edition Fork)*

```
始于问道，继以寻道，终以行道。问而不迷，寻而不辍，行而不止。道在问中，道在寻中，道在行中。
```

> **Fork Notice / 分支说明**
>
> **This repository (`freepcjoe2/howtogo`) is an independent, substantially diverged fork** of the original upstream [Dong-awa/howtogo](https://github.com/Dong-awa/howtogo) project.
>
> It has been rebuilt specifically as a standalone **Minecraft 1.20.1 (Forge 47.4.13+)** codebase with built-in server road synchronization, scheduled HTTPS terrain & road export for Cloudflare Workers KV, partial-map filtering, and grid-city road editing changes that are **not present in upstream**. Please report bugs, compatibility issues, or feature requests for this fork here rather than to the upstream repository.
>
> **本仓库（`freepcjoe2/howtogo`）是原版 [Dong-awa/howtogo](https://github.com/Dong-awa/howtogo) 的独立衍生分支，代码结构与功能已大幅修改：** 移除了多版本构建，专注于 **Minecraft 1.20.1（Forge 47.4.13+）**，并内置了服务端路网同步、面向 Cloudflare Workers KV 的 HTTPS 地图/地形定时导出、局部区域导出过滤以及网格道路分组与单段删除功能。有关本分支的问题请直接在本仓库反馈，请勿提交给原版作者。

---

## What Makes This Fork Different / 本分支与原版的主要差异

1. **Standalone Minecraft 1.20.1 Forge `47.4.13+` Port** — Drops Stonecutter / Fabric / NeoForge multi-loader complexity for a clean single-target LegacyForge (`net.neoforged.moddev.legacyforge`) Java 17 project.
2. **Updated Xaero Compatibility** — Built directly against **Xaero's World Map `1.47.0`** and **Xaero's Minimap `26.4.2`**.
3. **Built-in Optional Server-to-Client Road Sync (`[sync]`)** — Dedicated-server-safe `howtogo:sync` channel (with `IGNORE_ALL_VERSION` so vanilla/unmodded clients and servers stay unaffected), automatic hot-reload from `config/howtogo/server/`, and in-game OP upload via `/htg sync upload`.
4. **Scheduled HTTPS Landscape & Roadmap Export (`[web_export]`)** — Reads world `.mca` regions strictly read-only on a background thread every 2 hours (`interval_minutes = 120`), renders shaded `512×512` RGBA PNG terrain tiles (`1 px = 1 block`, Nether ceiling aware), packages `RoadMapSnapshot` JSON, and pushes deltas over HTTPS to **Cloudflare Workers KV** (with optional block bounding-box clipping `bounds_*` and road-proximity tile filtering `only_regions_near_roads`).
5. **Grid-City Road Editor Upgrades** — Manual **`roadId`** grouping (`J` join / `U` split) so perpendicular grid roads don't merge or break accidentally, plus direct **single-segment deletion** (`Delete` / `Shift + Delete`) without deleting junction dots.

---

## Requirements & Compatibility / 环境与前置

| Component / 组件 | Version / 版本 | Side / 运行端 | Notes / 说明 |
|---|---|---|---|
| **Minecraft** | `1.20.1` | Client & Server | Standalone 1.20.1 Forge fork |
| **Minecraft Forge** | `47.4.13+` (`[47.4.13, 48)`) | Client & Server | Requires Java `17` |
| **Xaero's World Map** | `1.40.0+` (built against `1.47.0`) | **Client Required** / 服务端无需安装 | Bundles `xaerolib` (`1.1.0+`); renders roads, routes, and labels |
| **Xaero's Minimap** | `26.4.2` | Optional (Client) | Enables `xaero_minimap` overlay mode & waypoint destinations |
| **Create (机械动力)** | 1.20.1 Forge | Optional (Client) | Reads train tracks and stations into the rail layer |
| **MTR (我的世界铁路)** | 3.x / 4.x | Optional (Client) | Reads stations and transit lines; see [docs/mtr-versions.md](docs/mtr-versions.md) |
| **RoadWeaver** | 1.20.1 Forge | Optional (Client) | Reads generated roads and structures |
| **MCPhone** | Optional | Optional (Client) | Adds the "HowToGo" navigator app (requires API jar at build time) |

> **Multiplayer Compatibility / 联机兼容性**: Installing HowToGo on a server never breaks unmodded clients, and clients with HowToGo can join vanilla servers (`displayTest = "IGNORE_ALL_VERSION"` and optional `howtogo:sync` channel).

---

## Features & Controls / 功能与操作

### In-World & Screens / 游戏内界面
- **`K`** *(no screen open)* — Open the **HowToGo Main Screen** (overview map, destinations, settings, map data).
- **`/htg terminal`** — Open the **Destination Picker** with multi-strategy route previews (`Walk`, `Drive`, `Transit`, alternatives).
- **Road Labels & Categories** — Customize road label rendering (`name`, `sign`, or `mixed`) in **Settings → Appearance → Road labels** (`road_label_style`) and define custom road categories/colors in **Road categories**; see [docs/road-categories.md](docs/road-categories.md).
- **Navigation HUD & Minimap Overlay** — Choose between the built-in corner mini-map HUD (`hud`) or drawing directly onto Xaero's Minimap (`xaero_minimap`); see [docs/map-display-mode.md](docs/map-display-mode.md).
- **Local Web Map & Archives** — Serve an interactive local browser map via `/htg webmap start`, or export/import per-world `.zip` archives via `/htg data` / `/htg export` / `/htg import`.

### Xaero's World Map Editor / 世界地图路网编辑
Open Xaero's World Map (`M`), then:
- **`R`** — Toggle **Road Editing Mode**
- **`Ctrl + Left Click`** — Navigate to cursor position (works both in and out of edit mode)
- **Left Click** — Place road vertex (`Alt` disables snapping; `Shift + Drag` moves an existing dot)
- **Right Click** — Finish current road (`Right Drag` pans map when not drawing; `Shift + Right Click` multi-selects)
- **`N`** — Edit selected road's name, storey, category, number, and direction
- **`P`** — Place or edit a landmark / POI / station
- **`O`** / **`B`** — Cycle one-way direction / toggle road closed
- **`J`** / **`U`** — Join selected segments into one road (`roadId`) / split a road or segment into separate roads
- **`,` / `.`** — Cycle active road class (`highway`, `road`, `path`, `rail`, `water`, `ice`)
- **`-` / `=`** — Step active storey layer down / up
- **`L`** — Open the Transit Line editor
- **`Delete` / `Backspace`** — Delete selection or hovered segment (`Shift + Delete` deletes only one segment)
- **`Ctrl + Z` / `Ctrl + Y`** — Undo / Redo

---

## Built-in Server Road Sync / 内置服务端路网同步

Install the same HowToGo jar on both the **Forge 1.20.1 server** (no Xaero mods needed on the server) and **clients** to share a single authoritative road network per dimension:

1. Start the server once to generate `<server>/config/howtogo/server/` and `<server>/config/howtogo-common.toml`.
2. Drop per-dimension JSON files (`minecraft_overworld.json`, `minecraft_the_nether.json`, `minecraft_the_end.json`, or mapped via `dimensions.json`) into `<server>/config/howtogo/server/`, or upload in-game as an OP:
   - `/htg sync pause` → edit roads on Xaero's World Map (`R`) → `/htg sync upload` → `/htg sync pull`.
3. Clients joining the server auto-download and apply updated dimensions (creating a one-time `.local.bak` backup of any pre-existing local file; singleplayer worlds are never auto-overwritten).

---

## Website HTTPS Export (Cloudflare Workers KV) / 网站 HTTPS 定时导出

To display both **world terrain** (`512×512` RGBA PNG tiles, `1 px = 1 block`) and **HowToGo road networks** (`roads.json` + `manifest.json`) on a **Cloudflare Pages / Workers KV** website:

- Enable `[web_export]` in `config/howtogo-common.toml` (`enabled = true`, `endpoint_url`, `auth_token`, `interval_minutes = 120`).
- **Partial-map syncing**:
  - `bounds_enabled = true` + `bounds_min_x` / `bounds_max_x` / `bounds_min_z` / `bounds_max_z` — clips terrain pixels at region edges and filters `roads.json` segments/POIs to the configured box.
  - `only_regions_near_roads = true` + `road_tile_padding_regions` — exports only terrain regions near drawn roads/POIs.
  - `max_tile_radius_regions` — limits tile radius around `(0, 0)`.
- Trigger or inspect exports anytime with `/htgexport status`, `/htgexport now`, or `/htgexport full`.
- **Full API reference, Cloudflare Worker (`worker.js` + `wrangler.toml`) KV setup, and Canvas overlay snippet**:
  - Markdown (best for reading on GitHub): [docs/cloudflare-web-export.md](docs/cloudflare-web-export.md)
  - Standalone offline HTML API page: [docs/web-export-api.html](docs/web-export-api.html)

---

## Commands / 指令参考

### Client Commands (`/howtogo` or `/htg`)
| Command | Description / 说明 |
|---|---|
| `/htg` | Show command usage / 显示帮助 |
| `/htg terminal` | Open destination picker / 打开导航终端 |
| `/htg stop` | Stop current navigation / 结束当前导航 |
| `/htg mode [walk\|drive\|transit]` | Switch or cycle travel mode / 切换出行方式 |
| `/htg data` | Open map export/import screen / 打开地图存档界面 |
| `/htg export` | Export current world's map archive / 导出地图压缩包 |
| `/htg import [archive]` | Inspect and import a map archive / 导入地图压缩包 |
| `/htg webmap [start\|stop\|status]` | Control the local browser web map / 控制本地浏览器地图 |
| `/htg sync [status\|pull\|pause\|upload]` | View sync status, pull, pause, or upload roads / 服务端同步控制 |
| `/htg selftest` | Run built-in self-checks on the open world / 运行内置自检 |

### Server OP Command (`/htgexport`)
- `/htgexport [status|now|full]` — Check status, run an incremental HTTPS export, or force a full re-upload / 查看导出状态或立即触发增量/全量 HTTPS 导出。

---

## Configuration & Data Paths / 配置文件与数据路径

- **Client config**: `config/howtogo-client.toml` (colors, HUD mode, road label style, routing tolerances, local Web Map port, mod integrations)
- **Common / Server config**: `config/howtogo-common.toml`
  - `[sync]`: `enabled`, `poll_interval_seconds`, `upload_permission_level`, `max_network_bytes`
  - `[web_export]`: `enabled`, `endpoint_url`, `allow_insecure_http`, `auth_token`, `interval_minutes`, `startup_delay_seconds`, `dimensions`, `export_landscape`, `export_roads`, `max_tile_radius_regions`, `bounds_enabled`, `bounds_min_x/max_x/min_z/max_z`, `only_regions_near_roads`, `road_tile_padding_regions`, `request_timeout_seconds`, `command_permission_level`
- **Client world & dimension data**: `config/howtogo/<world>/<dimension>.json`
- **Server sync & export cache**: `config/howtogo/server/` (`web_export_state.json`)

---

## Building from Source / 从源码构建

This repository uses **ModDevGradle (`net.neoforged.moddev.legacyforge`)** with a **Java 17** toolchain:

```powershell
.\gradlew.bat build
```

- Output jar: `build/libs/howtogo-forge-1.20.1-<mod_version>+1.20.1.jar` (SRG-reobfuscated via `reobfJar`).
- Xaero's World Map (`1.47.0`) and Xaero's Minimap (`26.4.2`) resolve from Modrinth Maven via [gradle.properties](gradle.properties), or can be overridden locally in `libs/` (see [libs/README.md](libs/README.md)).

---

## License & Credits / 许可与鸣谢

- **License**: MIT — see [LICENSE](LICENSE).
- **Upstream & Credits**: Diverged fork maintained at `freepcjoe2/howtogo`. Original HowToGo mod by **DongSZ** and **mc506lw** ([Dong-awa/howtogo](https://github.com/Dong-awa/howtogo)); server road-sync concept inspired by **moshushi_mjs** (`HowToGo_Connect`).
- Minecraft and Xaero's World Map / Minimap are proprietary software; their jars are referenced strictly as `modCompileOnly` during build and are **not** bundled or redistributed with this mod.
