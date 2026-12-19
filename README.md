# Android Mouse Cursor

Forked from https://github.com/chetbox/android-mouse-cursor. 现在仅负责“在屏幕上画出鼠标指针”。

## 工作原理

本应用**用普通悬浮窗绘制鼠标指针**，不涉及 root、系统签名、Xposed 或 framework 修改：

- `MouseAccessibilityService` 是一个前台 `Service`（注意：它**不是** `AccessibilityService`，只是历史命名），通过
  `WindowManager` 添加 `TYPE_APPLICATION_OVERLAY` 悬浮窗来显示指针图案。
- 指针位置由 `Choreographer` 的 VSYNC 回调（`doFrame`）逐帧同步，保证跟随流畅。
- 坐标来自设备内的 **LocalSocket**（抽象命名空间 `mouse-cursor`），由外部进程发送。
- 指针空闲约 5 秒后会自动隐藏，收到新坐标时再次显示。
- `gameMap=true` 时显示 `accurate` 图案（用于需要更精准指向的场景），否则显示默认箭头图案。

> 说明：本仓库**已移除**原版的“通过无障碍服务点击 View”逻辑，因此不再具备点击能力；
> 坐标传输方式也从原版的 UDP 改为了 LocalSocket（仓库中已无 `mouse_udp_client.py`）。

## 使用方法

1. 用 Android Studio 打开工程并安装到设备（或直接安装已打包的 APK）。
2. 首次启动会跳转到“显示在其他应用上层”授权页，授予**悬浮窗权限**；授权后服务自动启动并显示指针。
3. 不需要在“设置 > 无障碍”里开启本应用。
4. 由外部程序连接 `mouse-cursor` socket 发送坐标（每行一条 JSON）：

```json
{"x": 320, "y": 480, "gameMap": false}
```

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
