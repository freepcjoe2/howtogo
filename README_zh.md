# Joe City How To Go *(1.20.1 Forge 服务端与网页地图独立分支)*

[English](README.md) | **简体中文**

```
始于问道，继以寻道，终以行道。问而不迷，寻而不辍，行而不止。道在问中，道在寻中，道在行中。
```

> **分支说明 / Fork Notice**
>
> **Joe City How To Go（`freepcjoe2/howtogo`）是原版 问道（[Dong-awa/howtogo](https://github.com/Dong-awa/howtogo)）的独立衍生分支，代码结构与功能已大幅重构。**
>
> 本分支专注于 **Minecraft 1.20.1（Forge 47.1.0+）** 单版本实现并适配 **TerraFirmaGreg-Modern（TFG）** 整合包：移除了多版本与多加载器构建以及未使用的 MTR / RoadWeaver / MCPhone 联动与驾车模式（`Drive`），新增了原版所没有的服务端路网同步、面向 Cloudflare D1 的 HTTPS 地形与路网定时导出、局部区域导出过滤、步行模式水路（`WATER`）船运寻路以及网格道路编辑增强。**有关本分支的任何问题请直接在本仓库提交反馈，请勿向原版仓库反馈。**

---

## 本分支与原版的主要差异

1. **独立的 Minecraft 1.20.1 Forge `47.1.0+` 工程** — 移除了 Stonecutter / Fabric / NeoForge 多端结构及 MTR / RoadWeaver / MCPhone 联动，改为纯 LegacyForge（`net.neoforged.moddev.legacyforge`）Java 17 单体工程。
2. **新版 Xaero 模组兼容** — 直接基于 **Xaero's World Map `1.47.0`** 与 **Xaero's Minimap `26.4.2`** 构建与适配。
3. **适配 TerraFirmaGreg-Modern（TFG）** — 支持 **Create + Create: Steam 'n' Rails** 轨道与车站（`#create:tracks`、`railways:track_*`、`railways:track_station`），网页地图导出支持 **TerraFirmaCraft** 各类水体（`tfc:fluid/salt_water`、`spring_water`、`river_water`），且默认导出所有已加载维度（`dimensions = []`，含 `beneath:the_beneath` 与 `ad_astra:*`）。
4. **内置可选的服务端路网同步（`[sync]`）** — 提供纯服务端安全的 `howtogo:sync` 通道（配合 `IGNORE_ALL_VERSION`，原版或未装本模组的客户端/服务端均可正常联机互不干扰），客户端自动从 `config/howtogo/server/` 下载更新，并支持管理员通过 `/htg upload` 手动上传。
5. **内置拉取式 HTTP 地图导出 API（`[web_export]`，融合 `tfg-online/helper`）** — 直接在 Forge 服务端运行零依赖内嵌 HTTP 服务器（默认端口 `8788`，支持 Bearer 鉴权、`ETag`/`304`、CORS、2 小时 `<world>/tfgonline-cache` 预烘焙及在线区块实时叠加），统一提供 **`TFGT v3`** 压缩地形（`512×512`，支持 TFC 水深与下界岩顶层识别）、**Roadmap 路网与解析地址**（`RoadMapSnapshot` v3 JSON）以及 **行政区划地图（Administration Map v1）**，完全兼容 `Histar4522/tfg-online` Worker，并支持坐标范围裁剪（`bounds_*`）与仅导出道路周边区域（`only_regions_near_roads`）。
6. **网格道路编辑与水路寻路增强** — 新增手动道路分组 `roadId`（`J` 合并 / `U` 拆分），解决网格城市十字路口误连或误拆问题；新增**直接删除单条路段**（`Delete` / `Shift + Delete` 无需删节点）；放开 **步行（Walk）** 模式直接沿水路（`WATER`）行船寻路（无需额外建立公交线路），并移除了整合包不适用的驾车（`Drive`）模式。

---

## 环境与前置要求

| 组件 | 版本要求 | 运行端 | 说明 |
|---|---|---|---|
| **Minecraft** | `1.20.1` | 客户端 & 服务端 | 独立 1.20.1 Forge 分支（适配 TerraFirmaGreg-Modern） |
| **Minecraft Forge** | `47.1.0+`（`[47.1.0, 48)`） | 客户端 & 服务端 | 需使用 Java `17` |
| **Xaero's World Map** | `1.40.0+`（基于 `1.47.0` 构建） | **客户端必需** | 附带 `xaerolib`（`1.1.0+`）；负责绘制路网、路线与标注；服务端无需安装 |
| **Xaero's Minimap** | `26.4.2` | 可选（客户端） | 启用小地图覆盖层模式与路径点目的地读取 |
| **Create / Steam 'n' Rails** | 1.20.1 Forge | 可选（客户端） | 自动匹配 `#create:tracks`、`railways:track_*` 与车站（`create:track_station`、`railways:track_station`）至铁路图层 |

> **联机兼容性**：服务端安装本模组不会影响未安装本模组的客户端加入；客户端安装本模组也可正常进入原版或未装本模组的服务器（`displayTest = "IGNORE_ALL_VERSION"`，网络通道设为可选）。

---

## 功能与操作说明

### 游戏内界面与功能
- **`K`** *(未打开任何界面时)* 或 **`/htg terminal`** — 直接打开 **目的地选择终端**，自动综合规划道路、水路（`WATER`）、冰道（`ICE`）、航线（`AIR`）与 `L` 编辑器中配置的公共交通线路并提供备选路线对比；右上角配有 **主界面** 按钮，可一键进入总览地图、设置、地图存档与自检。
- **道路标签与自定义分类** — 可在 **设置 → 外观 → 道路标签** 中切换显示路名/编号牌/混合模式（`road_label_style`），并在 **道路分类** 中自定义类别与颜色；参见 [docs/road-categories.md](docs/road-categories.md)。
- **行政区划与现实门牌地址** — 可通过主界面的 **行政区划** 按钮、**设置 → 行政区划管理** 或 `/htg divisions` 划分 `大区 > 省份 > 城市 > 区县` 层级范围；点击 **区块地图**（或 Xaero 世界地图右上角显示面板中的 **编辑行政区划**）即可直接在 **Xaero 世界地图** 中新建/编辑/删除区划（`+ 新建` / `编辑`，支持搜索上级区划），并使用 **画笔**（`1×1` / `3×3` / `5×5`）或 **框选** 工具在限定于上级范围的约束下涂抹/擦除 16×16 区块并支持 `Ctrl+Z` 撤销；同时可在地点详情中设置门牌号或手动覆盖字段（支持一键 **自动** 恢复匹配），并在导航终端支持**智能混合 / 逗号分隔 / 层级路径**及字段前缀多维度搜址。
- **语音与文本转语音（TTS）** — 可在 **设置 → 语音与文本转语音（TTS）** 或使用 `/htg tts [on|off|test]` 开启、关闭并一键测试系统语音播报。
- **导航 HUD 与小地图覆盖层** — 默认直接在 **Xaero 小地图**上绘制路线与转向提示（未安装 Xaero's Minimap 时自动回退至内置 HUD 面板，可在 **设置 → 导航 HUD** 中切换并调节内置小地图尺寸/缩放倍率以及界面地图缩放倍率）；参见 [docs/map-display-mode.md](docs/map-display-mode.md)。
- **地图存档** — 通过 `/htg data` / `/htg export` / `/htg import` 导入导出 `.zip` 路网存档。

### Xaero 世界地图路网编辑
打开 Xaero 世界地图（`M`）后，在右上角筛选面板点击 **编辑行政区划** 旁的 **编辑道路**（或按 **`R`**）即可切换 **路网编辑模式**：

#### 鼠标操作（左键与右键）
- **非编辑模式（`R` 关闭）**：Xaero 原版地图拖拽与右键菜单均保持不变；**`Ctrl + 左键`** 可直接在光标位置发起导航。
- **左键操作（编辑模式 `R` 开启）**：
  - **左键单击** — 放置路点或继续延展当前道路；自动吸附到已有节点或路段（点在路段中间会自动拆分并连通）。按住 **`Alt`** 可暂时关闭吸附。
  - **`Ctrl + 左键`** — 导航到光标所在位置。
  - **`Shift + 左键拖动` *(在节点圆点上)*** — 移动已有节点（相连路段的端点及公交站点会同步跟随移动）。
  - **`Shift + 左键单击` *(在路段上)*** — 选中整条道路（或机械动力轨道）；**双击 `Shift + 左键`** 仅选中当前单个路段；点击空白处取消选中。
- **右键操作（编辑模式 `R` 开启）**：
  - **右键单击 *(正在绘制道路时)*** — 结束当前道路绘制。
  - **右键单击 *(未在绘制时)*** — 清除当前选中（编辑模式下会屏蔽 Xaero 原版右键菜单）。
  - **右键拖动 *(未在绘制时)*** — 平移拖动地图（编辑模式下替代左键拖图）。
  - **`Shift + 右键单击` *(未在绘制且光标在路段上时)*** — 将整条道路加入或移出多选；**双击 `Shift + 右键`** 仅切换当前单个路段的多选状态。

#### 键盘快捷键
- **`R`** — 开关路网编辑模式
- **`N`** — 编辑选中道路的名称、施工层级、分类、编号与单行方向
- **`P`** — 放置或编辑地标 / 兴趣点 / 车站 / 机场
- **`O`** / **`B`** — 切换单行方向 / 切换道路封闭状态
- **`J`** / **`U`** — 将选中路段合并为同一条道路（`roadId`）/ 拆分道路或路段
- **`,` / `.`** — 切换当前道路等级（`highway`、`road`、`path`、`rail`、`water`、`ice`、`air`）
- **`-` / `=`** — 降低 / 升高当前施工层级（`layer`）
- **`L`** — 打开公共交通线路编辑器
- **`Delete` / `Backspace`** — 删除选中内容或当前悬停路段（按住 **`Shift + Delete`** 仅删除单个路段，不牵连整条路）
- **`Ctrl + Z` / `Ctrl + Y`** — 撤销 / 重做

---

## 内置服务端路网同步

只需将同一个模组 jar 同时放入 **Forge 1.20.1 服务端**（无需 Xaero）与 **客户端** 的 `mods/` 文件夹即可启用全服共享路网：

1. 启动服务端一次，自动生成 `<服务端>/config/howtogo/server/` 与 `<服务端>/config/howtogo-common.toml`。
2. 玩家进服、切换维度或服务端路网更新时，客户端会**自动下载**并应用服务端路网，并在首次覆盖前将本地旧数据备份为 `<dimension>.json.local.bak`（单人存档不会被自动覆盖）。
3. 将路网推送回服务端**仅支持手动命令且需要 OP 权限**（`upload_permission_level`，默认 `2`，本地编辑永远不会自动上传）：
   - 可直接将各维度路网文件（如 `minecraft_overworld.json`、`minecraft_the_nether.json`、`minecraft_the_end.json`，或通过 `dimensions.json` 自定义映射）放入 `<服务端>/config/howtogo/server/`；
   - 或由 OP 在世界地图（`R`）中修改路网后，手动执行 `/htg upload` 将当前维度路网上传至服务端并自动推送给所有在线玩家。

---

## 统一拉取式 HTTP 导出 API（`TFGT v3` 地形 + Roadmap 路网 + 行政区划地图）*（将在 v0.4.3 发布）*

本分支已合并 `Histar4522/tfg-online/helper`，在 Forge 服务端内嵌统一的 HTTP 拉取服务器（通过 `config/howtogo-common.toml` `[web_export]` 或 `TFG_HELPER_*` 环境变量配置）：

- **`GET /health`**、**`GET /api/v1/dimensions`** — 健康检查、版本信息、能力开关与维度汇总统计。
- **地形数据（`TFGT v3`）**：**`GET /api/v1/regions?dim=<dim>`**、**`GET /api/v1/regions/:dim/:rx/:rz`** — Gzip 压缩的 `512×512`（`1 像素 = 1 方块`）六平面地形二进制数据（`cover`、精确高度 Y、`waterDepth`、`MapColor`、水底基岩色 `floorMapColor`），支持已加载区块实时叠加与 `ETag`/`304`。
- **路网数据（Roadmap）**：**`GET /api/v1/roadmap?dim=<dim>`** *（别名 `/api/v1/roads`）* — 完整的 `RoadMapSnapshot` v3 半矢量路网、分类配色、图节点与已解析门牌地址的兴趣点（POI）。
- **行政区划地图（Administration Map）**：**`GET /api/v1/admin-map?dim=<dim>`** *（别名 `/api/v1/divisions`）* — `大区 > 省份 > 城市 > 区县` 四级行政区划层级、父子关系链、区块与多边形边界、`#RRGGBB` 配色及归属区划的 POI 列表。
- **局部区域过滤**：支持 `bounds_enabled`（方块矩形裁剪）、`only_regions_near_roads`（仅路网附近区域）与 `max_tile_radius_regions`。
- OP 可随时使用 `/htgexport [status|refresh|now|full|start|stop]` 或 `/tfghelper [status|refresh]` 查看状态、刷新快照缓存或热启停 HTTP 服务。
- **完整接口规范、`TFGT v3` 二进制格式说明、Cloudflare Worker 拉取代理及 Canvas 渲染示例**：
  - Markdown 文档（推荐在 GitHub 阅读）：[docs/cloudflare-web-export.md](docs/cloudflare-web-export.md)
  - 独立离线 HTML API 文档页：[docs/web-export-api.html](docs/web-export-api.html)

---

## 指令参考

### 客户端指令（`/howtogo` 或 `/htg`）
| 指令 | 说明 |
|---|---|
| `/htg` | 显示帮助列表 |
| `/htg terminal` | 打开目的地选择终端 |
| `/htg stop` | 停止当前导航 |
| `/htg data` | 打开地图存档导出/导入界面 |
| `/htg export` | 导出当前世界地图压缩包 |
| `/htg import [archive]` | 预览并导入地图压缩包 |
| `/htg upload` | 将当前维度路网手动上传至服务端（仅限 OP） |
| `/htg sync [status]` | 查看服务端路网同步状态 |
| `/htg divisions` | 打开行政区划管理界面与交互式区块地图（大区 / 省份 / 城市 / 区县） |
| `/htg division [list\|here\|add\|remove]` | 在聊天栏查看、查询当前位置地址或增删行政区划 |
| `/htg tts [on\|off\|test]` | 开关或测试文本转语音（TTS）导航播报 |
| `/htg selftest` | 在当前世界运行内置自检 |

### 服务端管理员指令（`/htgexport`、`/tfghelper`）
- `/htgexport [status|refresh|now|full|start|stop]` — 查看内嵌 HTTP 导出服务状态、刷新 `TFGT v3` / Roadmap / 行政区划快照缓存或启停服务。
- `/tfghelper [status|refresh]` — 兼容 TFG Online Helper 的快捷指令别名。

---

## 配置文件与数据路径

- **客户端配置**：`config/howtogo-client.toml`（道路颜色、HUD 模式/尺寸与缩放、界面地图大小缩放、标签样式、偏航容差、联动模组开关）
- **通用 / 服务端配置**：`config/howtogo-common.toml`
  - `[sync]`：`enabled`、`poll_interval_seconds`、`upload_permission_level`、`max_network_bytes`
  - `[web_export]`：`enabled`、`bind_address`、`port`、`auth_token`、`cache_ttl_seconds`、`snapshot_interval_seconds`、`snapshot_dimensions`、`include_live_loaded_chunks`、`dimensions`、`export_landscape`、`export_roads`、`export_divisions`、`max_tile_radius_regions`、`bounds_enabled`、`bounds_min_x/max_x/min_z/max_z`、`only_regions_near_roads`、`road_tile_padding_regions`、`command_permission_level` *（支持 `TFG_HELPER_*` 环境变量覆盖）*
- **客户端本地路网数据**：`config/howtogo/<世界名>/<维度>.json`
- **服务端路网与导出缓存**：`config/howtogo/server/` 与 `<world>/tfgonline-cache/`

---

## 从源码构建

本项目基于 **ModDevGradle（`net.neoforged.moddev.legacyforge`）** 与 **Java 17**：

```powershell
.\gradlew.bat build
```

- 构建产物：`build/libs/howtogo-forge-1.20.1-<mod_version>+1.20.1.jar`（已通过 `reobfJar` 完成 SRG 重混淆）。
- Xaero's World Map（`1.47.0`）与 Xaero's Minimap（`26.4.2`）会通过 [gradle.properties](gradle.properties) 自动从 Modrinth Maven 拉取，也可放入 `libs/` 进行本地覆盖（详见 [libs/README.md](libs/README.md)）。

---

## 许可与鸣谢

- **开源协议**：MIT — 参见 [LICENSE](LICENSE)。
- **原作者与致谢**：**Joe City How To Go** 由 `freepcjoe2/howtogo` 维护；原版 问道（HowToGo）模组由 **DongSZ** 与 **mc506lw** 创作（[Dong-awa/howtogo](https://github.com/Dong-awa/howtogo)）；服务端路网同步机制参考了 **moshushi_mjs** 的 `HowToGo_Connect` 设计。
- Minecraft 与 Xaero's World Map / Minimap 均为各自版权方所有的专有软件，仅在编译期作为 `modCompileOnly` 引用，本模组**不会**将其打包或重新分发。
