# LocatorBarRestore

为 **Folia 1.21.6 – 26.3** 恢复定位条（Locator Bar）功能。

| 项目 | 说明 |
|---|---|
| 服务端 | Folia 1.21.6 – 26.3（实测 1.21.6 / 1.21.8 / 1.21.11 / 26.1.2 / 26.2 / 26.3） |
| 依赖 | 无。不使用 packetevents，不使用 ProtocolLib |
| 运行时 | Java 21 及以上（26.x 服务端自身要求 Java 25） |
| 构建 | JDK 21+，`--release 21` |
| 许可 | GNU AGPL-3.0 |
| 作者 | [239LAN_](https://github.com/239LAN) |

---

## 一、功能缺失的成因

自 Minecraft 1.21.6 起，定位条由服务端 `ServerWaypointManager` 驱动：发送方依据
`waypoint_transmit_range` 属性广播 waypoint，接收方依据 `waypoint_receive_range`
属性接收。

Folia 移除了该子系统，原因是其在区域化线程模型下不具备线程安全性。在 Folia 控制台
执行以下命令可验证：

```
> gamerule locatorBar
Incorrect argument for command
gamerule locatorBar<--[HERE]
```

服务端不存在该游戏规则，因此该现象不属于配置错误。

客户端渲染仅取决于是否接收到 waypoint 数据包。插件据此绕过服务端管理器，直接向
每个观察者发送 `ClientboundTrackedWaypointPacket`，从而恢复定位条显示。

---

## 二、跨版本适配

插件支持 Folia 发布的 1.21.6 – 26.3 全部版本。各版本 NMS 结构并不完全一致，
桥接层用"多候选 + 运行期探测"解析，而不是按版本号硬编码分支。

### 2.1 版本差异与解析策略

| 版本段 | `Waypoint$Icon` 结构 | 数据包工厂 | 解析结果 |
|---|---|---|---|
| 1.21.6 – 1.21.11 | 有 `<init>(ResourceKey, Optional)` 构造器；`style` / `color` 字段**私有** | `addWaypointPosition` 等不变 | 构造器策略 |
| 26.1 – 26.3 | 同时存在两参数构造器与无参构造器；字段改为 `public` | 同上 | 构造器策略（字段策略作为后备） |

具体解析顺序：

1. **Icon 构造**
   - 候选 A：`(ResourceKey, Optional/OptionalInt/Integer/int)` 构造器；
   - 候选 B：无参构造 + `setAccessible(true)` 写 `style` / `color` 字段；
   - 用默认样式与 `0x00FF00` 做一次真实构造探测，第一个成功者胜出。
2. **数据包工厂**
   - 优先查找 `addWaypointPosition` / `updateWaypointPosition` / `removeWaypoint`；
   - 名字变化时退回规范构造：`TrackedWaypoint.setPosition/empty` +
     `(Operation, TrackedWaypoint)` 构造器；
   - `Operation` 是包级私有类，常量字段同样经 `setAccessible(true)` 读取。
3. **图标样式**
   - 锚点 `WaypointStyleAssets.DEFAULT`、`createId(String)`，1.21.6 – 26.3 均存在；
   - 再退回 `ResourceKey.create(ROOT_ID, ResourceLocation.parse(style))`。
4. **发包链路**
   - `Player#getHandle` → `ServerPlayer.connection` → `send(Packet)`；
   - 字段按名字从类层级查找，`send` 按"参数能接收 Packet 实例"匹配。

图标颜色的字节宽度（3 字节 RGB / 4 字节整型）由服务端自己的 `StreamCodec`
决定，插件只构造 `Icon` 对象、不手写协议字节，因此跨版本不需要区分编码宽度。

### 2.2 运行期识别

启动日志与 `/locatorbar diag` 会打印实际采用的策略：

```
[LocatorBarRestore] LocatorBarRestore 已启用 | enabled=true range=256 period=10t color=hash style=minecraft:default | mc=1.21.6 icon=ctor(ResourceKey,Optional) packet=factory(addWaypointPosition)
```

- `icon=ctor(...)`：使用两参数构造器；
- `icon=no-arg+fields(style,color)`：使用无参构造 + 字段写入；
- `packet=factory(...)`：使用静态工厂；
- `packet=canonical(...)`：退回 `Operation + TrackedWaypoint` 构造。

若未来版本结构再次变化，最坏结果是启动时一条 `无法构造 Waypoint$Icon` /
`找不到可用的 waypoint 包构造方式` 日志并停用插件，不会出现 `NoSuchMethodError`
带崩服务端。

---

## 三、实现方式

### 3.1 Folia 线程模型

```
每个在线玩家对应一个独立区域任务（EntityScheduler.runAtFixedRate）
  ├─ 将自身坐标写入 ConcurrentHashMap 快照，仅写入自身条目
  ├─ 读取全量快照，计算可见目标集合
  └─ 仅向自身发送数据包，不跨区域向其他玩家发送
```

- 不跨区域读取实体：其他玩家坐标全部来源于快照
- 不执行跨玩家发包：每个观察者的差量计算仅作用于自身
- 玩家下线、超出范围、切换维度：由下一轮差量计算识别，并由观察者向自身发送
  `UNTRACK`

### 3.2 反射访问而非直接链接 NMS

插件对 `net.minecraft.*` 的全部访问均通过反射完成。服务端版本变更时，最坏结果为
功能失效并记录一条日志，不会因 `NoSuchMethodError` 导致插件加载失败。

---

## 四、协议结构

1.21.6 – 26.3 上 waypoint 包的结构一致，以下字节由各版本服务端内置 `StreamCodec`
在实机环境中编码生成：

```
TRACK   00 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UPDATE  02 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UNTRACK 01 | 01 <uuid:16> 11 "minecraft:default" 00 00
```

实测样本（六个版本输出完全一致）：

```
ICON    116d696e6563726166743a64656661756c740100ff00                                  (22B)
TRACK   000129b78c5e72873c46b3c91a73ded91c64116d696e6563726166743a64656661756c740100ff0001004000   (44B)
UPDATE  020129b78c5e72873c46b3c91a73ded91c64116d696e6563726166743a64656661756c740100ff00011046e0ffffff0f (48B)
UNTRACK 010129b78c5e72873c46b3c91a73ded91c64116d696e6563726166743a64656661756c740000                (38B)
```

要点：

1. **icon 的 color 字段为 3 字节 RGB**，1.21.6 – 26.3 均为如此（部分 1.21.6 文档
   所述 4 字节整型与实际编码不符）。若按 4 字节写入，其后的 `type` 字段及坐标数据
   将整体错位。
2. `Operation` 为**包级私有类**。即使字段声明为 `public static final`，跨包读取
   仍须先调用 `setAccessible(true)`。
3. `UNTRACK` 同样携带一次完整的 waypoint 编码（样式 + 空的类型），而不是只发 UUID。

数据包结构：

| 字段 | 类型 | 说明 |
|---|---|---|
| operation | VarInt | 0=TRACK，1=UNTRACK，2=UPDATE |
| hasUuid | bool | true 时为 16 字节 UUID；false 时为 String id |
| style | String | `minecraft:default` |
| hasColor | bool | — |
| color | **3 字节 RGB** | 大端序 |
| type | VarInt | 0=EMPTY，1=VEC3I，2=CHUNK，3=AZIMUTH |
| data | — | VEC3I：x、y、z 三个 VarInt |

---

## 五、安装与使用

### 5.1 安装步骤

1. 将 `LocatorBarRestore-1.1.1.jar` 放置于服务端 `plugins/` 目录
2. 以 Java 21 及以上启动 Folia（26.x 服务端需 Java 25）
3. 控制台输出以下日志即表示加载成功：

```
[LocatorBarRestore] LocatorBarRestore 已启用 | enabled=true range=256 period=10t color=hash style=minecraft:default | mc=<服务端版本> icon=... packet=...
```

### 5.2 命令

| 命令 | 说明 |
|---|---|
| `/locatorbar status` | 查看运行状态 |
| `/locatorbar diag` | 查看版本识别结果；`debug: true` 时额外输出协议字节 |
| `/locatorbar reload` | 重载配置，无需重启服务端 |
| `/locatorbar about` | 查看版本、作者与仓库地址 |
| `/locatorbar toggle [玩家]` | 将指定玩家从其他玩家的定位条中隐藏或恢复显示；不影响该玩家本人看到的定位条 |

别名：`/lb`、`/locator`
权限节点：`locatorbar.admin`（默认 OP）

`reload` 执行三项操作：重新读取配置、清空已发送的 waypoint、按新周期重建调度。
调整颜色与样式后，客户端可立即观察到变化。

---

## 六、配置项

配置文件位于 `plugins/LocatorBarRestore/config.yml`。修改后执行
`/locatorbar reload` 即可生效。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | true | 总开关；设为 false 时立即撤销所有已发送的标记 |
| `tracking.range` | 256 | 追踪半径（方块），取值 8–4096 |
| `tracking.update-interval-ticks` | 10 | 刷新周期（tick），取值 1–200 |
| `tracking.same-world-only` | true | 仅显示同维度玩家 |
| `visibility.show-spectators` | false | 旁观模式玩家是否对所有玩家可见；false 时仅旁观者之间互相可见 |
| `visibility.hide-sneaking` | true | 潜行状态是否隐藏（原版默认隐藏） |
| `visibility.hide-invisible` | true | 隐身状态是否隐藏（原版默认隐藏） |
| `visibility.hide-head-item` | true | 佩戴南瓜或头颅时是否隐藏（原版默认隐藏） |
| `waypoint.color-mode` | hash | 取值 `hash`、`fixed`、`team` |
| `waypoint.fixed-color` | #3AB3DA | `fixed` 模式使用的颜色 |
| `waypoint.colors` | 6 色 | `hash` 与 `team` 模式的颜色池 |
| `waypoint.style` | minecraft:default | 图标样式，取自客户端 `waypoint_style/` 目录 |
| `debug` | false | 是否输出协议自检字节 |

`color-mode` 设为 `team` 时，读取目标玩家所属队伍的颜色；目标玩家无队伍时退回
`hash` 模式分配。

可见性默认值与 1.21.6 原版一致：潜行、隐身、佩戴南瓜或头颅会隐藏；旁观者对
普通玩家不可见，但旁观者之间互相可见。

---

## 七、实测记录

### 7.1 版本矩阵

验证环境：Linux x86_64，离线模式，平坦世界。

| Folia 构建 | Java | 插件加载 | 协议自检 | 真实客户端收发 |
|---|---|---|---|---|
| 1.21.6-6 | 21 | 通过 | 44 / 48 / 38 B | mineflayer 1.21.6：TRACK / UPDATE / UNTRACK |
| 1.21.8-6 | 21 | 通过 | 同上 | — |
| 1.21.11-14 | 21 | 通过 | 同上 | — |
| 26.1.2-8 | 25 | 通过 | 同上 | mineflayer 26.1：TRACK |
| 26.2-7 | 25 | 通过 | 同上 | — |
| 26.3-30 | 25 | 通过 | 同上 | — |

六个版本均自动识别为：

```
icon=ctor(ResourceKey,Optional) packet=factory(addWaypointPosition)
```

> mineflayer 当前只支持到 26.1，26.2 / 26.3 的验证范围为协议层：服务端用自身
> 编码器真实序列化，字节与低版本完全一致。

### 7.2 协议自检

```
[selftest] server  = 1.21.6 / 1.21.6-R0.1-SNAPSHOT
[selftest] bridge  = mc=1.21.6 icon=ctor(ResourceKey,Optional) packet=factory(addWaypointPosition)
[selftest] icon    = style=ResourceKey[minecraft:waypoint_style_asset / minecraft:default] color=Optional[65280]
[selftest] ICON    = 116d696e6563726166743a64656661756c740100ff00 (22B)
[selftest] TRACK   = ... (44B)
[selftest] UPDATE  = ... (48B)
[selftest] UNTRACK = ... (38B)
```

### 7.3 双客户端收发

1.21.6 服务端，mineflayer 客户端：

```json
{"operation":"track",
 "waypoint":{"hasUUID":true,
   "uuid":"1110dc55-a244-318c-9843-101d405cbf34",
   "icon":{"style":"minecraft:default","color":{"red":128,"green":199,"blue":31}},
   "type":"vec3i","data":{"x":4,"y":-60,"z":4}}}
```

Beta 向前移动时，Alpha 连续收到坐标递增的 `update`；Beta 退出后，Alpha 收到：

```json
{"operation":"untrack","waypoint":{"hasUUID":true,"uuid":"1110dc55-...","type":"empty"}}
```

### 7.4 对照结果

| 条件 | 接收到的 waypoint 数据包数量 |
|---|---|
| 未安装插件 | **0** |
| 安装插件，两名玩家进入 | 2（track） |
| 其中一名玩家移动 | 每次位置变化一条 update |
| 其中一名玩家退出 | 1（untrack） |
| Beta 潜行 5 秒 | Alpha 收到 1 条 untrack；潜行结束后 1 条 track |
| Beta 获得 8 秒隐身 | Alpha 收到 1 条 untrack；效果结束后 1 条 track |
| 执行 `/locatorbar toggle Beta` | Alpha 收到 1 条 untrack；Beta 客户端未收到 untrack |
| 再次执行 `/locatorbar toggle Beta` | Alpha 收到 1 条 track |

`toggle` 的验证重点在 Beta 客户端：其被隐藏的 15 秒内只保留此前收到的 Alpha
标记，未收到任何 untrack，说明隐藏只作用于其他观察者。

### 7.5 配置热重载

| 操作 | 结果 |
|---|---|
| 设 `color-mode: fixed`、`fixed-color: #FF0000` 后执行 reload | 客户端接收到 `color {255,0,0}` |
| 恢复为 `hash` 后执行 reload | 客户端接收到颜色池分配结果（如 #80C71F） |
| 设 `enabled: false` 后执行 reload | 接收数据包数量为 0 |

---

## 八、已知限制

- **仅保证兼容 1.21.6 – 26.3**。未来版本若变更 `ClientboundTrackedWaypointPacket`
  的工厂方法、`Waypoint$Icon` 结构或样式注册键，升级前应先将 `debug` 设为 `true`
  并执行一次 `/locatorbar diag`；日志会指出识别失败的具体环节。
- **自定义 style 需配套资源包**。客户端缺少对应 `waypoint_style` 资源时不建议使用；
  建议保持 `minecraft:default`。内置可用样式另有 `minecraft:bowtie`。
- **服务端关闭时不执行清理**。`onDisable` 不补发 `UNTRACK`，以避免关服阶段触发
  线程检查异常；客户端残留标记将在重新连接后消失。
- **HUD 绘制由客户端原版代码完成**，插件只负责发送 waypoint 数据包，不参与渲染。
- **`/locatorbar toggle` 状态保存在内存**，服务端重启后清空；玩家重新登录后仍保持隐藏。

---

## 九、构建与测试

```bash
mvn clean package
# 输出：target/LocatorBarRestore-1.1.1.jar
```

- 编译目标 `--release 21`，因此 jar 可在 Java 21 – 25 的服务端运行；
- 编译依赖仅为 `dev.folia:folia-api:1.21.6-R0.1-SNAPSHOT`（取最低支持版本的 API）
  与 `io.netty:netty-buffer`，均为 `provided`，不打包进 jar；
- CI 使用 Temurin JDK 21 构建。

`verify/` 目录包含三个端到端测试脚本，依赖 Node.js 与 mineflayer：

```bash
npm install mineflayer
BOT_VERSION=1.21.6 DROP_MOVE=0 node verify/test.js   # TRACK
BOT_VERSION=1.21.6 node verify/test2.js              # UNTRACK
BOT_VERSION=1.21.6 node verify/test3.js              # UPDATE（Beta 向前移动）
```

连接 26.1 服务端时把 `BOT_VERSION` 换成 `26.1`。

注意事项：以 1.21.x 客户端经 ViaBackwards 接入更高版本服务端时，Via 对移动数据包的
转换不完整，客户端会被以 `Invalid move player packet received` 断开连接。原生协议
直连时不需要该变通；`verify/test.js` 中的 `DROP_MOVE=1` 仅用于该场景。

---

## 许可

GNU Affero General Public License v3.0，详见 [LICENSE](LICENSE)。
