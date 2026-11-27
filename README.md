# HowToGo | 问道

```
始于问道，继以寻道，终以行道。问而不迷，寻而不辍，行而不止。道在问中，道在寻中，道在行中。
```

**HowToGo | 问道** is a road-network marking, transit mapping, and real-time turn-by-turn navigation mod for **Minecraft 1.20.1 (Forge 47.4.13+)**, with built-in optional server-to-client road synchronization.

问道模组为 **Minecraft 1.20.1（Forge 47.4.13+）** 提供完整的路网绘制、公共交通线路管理与实时导航系统，并内置可选的服务端路网同步功能。

---

## Requirements & Compatibility / 环境与前置

| Component / 组件 | Version / 版本 | Side / 运行端 | Notes / 说明 |
|---|---|---|---|
| **Minecraft** | `1.20.1` | Client & Server | Standalone 1.20.1 Forge port |
| **Minecraft Forge** | `47.4.13+` (`[47.4.13, 48)`) | Client & Server | Uses Java `17` |
| **Xaero's World Map** | `1.40.0+` (built against `1.47.0`) | **Client Required** / 服务端无需安装 | Bundles `xaerolib` (`1.1.0+`); renders all roads, routes, and labels |
| **Xaero's Minimap** | `26.4.2` | Optional (Client) | Enables `xaero_minimap` overlay mode & waypoint destinations |
| **Create (机械动力)** | 1.20.1 Forge | Optional (Client) | Reads train tracks and stations into the rail layer |
| **MTR (我的世界铁路)** | 3.x / 4.x | Optional (Client) | Reads stations and transit lines; see [docs/mtr-versions.md](docs/mtr-versions.md) |
| **RoadWeaver** | 1.20.1 Forge | Optional (Client) | Reads generated roads and structures |
| **MCPhone** | Optional | Optional (Client) | Adds the "HowToGo" navigator app (requires API jar at build time) |

> **Multiplayer note / 联机说明**: Network sync is completely optional (`displayTest = "IGNORE_ALL_VERSION"` and optional `howtogo:sync` channel). Clients with HowToGo can join vanilla/unmodded servers, and vanilla/clients without HowToGo are unaffected if the mod is installed on the server.

---

## Features & Controls / 功能与操作

### In-World & Screens / 游戏内界面
- **`K`** *(no screen open)* — Open the **HowToGo Main Screen** (overview map, destinations, settings, map data).
- **`/htg terminal`** — Open the **Destination Picker** with multi-strategy route previews (`Walk`, `Drive`, `Transit`, alternatives).
- **Road Labels & Categories** — Customize road label rendering (`name`, `sign`, or `mixed`) in **Settings → Appearance → Road labels** (`road_label_style`) and define custom road categories/colors in **Road categories**; see [docs/road-categories.md](docs/road-categories.md).
- **Navigation HUD & Minimap Overlay** — Choose between the built-in corner mini-map HUD (`hud`) or drawing directly onto Xaero's Minimap with a compact readout card (`xaero_minimap`) in **Settings → Navigation HUD → Map display mode**; see [docs/map-display-mode.md](docs/map-display-mode.md).
- **Web Map & Map Archives** — Serve an interactive browser map locally via `/htg webmap start`, or export/import per-world `.zip` archives via `/htg data` / `/htg export` / `/htg import`.

### Xaero's World Map Editor / 世界地图路网编辑
Open Xaero's World Map (`M`), then:
- **`R`** — Toggle **Road Editing Mode**
- **`Ctrl + Left Click`** — Navigate to cursor position (works both in and out of edit mode)
- **Left Click** — Place road vertex (`Alt` disables snapping; `Shift + Drag` moves an existing node)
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

Install the same HowToGo jar on both the **Forge 1.20.1 server** (no Xaero mods needed on the server) and **clients** to share a single authoritative road network per dimension.

### Server Setup / 服务端配置
1. Start the server once to generate `<server>/config/howtogo/server/` and `<server>/config/howtogo-common.toml`.
2. Place per-dimension road JSON files into `<server>/config/howtogo/server/`:
   - Overworld: `minecraft_overworld.json` (or `server_network.json`)
   - Nether: `minecraft_the_nether.json` (or `server_network.minecraft_the_nether.json`)
   - End: `minecraft_the_end.json` (or `server_network.minecraft_the_end.json`)
   - Custom dimensions: `<namespace>_<path>.json`, or map dimension IDs explicitly in `<server>/config/howtogo/server/dimensions.json` (e.g. `{ "minecraft:overworld": "main.json" }`).
3. The server polls `<server>/config/howtogo/server/` every `poll_interval_seconds` (default `5` seconds) and pushes updated manifests automatically to connected HowToGo clients.

### Client Behavior & In-Game OP Editing / 客户端与管理员热更新
- **Automatic sync**: Joining a server (or changing dimensions) automatically downloads and applies that dimension's server road network. Pre-existing local files are backed up once to `<dimension>.json.local.bak`. Singleplayer worlds are never auto-overwritten.
- **Edit & upload in-game (OPs)**:
  1. `/htg sync pause` — Pause auto-sync so your edits aren't overwritten while drawing.
  2. Edit roads in the current dimension on Xaero's World Map (`R`).
  3. `/htg sync upload` — Upload your current dimension's network to the server (creates a `.bak` backup on the server and pushes updates to all online players).
  4. `/htg sync pull` — Resume automatic sync.

---

## Website HTTPS Export (Cloudflare) / 网站 HTTPS 定时导出（Cloudflare）

For hosting a public web map on **Cloudflare Pages / Workers KV**, the Forge server can automatically push incremental `512×512` terrain PNG tiles (`1 px = 1 block`) and dimension `roads.json` + `manifest.json` over **HTTPS** every **2 hours** (`interval_minutes = 120`):

- Configure `[web_export]` in `config/howtogo-common.toml` (`enabled = true`, `endpoint_url`, `auth_token`).
- Use `/htgexport status`, `/htgexport now`, or `/htgexport full` on the server / with OP permissions.
- Shareable interactive API page (open locally or host on Cloudflare Pages): [docs/web-export-api.html](docs/web-export-api.html).
- Markdown setup guide, ready-to-deploy **Cloudflare Worker (`worker.js`) + KV** backend, and Canvas rendering snippet: see [docs/cloudflare-web-export.md](docs/cloudflare-web-export.md).

---

## Commands / 指令参考

Client commands under `/howtogo` (alias `/htg`):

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

Server OP command:
- `/htgexport [status|now|full]` — Inspect status or trigger an immediate incremental/full HTTPS web export / 查看状态或手动触发服务端 HTTPS 地图导出。

---

## Configuration & Data Paths / 配置文件与数据路径

- **Client config**: `config/howtogo-client.toml` (colors, HUD mode, road label style, routing tolerances, Web Map port, integrations)
- **Common / Server sync & web export config**: `config/howtogo-common.toml`
  - `sync.enabled` (default `true`), `sync.poll_interval_seconds` (default `5`), `sync.upload_permission_level` (default `2`), `sync.max_network_bytes` (default `8388608`)
  - `web_export.enabled` (default `false`), `web_export.endpoint_url`, `web_export.auth_token`, `web_export.interval_minutes` (default `120`), `web_export.dimensions`, `web_export.export_landscape` / `export_roads`, `web_export.max_tile_radius_regions`
- **Client world & dimension data**: `config/howtogo/<world>/<dimension>.json`
- **Server sync & export state**: `config/howtogo/server/` (`web_export_state.json`)

---

## Building from Source / 从源码构建

This repository uses **ModDevGradle (`net.neoforged.moddev.legacyforge`)** with a **Java 17** toolchain:

```powershell
.\gradlew.bat build
```

- Output jar: `build/libs/howtogo-forge-1.20.1-<mod_version>+1.20.1.jar` (SRG-reobfuscated via `reobfJar`).
- Dependencies for Xaero's World Map (`1.47.0`) and Xaero's Minimap (`26.4.2`) resolve automatically from Modrinth Maven via [gradle.properties](gradle.properties), or can be overridden locally in `libs/` (see [libs/README.md](libs/README.md)).

---

## License & Credits / 许可与鸣谢

- **License**: MIT — see [LICENSE](LICENSE).
- **Authors**: DongSZ, mc506lw, moshushi_mjs (built-in server sync design inspired by `HowToGo_Connect`).
- Minecraft and Xaero's World Map / Minimap are proprietary software; their jars are referenced strictly as `modCompileOnly` during build and are **not** bundled or redistributed with this mod.
