# Schism Protocol · PLAN D

一个窗口，两条真实连接。PLAN D 是 **Minecraft Java 26.3 / Fabric** 的离线实验版。普通客户端负责显示；第二名玩家 `SchismWorkerD` 通过独立的游戏协议连接进入同一个单人世界，不启动第二个窗口、完整客户端或 JVM。

仅支持**未向局域网开放的单人世界**。不支持服务器登录、迁移或账号认证，不监听 TCP 端口。请在新建测试世界使用，后台玩家会留下正常的玩家存档。

## 玩法

1. 使用 Java 25、Minecraft **26.3**、Fabric Loader **0.20.1** 和 Fabric API **0.166.2+26.3**。把 `build/libs/schism-plan-d-0.2.0+26.3.jar` 放进测试实例的 `mods`。
2. 单人世界中按 **Ctrl+F6** 开连接管理，按 Enter 启动（或输入 `/schismd start`）。等 `/schismd status` 显示 `live`。
3. **Z** 快速切换；**F6** 开选择器，F6 / 左右键选择，Enter 确认；**F3+F6** 选择后松开 F3 确认。后台玩家需要在前台能加载到的同一片区域。
4. 接管后，用原版移动键、跳跃键和鼠标转头；瞄准并按住破坏键，由后台玩家发出正常的开始、取消、结束破坏数据包。数字键选物品，**E** 看该玩家的只读背包。切回主玩家时恢复原版视角和 HUD。
5. **Ctrl+F6** 再按 Enter 断开后台玩家。也可切回主玩家后执行 `/schismd stop`。

## 实现与限制

- **独立连接与地形**：后台玩家用独立的 vanilla `Connection`、独立的区块缓存、存活状态、位置和重力；共享注册表定义。没有从主玩家复制背包、位置或输入状态。
- **同窗摄影机**：指向该玩家实际同步给主客户端的远端实体，不是质点或假人。仍复用主客户端收到的渲染区块；当前离开其加载范围就会切回，不提供跨维度、远距离流式画面。
- **HUD/GUI**：显示后台连接的血量、食物、9 格快捷栏和已选格；背包只读，不支持拖拽/制作、箱子操作、状态效果层或第一人称手部渲染。全功能原版 HUD 只属于主玩家。
- **移动/破坏**：方向相对鼠标视角，支持基础碰撞、跳跃和简化速度。破坏经原版服务器游戏模式处理。没有完整的流体、载具、鞘翅、上下台阶或潜行边缘物理；不保证整合包兼容。主游戏暂停时后台也暂停。
- 此处“无头”指没有后台渲染，**不是**进程或崩溃隔离。默认使用私有集成服务器的内存传输，未实现在线模式。

## 构建与验收

Windows 在项目根目录设置 JDK 25 的 `JAVA_HOME` 后：

```powershell
.\gradlew.bat build
.\gradlew.bat runVerify
```

缓存齐全时可以加 `--offline`。Linux/macOS 对应 `./gradlew`；图形运行需要桌面和 GPU。Fabric Dev GameTest 用项目内 `build/gametest/`，使用本地离线玩家，不碰正式存档，不需要开启局域网。测试的预备动作仅把两名玩家传送到附近自然地面并给两名玩家各一件不同的工具，**不**直接修改测试方块。测试使用标准 Overworld 噪声生成器，固定种子 `20261214`，和平难度；观测原版服务端存活、摄像机、显示身份、快捷键、移动、跳跃、选格、方块破坏者事件及退出。不要只用 Gradle 的构建成功字样判定游戏逻辑：查看 `build/upgrade-last.log`（自动运行记录）或 `build/gametest/logs/latest.log` 中的 `D_UPGRADE` 结果行。

### 本次实测结果（Windows / Java 25）

`build` 和 `runVerify` 都以退出码 0 结束。标准 Overworld，固定种子
`20261214`，和平难度，未更改自然地形作为前置条件。

| 验收项 | 结果 |
| --- | --- |
| 同一个自然世界在线 | **120.09 秒 / 2402 个服务端刻**，两名玩家连接独立，全程存活 |
| 连续切换 | **16 次**；验证 F6 + Enter、F3 + F6 松开 F3、Z，以及切换后的实际相机目标和 HUD 归属 |
| 操作隔离 | 两人各走动；后台玩家走约 0.57 格并跳跃，操作后台时主玩家未被同一输入带动 |
| 快捷栏与背包 | 后台木铲在第 2 格，选格由服务器确认，主玩家物品和选格不受影响 |
| 自然方块 | 两人分别通过鼠标左键破坏一块；服务端事件确认各自的 UUID，位置分别为 `12,67,44` 和 `12,67,45` |
| 退出 | 断开后台玩家后主玩家仍在线，进程正常退出 |

测试通过确定性视角设置瞄准，再实测鼠标按钮。未验证物理鼠标移动、
跨维度渲染、后台全功能原版界面或线上玩法。完整运行日志在本地
`build/upgrade-last.log`，单独验收行在 `build/upgrade-pass-summary.log`。

## 实机日志摘录（2026-12-14）

Minecraft 26.3 / Fabric，Windows，默认 Overworld，种子 `20261214`。摘自本地 `build/upgrade-pass-summary.log`，省略线程前缀并适度缩短字段。

```text
04:40:48 D_UPGRADE worker: shovel selected; independent motion=0.57, jump>0.2; player block-break event by worker at (12,67,44)
04:40:55 D_UPGRADE host native movement and independent break confirmed at (12,67,45)
04:42:46 D_UPGRADE switch=16 target=host elapsed=120s
04:42:46 D_UPGRADE PASS seconds=120.0936388 serverTicks=2402 switches=16 stillTogether=true
04:42:46 D_UPGRADE PASS: stop left host connected
BUILD SUCCESSFUL in 2m 29s
```

无头玩家的镜头和 HUD 经过切换检查，背包为只读。挖掘经正常攻击输入触发；测试用确定性朝向对准目标，没有验证物理鼠标移动。
