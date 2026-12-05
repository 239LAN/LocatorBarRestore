# LocatorBarRestore

给 **Folia 26.3** 把定位条（Locator Bar）装回来。

- 服务端：Folia 26.3（build 30，协议 777）
- 依赖：无。不用 packetevents，不用 ProtocolLib
- 运行时：Java 25
- 许可：GNU AGPL-3.0
- 作者：[239LAN_](https://github.com/239LAN)

---

## 一、为什么 Folia 上没有定位条

原版 1.21.6 之后，定位条由服务端的 `ServerWaypointManager` 驱动：
玩家按 `waypoint_transmit_range` 广播 waypoint，接收方按 `waypoint_receive_range` 收。

Folia 把这套东西整个摘掉了 —— 它不是区域线程安全的。实测在 Folia 26.3 控制台执行：

```
> gamerule locatorBar
Incorrect argument for command
gamerule locatorBar<--[HERE]
```

连 gamerule 都不存在，不是配置问题。

但**客户端渲染只取决于有没有收到 waypoint 包**。所以只要绕过服务端管理器，
自己给每个观察者发 `ClientboundTrackedWaypointPacket`，定位条就回来了。

---

## 二、实现方式

### Folia 线程模型

```
每个玩家 = 一个自己的区域任务（EntityScheduler.runAtFixedRate）
  ├─ 写自己的坐标快照进 ConcurrentHashMap（只写自己那条）
  ├─ 读全量快照，算可见集合
  └─ 只给自己发包（绝不从 A 的区域线程给 B 发包）
```

- 不跨区域读实体：别人的坐标全部来自快照
- 不做跨玩家发包：每个 viewer 的 diff 只作用于自己
- 下线 / 出范围 / 换维度：下一轮 diff 自然发现，自己给自己发 `UNTRACK`

### 反射而不是直接链接 NMS

插件对 `net.minecraft.*` 全部走反射。版本一升级，最坏是功能失效 + 一条日志，
不会 `NoSuchMethodError` 把插件打死。

---

## 三、26.3 的真实包结构（重要）

网上能查到的 1.21.6 协议表在 26.3 上**已经不准了**。用 26.3 服务端自带的
`StreamCodec` 实机编码出来的字节是：

```
TRACK   00 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UPDATE  02 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UNTRACK 01 | 01 <uuid:16> 00
```

实测样张：

```
TRACK   00 0129b78c...1c64 11 6d696e6563726166743a64656661756c74 01 00ff00 01 00 40 00   (43B)
UPDATE  02 ... 01 00ff00 01 10 46 e0ffffff0f                                                (47B)
UNTRACK 01 ... 00                                                                             (37B)
```

两个和旧资料不一样的坑：

1. **icon 的 color 是 3 字节 RGB**，不是 1.21.6 资料里的 4 字节 int。
   按 4 字节写会把后面的 `type` 整条错位。
2. `Operation` 是**包级私有类**，即使是 `public static final` 字段，
   跨包读也要先 `setAccessible(true)`。

包体结构（26.3）：

| 字段 | 类型 | 说明 |
|---|---|---|
| operation | VarInt | 0=TRACK 1=UNTRACK 2=UPDATE |
| hasUuid | bool | true → 16 字节 UUID；false → String id |
| style | String | `minecraft:default` |
| hasColor | bool | |
| color | **3 字节 RGB** | 大端 |
| type | VarInt | 1=VEC3I 2=CHUNK 3=AZIMUTH |
| data | | VEC3I: x,y,z 三个 VarInt |

---

## 四、安装

1. 把 `LocatorBarRestore-1.0.0.jar` 放进 `plugins/`
2. 启动 Folia 26.3（Java 25）
3. 控制台看到这行即成功：

```
[LocatorBarRestore] LocatorBarRestore 已启用 | enabled=true range=256 period=10t color=hash style=minecraft:default
```

### 命令

```
/locatorbar status          运行状态
/locatorbar diag            协议自检（可选，需 debug: true 才打印字节）
/locatorbar reload          重载配置，无需重启
/locatorbar about           版本、作者、仓库
/locatorbar toggle [玩家]   让某人从别人的定位条上消失 / 恢复
```

别名：`/lb`、`/locator`
权限：`locatorbar.admin`（默认 OP）

`reload` 会做三件事：重新读配置、清空已发的 waypoint、按新周期重建调度。
改颜色和样式后能立刻在客户端看到变化。

---

## 五、配置

全部在 `plugins/LocatorBarRestore/config.yml`，改完 `/locatorbar reload` 即生效。

| 配置项 | 默认 | 说明 |
|---|---|---|
| `enabled` | true | 总开关，false 立刻撤掉所有已发的点 |
| `tracking.range` | 256 | 追踪半径（方块），8–4096 |
| `tracking.update-interval-ticks` | 10 | 刷新周期，1–200 tick |
| `tracking.same-world-only` | true | 只显示同维度的人 |
| `visibility.show-spectators` | false | 旁观者是否可见 |
| `visibility.hide-sneaking` | false | 潜行是否隐藏 |
| `visibility.hide-invisible` | true | 隐身是否隐藏 |
| `waypoint.color-mode` | hash | `hash` / `fixed` / `team` |
| `waypoint.fixed-color` | #3AB3DA | `fixed` 模式的颜色 |
| `waypoint.colors` | 6 色 | `hash` / `team` 的颜色池 |
| `waypoint.style` | minecraft:default | 取自客户端 `waypoint_style/` |
| `debug` | false | 打印协议自检字节 |

`color-mode: team` 会读目标玩家所在队伍的颜色，没有队伍时退回 hash。

---

## 六、实测记录（真实 Folia 26.3）

环境：Folia 26.3 build 30，Java 25，Linux，离线模式，平坦世界，
客户端为 mineflayer（经 ViaBackwards 接入）。

### 1. 自检

```
[selftest] packet  = net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket
[selftest] icon    = style=ResourceKey[minecraft:waypoint_style_asset / minecraft:default] color=Optional[65280]
[selftest] TRACK   = 00 (1B) 0129b78c5e72873c46b3c91a73ded91c64116d696e6563726166743a64656661756c740100ff0001004000 (43B)
[selftest] UPDATE  = 02 (1B) ... (47B)
[selftest] UNTRACK = 01 (1B) ... (37B)
```

### 2. 两个真实客户端

Alpha 收到的包（Beta 进场时）：

```json
{"operation":"track",
 "waypoint":{"hasUUID":true,
   "uuid":"1110dc55-a244-318c-9843-101d405cbf34",
   "icon":{"style":"minecraft:default","color":{"red":128,"green":199,"blue":31}},
   "type":"vec3i","data":{"x":-1,"y":-60,"z":3}}}
```

移动时收到 `update`；Beta 退出时 Alpha 收到 `untrack`：

```json
{"operation":"untrack","waypoint":{"hasUUID":true,"uuid":"1110dc55-...","type":"empty"}}
```

### 3. 对照组

| 条件 | 收到的 waypoint 包 |
|---|---|
| 不装插件 | **0** |
| 装插件，两个玩家进场 | 2（track） |
| 其中一个退出 | 1（untrack） |

### 4. 配置热重载

| 操作 | 结果 |
|---|---|
| `color-mode: fixed` + `fixed-color: #FF0000` → reload | 客户端收到 `color {255,0,0}` |
| 改回 `hash` → reload | 客户端收到 `color {128,199,31}`（#80C71F） |
| `enabled: false` → reload | 收到 0 个包 |

---

## 七、已知限制

- **只保证 26.3**。之后的版本若改了 `ClientboundTrackedWaypointPacket` 的工厂方法
  或 icon 结构，升级前请开 `debug: true` 跑一次 `/locatorbar diag`。
- **自定义 style 需要资源包**。客户端没有该 `waypoint_style` 资源时不要用，
  保持 `minecraft:default`（内置可用的还有 `minecraft:bowtie`）。
- **关服时不清场**。`onDisable` 不补发 `UNTRACK`，避免关服时炸线程检查；
  客户端残留的点会在重连后消失。
- **视觉渲染未做截图验证**。本环境没有图形客户端，验证到的是协议层：
  真实 26.3 服务端 → 真实客户端解码出正确字段。HUD 绘制是原版代码，不经过本插件。
- **`/locatorbar toggle` 的状态只在内存**，重启后清空。

---

## 八、构建

```bash
mvn clean package
# → target/LocatorBarRestore-1.0.0.jar
```

需要 JDK 25。依赖只有编译期的 `dev.folia:folia-api` 和 `io.netty:netty-buffer`，
都不打进 jar。

`verify/` 下是两个端到端测试脚本（需要 node + mineflayer）：

```bash
npm install mineflayer
BOT_VERSION=1.21.11 node verify/test.js     # TRACK / UPDATE
node verify/test2.js                        # UNTRACK
```

注意：26.1 客户端接 26.3 服务端时，ViaBackwards 对 movement 包的翻译不完整，
bot 会被 `Invalid move player packet received` 踢掉。脚本里屏蔽了移动包即可稳定在线 ——
这只影响测试，不影响真实客户端。

---

## 许可

GNU Affero General Public License v3.0，见 [LICENSE](LICENSE)。
