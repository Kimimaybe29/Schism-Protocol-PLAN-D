# Schism Protocol · PLAN D

**One window. Two real game connections.** An experimental Fabric client mod for
Minecraft Java 26.3. The visible player keeps normal controls. A second player,
`SchismWorkerD`, consumes its own packets and moves without a second window,
renderer, world renderer, full client, JVM, login credential, or Node runtime.

This is a **single-player / private integrated-world prototype**, not an online
account switcher. It deliberately refuses remote servers, LAN-hosted worlds,
authentication requests and server transfers. It does not open a TCP port. No
account is created. It only works while the owner remains in the same world,
and simulation pauses with the game.

## 使用方法

1. 使用 Java 25、Minecraft Java **26.3**、Fabric Loader **0.20.1**（或兼容更新版本）以及 Fabric API **0.166.2+26.3**，把 `build/libs/schism-plan-d-0.1.0+26.3.jar` 放进单独测试实例的 `mods`。
2. 新建一个用来测试的**单人世界**，不要对局域网开放。这个实验会产生正常的玩家存档记录；不要用重要存档测试。无需安装 Tandem。
3. 输入 `/schismd start`，然后用 `/schismd status` 查看进度。等到显示 `live` 后再下达移动指令。后台玩家会从该玩家的出生点或上次退出的位置出现，未必就在你旁边。
4. 在平坦的安全区域试 `/schismd east 20`，后台玩家会向东走约 2.4 格。方向还包括 `north`、`south`、`west`，持续时间为 1–200 个游戏刻。新指令替换旧指令。
5. `/schismd halt` 取消移动任务，不会暂停重力；`/schismd stop` 仅断开后台玩家。再次查看 `/schismd status` 可以看到退出原因。

## What is headless here?

- `PlanD.java` registers local commands and schedules the worker once per visible
  client tick. No key state is copied from the host.
- `Worker.java` opens a **new** vanilla `Connection` to the integrated server's
  existing in-process address, not a second reference to the host's connection.
  Login, configuration, play, teleport acknowledgements, keep-alives, chunk
  acknowledgements and player movement use 26.3 packet classes. A bounded queue
  separates Netty callbacks from terrain and movement updates.
- `Terrain.java` builds a worker-only cache of chunk sections from inbound packets.
  It applies block changes and forgets unloaded chunks. The server's block map
  and the visible client's chunks are not consulted for movement.
- The worker shares registry definitions with the host. It uses a small gravity
  model and vanilla voxel collision tests for a standing player. Missing terrain
  delays movement; it is not treated as air. The actuation model is intentionally
  small, **not** a complete replica of vanilla player physics.

## Build and verify

From the repository root, with a JDK 25 on `PATH` and `JAVA_HOME` set:

```powershell
.\gradlew.bat build
.\gradlew.bat runVerify
```

On Linux/macOS use `sh ./gradlew` instead of `.\gradlew.bat`. The first build may
download the Gradle distribution, Fabric dependencies and Minecraft assets. Use
`--offline` only once they are cached.

`runVerify` runs a **real visible Minecraft client** and Fabric Client GameTest
in `build/gametest/`. The verification entry point is gated by development mode
and `schismd.selftest`. It creates a disposable integrated test world, invokes the
same client commands as a player, checks for separate server players and
listeners, creates a test platform, measures the worker's landing and horizontal
movement on the server, then disconnects the worker and checks that the host
stays connected. The test alone arranges terrain and teleports the worker;
normal operation never writes directly to server state. A Gradle build alone
does **not** count as a gameplay test.

## Scope

No independent login or public multiplayer, camera takeover, inventory
automation, Baritone instance, pathfinding, full fluid/vehicle/sloped-terrain
physics or third-party mod compatibility promise. Neither process nor crash
isolation is provided. Use a new test world with simple solid terrain.

## Verified 2026-12-14 · Windows / Java 25

The commands `gradlew.bat --offline --no-daemon build` and
`gradlew.bat --offline --no-daemon runVerify` both exited 0 with the versions above.
The second run loaded the Fabric controller in an actual 26.3 client and
completed the GameTest in a new, local flat world. Its assertions checked:

| Observation | Result |
| --- | --- |
| Integrated server players | 2, with different UUIDs and connection listeners |
| Worker position after a two-block drop | Y 242 → 240, server and worker both grounded |
| Server displacement after `east 20` | +2.40 blocks X; Y stayed at 240 |
| Controller at stop | Original host still connected; worker gone |
| Additional rendered client | None; the worker created a network connection, not a second Minecraft runtime |

This is **not** a measurement of an online server, account authentication,
long-running stability, modpack compatibility or resource usage. Inspect
`build/gametest/logs/latest.log` after a local run and look for all three
`D_TEST` lines, including `D_TEST PASS: disconnect left host connected`.
If you only see `BUILD SUCCESSFUL` without the markers, do not treat that as a
successful gameplay check.
