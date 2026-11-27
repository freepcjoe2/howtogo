# HowToGo | 问道


```
始于问道，继以寻道，终以行道。问而不迷，寻而不辍，行而不止。道在问中，道在寻中，道在行中。
```
问道模组为 Minecraft 提供了一个完整的路网系统，玩家可以在地图上标记路标点，绘制道路，并通过导航功能找到目的地。

The mod provides Minecraft with a complete road network system, allowing players to mark waypoints on the map, draw roads, and find destinations through navigation.

[下载](../../releases/latest) · [问题反馈](../../issues) · [使用文档](https://howtogo.dongsz.space/wiki/) · [爱发电](https://ifdian.net/a/howtomodteam)

## 支持版本

|         | Forge |
|---------|-------|
| 1.20.1  | ✔ (47.4.13+) |

## 前置

| 模组                | 必要性    | 说明             |
|-------------------|--------|----------------|
| Xaero's World Map | **必需** | 所有道路与路线都画在它上面  |
| Xaero's Minimap   | 可选     | 读取小地图路标点作为目的地；也可当作导航地图的显示位置（见下）  |
| Create（机械动力）      | 可选     | 读取轨道，把铁路映射进路网  |
| MTR（我的世界铁路）       | 可选     | 读取车站与线路；4.x 与 3.x（含 YMTR 分支）都支持，见 [docs/mtr-versions.md](docs/mtr-versions.md) |
| MCPhone           | 可选     | 手机里多一个「问道导航」应用 |
| RoadWeaver        | 可选     | 读取它的路网数据       |

装了 Xaero's Minimap（针对 **26.4.2** 编译）时，可以选择把导航的地图部分画到它上面：配置项 `map_display_mode`
（`config/howtogo-client.toml`）设为 `xaero_minimap` 即可。
路线、转向标记与终点会画在小地图上，本模组只留一张精简卡片显示转向箭头、剩余里程与时间、
进度条。它没装时会自动退回 HUD 面板并写一行日志说明。
详见 [docs/map-display-mode.md](docs/map-display-mode.md)。

## 构建

目标环境为 **Minecraft 1.20.1 Forge 47.4.13**，使用 Java 17 编译与运行：

```powershell
.\gradlew.bat build
```

产物位于 `build/libs/howtogo-forge-1.20.1-<mod_version>+1.20.1.jar`。

## 服务端路网同步

本构建内置可选的服务端路网同步（客户端与服务端均为可选；客户端可正常进入未装本模组的服务器）：

- **服务端配置目录**：`<服务端>/config/howtogo/server/`
  - 将维度路网 JSON 放入该目录即可，例如 `minecraft_overworld.json`（或 `server_network.json`）、`minecraft_the_nether.json`、`minecraft_the_end.json`；也可用 `dimensions.json` 自定义维度 ID 到文件名的映射。
  - 服务端按 `config/howtogo-common.toml` 中的 `poll_interval_seconds`（默认 5 秒）自动热重载并推送给在线玩家。
- **游戏内指令**：
  - `/htg sync`（或 `status`）：查看服务器各维度的路网与同步状态
  - `/htg sync pull`（或 `accept`）：手动拉取并恢复自动同步
  - `/htg sync pause`（或 `reset`）：暂停自动同步，防止本地编辑被覆盖
  - `/htg sync upload`：OP 将当前维度的路网上传到服务端（自动备份 `.bak`）并推送给所有在线玩家

## 许可

MIT（见 [LICENSE](LICENSE)）。

Minecraft 与 Xaero's World Map 都是闭源的商业软件，本许可只覆盖本模组自己的代码。Xaero 的地图 jar 只以 `compileOnly` 参与编译、运行期通过其公开扩展点调用，**不随本模组分发**。
