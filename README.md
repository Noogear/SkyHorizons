# SkyHorizons

面向空岛（Skyblock）场景打造、同时适用于常规生存与 Slime/ASP 世界的低开销远景视距插件，零外部依赖。核心目标是在**超大视距下大幅降低服务端 CPU 与网络带宽占用**：将服务端原生视距维持在较小范围，把远景区块交由异步读盘、共享预压缩帧缓存、空区块模板与 Netty 直写快路径推送给原版 Java 客户端，同时提供远景方块实时更新、远景玩家同步、按权限分配视距。

## 运行环境

* **服务端**：Paper / Folia 26.1+

* **Java 版本**：Java 25

* **前置插件**：无（可选自动适配 LuckPerms、Floodgate / Geyser、ASP / Slime）

将 `SkyHorizons.jar` 放入 `plugins/` 目录重启即可，保持服务端原生 `view-distance` 低于插件目标 `horizon-distance`（默认 `32`）。

## 命令与权限

主命令 `/skyhorizons` 可简写为 `/sh`，管理员命令需要 `skyhorizons.admin` 权限。

| 命令 | 说明 |
| ----- | ----- |
| `/sh` 或 `/sh stats` | 查看缓存命中率、在线会话、发送路径与远景玩家总览 |
| `/sh stats players` | 查看所有在线玩家的远景视距、队列、拥塞状态与远景副本数 |
| `/sh stats <player>` | 查看指定玩家的详细会话指标 |
| `/sh reload` | 热重载 `config.yml` 与 `strip.yml` |
| `/sh refresh` | 刷新当前世界（控制台执行时刷新全部世界）的远景缓存 |

| 权限节点 | 说明 |
| ----- | ----- |
| `skyhorizons.admin` | 使用 `/skyhorizons`（`/sh`）管理与统计命令（默认 OP） |
| `skyhorizons.distance.<N>` | 指定玩家最大远景视距（`N` 为 `2`\~`96`，取最高权限值） |

## 默认配置

主配置文件为 `config.yml`，方块实体剥离列表独立保存在 `strip.yml` 中。

```yaml
horizon-distance: 32             # 最大远景视距（2~96，支持权限 skyhorizons.distance.<N>）
workers: 2                       # 异步编码线程数（1~16）
disabled-worlds:                 # 禁用的世界
  - resource_world

strip:
  non-rendered-containers: true  # 剥离不可见容器/红石方块实体（详细列表见 strip.yml）
  far-be-nbt: true               # 剥离远景动态/文字方块实体 NBT（详细列表见 strip.yml）

compression:
  chunk-level: default           # default（复用 paper-global.yml）| -1~9
  air-level: 9                   # 纯空气模板压缩等级：default | -1~9

cache:
  max-mib: 128                   # 缓存上限（MiB）
  ttl-seconds: 1200              # 缓存过期时间（秒）

refresh:
  delta-interval-ticks: 20       # 冷态方块增量转发周期（tick；0=禁用）
  delta-max-blocks: 64           # 单周期单区块熔断阈值（方块数）
  hot-refresh-seconds: 15        # 热态/熔断后整块刷新间隔（秒）
  quiet-reset-seconds: 60        # 安静多少秒后恢复冷态

far-players:
  enabled: true                  # 远景玩家可见性
  max-per-viewer: 16             # 单玩家最多显示的远景玩家数（1~64）
  max-distance: 512              # 最大显示距离（格，受玩家远景视距限制）
  equipment-distance: 200        # 超过此距离不再同步装备外观（格，0=始终关闭）
  slow-sample-ticks: 40          # 低频属性（装备/缩放/皮肤/主手/隐身）主线程采样周期（tick，1~1200，默认 40=每 2 秒）

pacing:
  real-chunks-per-tick: 6        # 实区块每 tick 发送上限
  empty-chunks-per-tick: 32      # 空区块每 tick 发送上限
  player-mib-per-second: 4       # 单玩家限速（压缩，MiB/s）
  global-mib-per-second: 128     # 全服限速（压缩，MiB/s）
  raw-player-mib-per-second: auto # 单玩家限速（直通，auto 或 1~8192）
  raw-global-mib-per-second: auto # 全服限速（直通，auto 或 1~8192）

bedrock-skip: true               # 跳过 Geyser/Floodgate 基岩版玩家
```
