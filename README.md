# Android Mouse Cursor

Forked from https://github.com/chetbox/android-mouse-cursor. 现在仅负责“在屏幕上画出鼠标指针”。

## 工作原理

本应用**用普通悬浮窗绘制鼠标指针**，不涉及 root、系统签名、Xposed 或 framework 修改：

- `MouseAccessibilityService` 是一个前台 `Service`（注意：它**不是** `AccessibilityService`，只是历史命名），通过
  `WindowManager` 添加 `TYPE_APPLICATION_OVERLAY` 悬浮窗来显示指针图案。
- 只创建一个全屏透明 `TYPE_APPLICATION_OVERLAY` 悬浮窗；指针图案放在窗口内部的容器里。
  接收线程收到坐标只更新 pending 最新值并调度下一帧 VSYNC，`doFrame` 每帧最多应用一次最新坐标到容器的
  `translationX/Y`：不逐事件排队，不等待固定时间窗，也不再调用 `WindowManager.updateViewLayout`。
- 坐标来自设备内的 **LocalSocket**（抽象命名空间 `mouse-cursor`），由外部进程发送。
- PC 端连接期间会周期性发送 `KEEPALIVE` 心跳帧（默认约 100ms）：Android 端不更新坐标、
  不重置空闲隐藏，只在指针可见且处于箭头模式时做轻量重绘，避免主线程/RenderThread/传输链路
  空闲休眠后恢复时产生首帧唤醒调度开销。
- 指针空闲约 5 秒后会自动隐藏（准心模式同样适用），收到新坐标或 `ACTIVITY` 活动心跳时再次显示；
  PC 端在隐藏光标（准心）模式下会随鼠标移动限频发送 `ACTIVITY`，保证准心隐藏后鼠标一动就恢复。
- `gameMap=true` 时显示 `accurate` 图案（用于需要更精准指向的场景），否则显示默认箭头图案；
  若置位 `LOL_CURSOR` 位（脚本声明 `"cursor": "lol"` 且处于自定义映射模式时由 PC 端发送），则改为显示
  LOL 端游风格的金色指针（`lol_cursor`，箭头尖端对齐坐标点；单独置位时跟随鼠标，与 `gameMap` 同时置位时居中）；
  此时若再置位 `ATTACK_CURSOR` 位（普攻键按住或方位键拖动普攻期间），切换为红剑普攻指针（`attack_cursor`）；
  若再置位 `CTRL_CURSOR` 位（MOBA 模式按住 Ctrl 期间），切换为金色箭头加绿色激活圆的 Ctrl 指针（`ctrl_cursor`，来源 LoL `usehoveractive_precise`），Ctrl 与普攻同时置位时以 Ctrl 指针优先。

> 说明：本仓库**已移除**原版的“通过无障碍服务点击 View”逻辑，因此不再具备点击能力；
> 坐标传输方式也从原版的 UDP 改为了 LocalSocket（仓库中已无 `mouse_udp_client.py`）。

## 使用方法

1. 用 Android Studio 打开工程并安装到设备（或直接安装已打包的 APK）。
2. 首次启动会跳转到“显示在其他应用上层”授权页，授予**悬浮窗权限**；授权后服务自动启动并显示指针。
   若尚未授予“使用情况访问”权限，还会跳转到系统“使用情况访问”设置页，请为本应用开启该权限：
   服务通过 `UsageStatsManager` 读取前台应用包名，仅在 PC 端订阅后回传，用于自动切换键位脚本。
3. 不需要在“设置 > 无障碍”里开启本应用。
4. 由外部程序连接 `mouse-cursor` socket 发送固定 12 字节二进制帧（小端）：

| 偏移 | 类型 | 含义 |
| --- | --- | --- |
| 0 | float32 | x，归一化到 `[0,1]` |
| 4 | float32 | y，归一化到 `[0,1]` |
| 8 | uint32 | flags：bit0 为 `gameMap`，bit1 为 `KEEPALIVE`（心跳，无坐标语义），bit2 为 `SUBSCRIBE_FG`（订阅前台包名），bit3 为 `LOL_CURSOR`（lolm 自定义映射时显示 LOL 端游指针），bit4 为 `ATTACK_CURSOR`（普通攻击期间显示红剑指针），bit5 为 `PING`（只读回环探测），bit6 为 `CTRL_CURSOR`（MOBA 按住 Ctrl 期间显示 Ctrl 指针），bit7 为 `ACTIVITY`（与 `KEEPALIVE` 同用，仅刷新空闲隐藏计时并重新显示指针，旧版 APK 按心跳忽略） |

- 只读回环：PC 发送 `flags = PING | KEEPALIVE`，前 4 字节（原 x 位置）写 uint32 序号，后 4 字节保留 0。服务不改指针坐标、不写剪贴板，立即在同一 `LocalSocket` 输出流回一行
  `{"type":"pong","seq":123}\n`。同时带 `KEEPALIVE` 是为了兼容旧版 APK：旧版会按心跳帧忽略，不会移动指针（但不会回 pong，PC 侧超时即可判定旧版）。

- 前台包名订阅：PC 发送 `flags = KEEPALIVE | SUBSCRIBE_FG`（坐标 0,0）后，服务启动前台轮询，
  并在包名变化时向同一 `LocalSocket` 的输出流写入一行 UTF-8 JSON：
  `{"type":"foreground","pkg":"com.example.game","ts":1700000000000}\n`。
  旧版 APK 会把带 `SUBSCRIBE_FG` 的帧按 `KEEPALIVE` 处理，不会移动指针；旧版 PC 不发送该位，APK 也不会主动回写。

> PC 端 `QtScrcpyCore` 与 Android APK 需要同步更新到二进制协议版本（旧版发送的是 `Hello` + JSON 行文本）。

## 兼容性

- `minSdkVersion 23`（Android 6.0），`targetSdkVersion 34`。
- 前台服务已按 Android 14（API 34）的要求声明 `android:foregroundServiceType="specialUse"`
  并申请 `FOREGROUND_SERVICE_SPECIAL_USE` 权限，因此可在 **Android 14 / 15 / 16** 上正常启动，
  不会出现 `MissingForegroundServiceTypeException` / `SecurityException`。
- 悬浮窗权限在高版本系统上仍需用户手动授予（应用已通过 `Settings.canDrawOverlays` 处理）。
- 因依赖 `TYPE_APPLICATION_OVERLAY`，指针无法覆盖系统 UI 层（状态栏、导航栏等）。

## Limitations

- 不支持点击、拖拽、右键 / 中键（相关逻辑已移除）。
- 系统 UI 无法被悬浮窗覆盖，也无法操作 Home / Back 按钮或状态栏。
- 指针仅作视觉指示，不改变真实输入设备行为。

## Licence

MIT
