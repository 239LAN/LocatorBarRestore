# LocatorBarRestore

为 **Folia 26.3** 恢复定位条（Locator Bar）功能。

| 项目 | 说明 |
|---|---|
| 服务端 | Folia 26.3（build 30，协议版本 777） |
| 依赖 | 无。不使用 packetevents，不使用 ProtocolLib |
| 运行时 | Java 25 |
| 许可 | GNU AGPL-3.0 |
| 作者 | [239LAN_](https://github.com/239LAN) |

---

## 一、功能缺失的成因

自 Minecraft 1.21.6 起，定位条由服务端 `ServerWaypointManager` 驱动：发送方依据
`waypoint_transmit_range` 属性广播 waypoint，接收方依据 `waypoint_receive_range`
属性接收。

Folia 移除了该子系统，原因是其在区域化线程模型下不具备线程安全性。在 Folia 26.3
控制台执行以下命令可验证：

```
> gamerule locatorBar
Incorrect argument for command
gamerule locatorBar<--[HERE]
```

服务端不存在该游戏规则，因此该现象不属于配置错误。

客户端渲染仅取决于是否接收到 waypoint 数据包。插件据此绕过服务端管理器，直接向
每个观察者发送 `ClientboundTrackedWaypointPacket`，从而恢复定位条显示。

---

## 二、实现方式

### 2.1 Folia 线程模型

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

### 2.2 反射访问而非直接链接 NMS

插件对 `net.minecraft.*` 的全部访问均通过反射完成。服务端版本变更时，最坏结果为
功能失效并记录一条日志，不会因 `NoSuchMethodError` 导致插件加载失败。

---

## 三、26.3 协议结构

公开可查的 1.21.6 协议文档在 26.3 上已不适用。以下字节序列由 26.3 服务端内置
`StreamCodec` 在实机环境中编码生成：

```
TRACK   00 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UPDATE  02 | 01 <uuid:16> 11 "minecraft:default" 01 <rgb:3> 01 <x><y><z>
UNTRACK 01 | 01 <uuid:16> 00
```

实测样本：

```
TRACK   00 0129b78c...1c64 11 6d696e6563726166743a64656661756c74 01 00ff00 01 00 40 00   (43B)
UPDATE  02 ... 01 00ff00 01 10 46 e0ffffff0f                                                (47B)
UNTRACK 01 ... 00                                                                             (37B)
```

与既有资料存在两处差异：

1. **icon 的 color 字段为 3 字节 RGB**，并非 1.21.6 文档所述之 4 字节整型。
   若按 4 字节写入，其后的 `type` 字段及坐标数据将整体错位。
2. `Operation` 为**包级私有类**。即使字段声明为 `public static final`，跨包读取
   仍须先调用 `setAccessible(true)`。

数据包结构（26.3）：

| 字段 | 类型 | 说明 |
|---|---|---|
| operation | VarInt | 0=TRACK，1=UNTRACK，2=UPDATE |
| hasUuid | bool | true 时为 16 字节 UUID；false 时为 String id |
| style | String | `minecraft:default` |
| hasColor | bool | — |
| color | **3 字节 RGB** | 大端序 |
| type | VarInt | 1=VEC3I，2=CHUNK，3=AZIMUTH |
| data | — | VEC3I：x、y、z 三个 VarInt |

---

## 四、安装与使用

### 4.1 安装步骤

1. 将 `LocatorBarRestore-1.0.1.jar` 放置于服务端 `plugins/` 目录
2. 以 Java 25 启动 Folia 26.3
3. 控制台输出以下日志即表示加载成功：

```
[LocatorBarRestore] LocatorBarRestore 已启用 | enabled=true range=256 period=10t color=hash style=minecraft:default
```

### 4.2 命令

| 命令 | 说明 |
|---|---|
| `/locatorbar status` | 查看运行状态 |
| `/locatorbar diag` | 执行协议自检；需将 `debug` 设为 `true` 方可输出字节序列 |
| `/locatorbar reload` | 重载配置，无需重启服务端 |
| `/locatorbar about` | 查看版本、作者与仓库地址 |
| `/locatorbar toggle [玩家]` | 将指定玩家从其他玩家的定位条中隐藏或恢复显示 |

别名：`/lb`、`/locator`
权限节点：`locatorbar.admin`（默认 OP）

`reload` 执行三项操作：重新读取配置、清空已发送的 waypoint、按新周期重建调度。
调整颜色与样式后，客户端可立即观察到变化。

---

## 五、配置项

配置文件位于 `plugins/LocatorBarRestore/config.yml`。修改后执行
`/locatorbar reload` 即可生效。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | true | 总开关；设为 false 时立即撤销所有已发送的标记 |
| `tracking.range` | 256 | 追踪半径（方块），取值 8–4096 |
| `tracking.update-interval-ticks` | 10 | 刷新周期（tick），取值 1–200 |
| `tracking.same-world-only` | true | 仅显示同维度玩家 |
| `visibility.show-spectators` | false | 旁观模式玩家是否可见 |
| `visibility.hide-sneaking` | false | 潜行状态是否隐藏 |
| `visibility.hide-invisible` | true | 隐身状态是否隐藏 |
| `waypoint.color-mode` | hash | 取值 `hash`、`fixed`、`team` |
| `waypoint.fixed-color` | #3AB3DA | `fixed` 模式使用的颜色 |
| `waypoint.colors` | 6 色 | `hash` 与 `team` 模式的颜色池 |
| `waypoint.style` | minecraft:default | 图标样式，取自客户端 `waypoint_style/` 目录 |
| `debug` | false | 是否输出协议自检字节 |

`color-mode` 设为 `team` 时，读取目标玩家所属队伍的颜色；目标玩家无队伍时退回
`hash` 模式分配。

---

## 六、实测记录

测试环境：Folia 26.3 build 30，Java 25，Linux，离线模式，平坦世界；客户端为
mineflayer，经 ViaBackwards 接入。

### 6.1 协议自检

```
[selftest] packet  = net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket
[selftest] icon    = style=ResourceKey[minecraft:waypoint_style_asset / minecraft:default] color=Optional[65280]
[selftest] TRACK   = 00 (1B) 0129b78c5e72873c46b3c91a73ded91c64116d696e6563726166743a64656661756c740100ff0001004000 (43B)
[selftest] UPDATE  = 02 (1B) ... (47B)
[selftest] UNTRACK = 01 (1B) ... (37B)
```

### 6.2 双客户端收发

Beta 进入时，Alpha 接收的数据包：

```json
{"operation":"track",
 "waypoint":{"hasUUID":true,
   "uuid":"1110dc55-a244-318c-9843-101d405cbf34",
   "icon":{"style":"minecraft:default","color":{"red":128,"green":199,"blue":31}},
   "type":"vec3i","data":{"x":-1,"y":-60,"z":3}}}
```

目标玩家移动时接收 `update`；Beta 退出后，Alpha 接收 `untrack`：

```json
{"operation":"untrack","waypoint":{"hasUUID":true,"uuid":"1110dc55-...","type":"empty"}}
```

### 6.3 对照结果

| 条件 | 接收到的 waypoint 数据包数量 |
|---|---|
| 未安装插件 | **0** |
| 安装插件，两名玩家进入 | 2（track） |
| 其中一名玩家退出 | 1（untrack） |

### 6.4 配置热重载

| 操作 | 结果 |
|---|---|
| 设 `color-mode: fixed`、`fixed-color: #FF0000` 后执行 reload | 客户端接收到 `color {255,0,0}` |
| 恢复为 `hash` 后执行 reload | 客户端接收到 `color {128,199,31}`（#80C71F） |
| 设 `enabled: false` 后执行 reload | 接收数据包数量为 0 |

---

## 七、已知限制

- **仅保证兼容 26.3**。若后续版本变更 `ClientboundTrackedWaypointPacket` 的工厂
  方法或 icon 结构，升级前应先将 `debug` 设为 `true` 并执行一次
  `/locatorbar diag`。
- **自定义 style 需配套资源包**。客户端缺少对应 `waypoint_style` 资源时不建议使用；
  建议保持 `minecraft:default`。内置可用样式另有 `minecraft:bowtie`。
- **服务端关闭时不执行清理**。`onDisable` 不补发 `UNTRACK`，以避免关服阶段触发
  线程检查异常；客户端残留标记将在重新连接后消失。
- **未进行视觉渲染截图验证**。测试环境不具备图形客户端，验证范围为协议层：
  真实 26.3 服务端发送的数据包经真实客户端解码后字段正确。HUD 绘制由原版代码
  完成，不经过本插件。
- **`/locatorbar toggle` 状态仅保存在内存**，服务端重启后清空。

---

## 八、构建

```bash
mvn clean package
# 输出：target/LocatorBarRestore-1.0.1.jar
```

需要 JDK 25。依赖仅为编译期的 `dev.folia:folia-api` 与 `io.netty:netty-buffer`，
均不打包进 jar。

`verify/` 目录包含两个端到端测试脚本，依赖 Node.js 与 mineflayer：

```bash
npm install mineflayer
BOT_VERSION=1.21.11 node verify/test.js     # 验证 TRACK / UPDATE
node verify/test2.js                        # 验证 UNTRACK
```

注意事项：以 26.1 客户端连接 26.3 服务端时，ViaBackwards 对移动数据包的转换不完整，
客户端将被以 `Invalid move player packet received` 断开连接。测试脚本中对移动数据包
作了抑制处理，可维持稳定在线。该现象仅影响测试环境，不影响真实客户端。

---

## 许可

GNU Affero General Public License v3.0，详见 [LICENSE](LICENSE)。
