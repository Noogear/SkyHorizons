# SkyHorizons

面向空岛（Skyblock）、常规生存与 Slime/ASP 世界的低开销远景视距插件，零外部依赖。核心目标是在**超大视距下大幅降低服务端 CPU、内存与网络带宽占用**：将服务端原生视距维持在较小范围，把远景区块交由异步读盘、共享预压缩帧缓存、空区块模板、纯内存地表模拟与 Netty 直写快路径推送给原版 Java 客户端，同时提供远景方块实时更新、远景玩家同步与按权限分配视距。

## 运行环境

- **服务端**：Paper / Folia / Leaf `26.1`–`26.4`
- **Java 版本**：Java 25
- **前置插件**：无（可选自动适配 LuckPerms、Floodgate / Geyser、ASP / Slime）

将插件 JAR 放入 `plugins/` 目录重启即可，保持服务端原生 `view-distance` 低于插件目标 `horizon-distance`（默认 `32`）。

## 未生成区块与地表模拟

SkyHorizons **不会向磁盘写入任何新区块**。开启 `terrain-synthesis.enabled`（默认开启）后，插件在世界加载时自动识别世界类型并按需适配：

- **自然地形 / 超平坦 / 自定义地形世界**：磁盘上已存在的区块优先走异步读盘；尚未生成的远景区域在低优先级后台线程中纯内存模拟地表地形、群系、大型地表结构、轻量树木与合成光照，玩家走近进入原生 `view-distance` 时自动切换为真实区块。
- **空岛 / 虚空 / Slime（ASP）世界**：自动跳过地形模拟并复用零开销空区块模板，不创建多余合成线程。
- **关闭模拟（`terrain-synthesis.enabled: false`）**：所有未生成区域统一复用空区块模板；对于已生成但缺失光照数据的区块，插件仍会在后台按低优先级自动补齐光照。若在自然地形世界关闭模拟，建议开服前使用 [Chunky](https://modrinth.com/plugin/chunky) 等工具预生成玩家主要活动区及外围至少 `horizon-distance` 半径的区块：

  ```text
  /chunky world world
  /chunky radius 3000
  /chunky start
  ```

## 视距分工说明

服务端与 SkyHorizons 的三层视距由内向外依次衔接（`simulation-distance` ≤ `view-distance` < `horizon-distance`）：

- **`simulation-distance`（服务端模拟距离）**
  服务端实际运行游戏逻辑的范围，包括实体 AI、红石电路、作物生长、流体、刷怪与随机刻等，直接决定服务端 CPU 负载。
- **`view-distance`（服务端原生视距）**
  服务端将区块常驻加载进内存并完整发送给客户端的范围，包含全部实体与方块实体详情，直接决定服务端内存占用与区块加载开销。处于 `simulation-distance` 之外、`view-distance` 之内的区块只加载显示，不运行游戏逻辑。
- **`horizon-distance`（SkyHorizons 接管部分）**
  SkyHorizons 接管**超出服务端原生 `view-distance` 之外、直到 `horizon-distance` 为止**的远景区域。这部分区块**不会**被服务端常驻加载，也**不参与**任何游戏逻辑运算，而是由插件异步读取（或按需纯内存模拟）并经共享缓存直接推送给客户端，同时按配置补充远景方块变动与远景玩家显示。

> `view-distance` 与 `simulation-distance` 在根目录 `server.properties` 中全局配置；如需按世界单独调整，可在 `config/paper-world-defaults.yml` 或 `<世界名>/paper-world.yml` 中修改。

## 命令与权限

主命令 `/skyhorizons` 可简写为 `/sh`，管理员命令需要 `skyhorizons.admin` 权限。

| 命令 | 说明 |
| :--- | :--- |
| `/sh` 或 `/sh stats` | 查看缓存命中率、在线会话、发送路径与远景玩家总览 |
| `/sh stats players` | 查看所有在线玩家的远景视距、队列、拥塞状态与远景副本数 |
| `/sh stats <player>` | 查看指定玩家的详细会话指标 |
| `/sh reload` | 热重载 `config.yml` 与 `strip.yml` |
| `/sh refresh` | 刷新当前世界（控制台执行时刷新全部世界）的远景缓存 |

| 权限节点 | 说明 |
| :--- | :--- |
| `skyhorizons.admin` | 使用 `/skyhorizons`（`/sh`）管理与统计命令（默认 OP） |
| `skyhorizons.distance.<N>` | 指定玩家最大远景视距（`N` 为 `2`–`96`，取最高权限值） |

## 默认配置

主配置文件为 `config.yml`，方块实体剥离列表独立保存在 `strip.yml` 中。

```yaml
# SkyHorizons 配置文件（修改后 /sh reload 生效）

horizon-distance: 32             # 最大远景视距（2~96，支持权限 skyhorizons.distance.<N>）
workers: 2                       # 后台编码线程数（1~16）
disabled-worlds:                 # 禁用的世界
  - resource_world

strip:
  non-rendered-containers: true  # 移除远景不可见的容器/红石数据（列表见 strip.yml）
  far-be-nbt: true               # 远景隐藏告示牌/刷怪笼等详情，走近自动恢复（见 strip.yml）

compression:
  chunk-level: default           # 区块压缩等级：default（跟随 Paper）或 -1~9
  template-level: 9              # 模板区块压缩等级：default 或 -1~9

cache:
  max-mib: 128                   # 远景缓存内存上限（MiB）
  ttl-seconds: 1200              # 缓存有效期（秒）

refresh:
  delta-interval-ticks: 20       # 远景方块变动推送间隔（tick，0=关闭）
  delta-max-blocks: 64           # 单区块变动超此数时改为定时整块刷新
  hot-refresh-seconds: 15        # 高频变动/活跃强加载区块的刷新间隔（秒）
  quiet-reset-seconds: 60        # 停止变动多少秒后恢复实时推送

far-players:
  enabled: true                  # 显示远景玩家
  max-per-viewer: 16             # 每人最多看到的远景玩家数（1~64）
  max-distance: 512              # 远景玩家最远可见距离（格）
  slow-sample-ticks: 40          # 装备/皮肤等外观同步间隔（tick，默认 2 秒）
  disabled-worlds: []            # 禁用远景玩家的世界

pacing:
  real-chunks-per-tick: 6        # 单玩家每 tick 最多发送的普通区块数
  empty-chunks-per-tick: 32      # 单玩家每 tick 最多发送的空区块数
  live-captures-per-tick: 16     # 每 tick 已加载区块读取上限（超限自动转读盘，0=优先读盘）
  player-mib-per-second: 4       # 单玩家带宽上限（MiB/s）
  global-mib-per-second: 128     # 全服总带宽上限（MiB/s）
  raw-player-mib-per-second: auto # 代理直通单玩家限速（auto 或 MiB/s）
  raw-global-mib-per-second: auto # 代理直通全服限速（auto 或 MiB/s）

bedrock-skip: true               # 跳过 Geyser/Floodgate 基岩版玩家

terrain-synthesis:
  enabled: true                  # 启用未生成区块纯内存地表模拟
  workers: 1                     # 模拟地形后台线程数
  structures: true               # 模拟地表大型结构
  trees: true                    # 模拟远景群系树木点缀
  disabled-worlds: []            # 禁用模拟地形的世界
```

## 架构调优建议

插件默认配置开箱即用；根据服务端架构不同，可重点微调以下几项：

### Paper（单主线程）

- **保护主线程 TPS**：如果服内有较多强加载区块或常驻主城，可将 `pacing.live-captures-per-tick` 压低到 `4~8`（NVMe 固态盘可设为 `0`，让干净的已加载区块优先走异步读盘，减少主线程读取开销）。
- **线程与缓存**：`workers` 按空闲核心设为 `2~4`；单服默认开启压缩，自然地形单区块约 `4~5 KiB`，`cache.max-mib: 128` 即可容纳约 `2.6~3 万` 个自然区块。

### Folia（多区域并行）

- **利用多核并行**：不同区域的已加载区块会在各自 Region 线程并行抓取，可将 `pacing.live-captures-per-tick` 保持 `16` 或提高到 `32~64`（多核大服或非固态盘收益更明显）。
- **编码并发**：在线人数多、玩家分散在不同区域时，可将 `workers` 调高至 `4~8`，避免冷加载排队。

### 远景地表模拟（`terrain-synthesis`）

- **控制合成线程数**：`terrain-synthesis.workers` 默认为 `1` 且运行在低优先级线程，避免抢占主线程或 Region 线程算力；多核独立机可适当提高到 `2~4` 加快冷视野铺满速度。
- **按需取舍细节**：若追求更高的远景加载速度，可关闭 `terrain-synthesis.structures` 或 `terrain-synthesis.trees` 进一步降低单区块合成耗时；低配机器可直接将 `terrain-synthesis.enabled` 设为 `false`。

### Velocity / 代理后端（`network-compression-threshold=-1`）

- **适当增大缓存**：代理后端关闭压缩后，插件会自动切入直通模式（`raw`），缓存中保存未压缩区块帧，自然地形单区块约 `34 KiB`（压缩模式的 7~8 倍）：
  - **空岛服**：纯空气区块复用空模板不占缓存，保持 `cache.max-mib: 128` 即可。
  - **自然地形 / 生存大视距（32+）**：建议将 `cache.max-mib` 提高到 `256~512`（约可缓存 `7,700~15,400` 个自然区块）。
- **直通限速**：`pacing.raw-player-mib-per-second` 与 `pacing.raw-global-mib-per-second` 保持 `auto` 即可（插件会自动放宽内网直通带宽）；仅在跨机房公网反代带宽受限时手动调低。

## 源码构建

```bash
./gradlew test jar
```

构建产物位于 `build/libs/` 目录。
