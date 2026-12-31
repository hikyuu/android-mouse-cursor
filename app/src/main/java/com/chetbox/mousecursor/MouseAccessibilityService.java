package com.chetbox.mousecursor;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.widget.ImageView;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

public class MouseAccessibilityService extends Service implements Choreographer.FrameCallback {

    private static final String TAG = MouseAccessibilityService.class.getName();

    private static final long IDLE_HIDE_TIMEOUT_MS = 5000;
    private static final long IDLE_CHECK_INTERVAL_MS = 1000;

    // 二进制帧：小端 float x(4) + float y(4) + uint32 flags(4) = 12 字节
    // 与 PC 端 QtScrcpyCore/src/device/mouse/mouse.cpp 的 writePacket 对应
    private static final int CURSOR_PACKET_SIZE = 12;
    private static final int CURSOR_FLAG_GAME_MAP = 0x1;
    private static final int CURSOR_FLAG_KEEPALIVE = 0x2;
    // PC 发送订阅位后才开始上报前台包名，旧版 PC 不会发送该位，旧版 APK 会按 KEEPALIVE 忽略它
    private static final int CURSOR_FLAG_SUBSCRIBE_FG = 0x4;
    // PC 端在 lolm 自定义映射(custom)时置位：gameMap 为真时用 LOL 端游指针替代 accurate 图案
    private static final int CURSOR_FLAG_LOL_CURSOR = 0x8;
    // PC 端在普通攻击（普攻键按住 / 方位键拖动）期间置位：LOL 指针切换为红剑普攻指针
    private static final int CURSOR_FLAG_ATTACK_CURSOR = 0x10;
    // PC 端只读回环探测：前 4 字节为无符号序号，收到后立即在同一 socket 回一行 {"type":"pong","seq":N}
    private static final int CURSOR_FLAG_PING = 0x20;
    // PC 端在 MOBA 模式按住 Ctrl（Ctrl+左键直接注入触摸）期间置位：LOL 指针切换为绿色激活指针
    private static final int CURSOR_FLAG_CTRL_CURSOR = 0x40;
    // PC 端鼠标移动活动信号（与 KEEPALIVE 同时置位）：重置空闲隐藏并重新显示指针，不更新坐标
    private static final int CURSOR_FLAG_ACTIVITY = 0x80;
    // lol_cursor.png 源图 128x128，箭头热点在左上角 (1,1)
    private static final float LOL_CURSOR_SOURCE_SIZE = 128f;
    private static final float LOL_CURSOR_HOTSPOT_X = 1f;
    private static final float LOL_CURSOR_HOTSPOT_Y = 1f;
    // attack_cursor.png 源图 128x128，红剑尖端热点在左上角 (1,3)
    private static final float ATTACK_CURSOR_HOTSPOT_X = 1f;
    private static final float ATTACK_CURSOR_HOTSPOT_Y = 3f;
    // ctrl_cursor.png 源图 128x128（LoL usehoveractive_precise），箭头热点在左上角 (1,1)
    private static final float CTRL_CURSOR_HOTSPOT_X = 1f;
    private static final float CTRL_CURSOR_HOTSPOT_Y = 1f;
    private static final long FOREGROUND_POLL_INTERVAL_MS = 800;
    // 首次或授权后需要回看一段时间才能找到当前正在前台的应用
    private static final long FOREGROUND_INITIAL_LOOKBACK_MS = 24L * 60L * 60L * 1000L;

    private View cursorView;
    private View cursorContainer;
    private ImageView cursorImage;
    private ImageView accurateImage;
    private ImageView lolCursorImage;
    private ImageView attackCursorImage;
    private ImageView ctrlCursorImage;
    private LayoutParams cursorLayout;
    private WindowManager windowManager;
    private LocalServerSocket serverSocket;
    private Choreographer choreographer;
    private Handler mainHandler;
    private ReceiveThread receiveThread;

    // 前台应用监控：仅在 PC 订阅后启动，包名变化时以 JSON 行写入同一 LocalSocket 的输出流
    private final Object foregroundLock = new Object();
    private final List<OutputStream> foregroundSubscribers = new ArrayList<>();
    private HandlerThread foregroundThread;
    private Handler foregroundHandler;
    private boolean foregroundPolling = false;
    private boolean foregroundPermissionWarned = false;
    private long foregroundLastQueryEndMs = 0;
    private long foregroundLastEventTimeMs = 0;
    private String foregroundLastPackage = "";

    // 接收线程写入、主线程读取的最新坐标状态，统一在 stateLock 下访问
    private final Object stateLock = new Object();
    private int pendingX = 0;
    private int pendingY = 0;
    private boolean pendingGameMap = true;
    private boolean pendingLolCursor = false;
    private boolean pendingAttackCursor = false;
    private boolean pendingCtrlCursor = false;
    private boolean hasPending = false;
    private boolean frameScheduled = false;
    private boolean keepWarmPosted = false;
    private boolean activityPosted = false;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private volatile boolean destroyed = false;

    // 以下字段只在主线程访问
    private boolean appliedAccurate = true;
    private boolean appliedLolCursor = false;
    private boolean appliedAttackCursor = false;
    private boolean appliedCtrlCursor = false;
    private int appliedWindowX = Integer.MIN_VALUE;
    private int appliedWindowY = Integer.MIN_VALUE;
    private int appliedCursorX = -1;
    private int appliedCursorY = -1;
    private boolean cursorShown = false;
    private long lastActivityUptimeMs = 0;

    // 屏幕真实像素尺寸：PC 端发来的是 [0,1] 归一化坐标，在这里按本机屏幕还原
    private int screenWidth = 0;
    private int screenHeight = 0;

    private static final String NOTIFICATION_CHANNEL_ID = "com.chetbox.mousecursor";
    private static final String NOTIFICATION_CHANNEL_NAME = "鼠标指针服务";
    private static final int NOTIFICATION_ID = 110;

    // 指针形态（供首页状态区展示）
    public static final int MODE_ARROW = 0;
    public static final int MODE_ACCURATE = 1;
    public static final int MODE_LOL = 2;
    public static final int MODE_ATTACK = 3;
    public static final int MODE_CTRL = 4;

    // 进程内只读状态快照：主界面与前台服务在同一进程，直接读取即可
    public static final class Status
    {
        public final boolean running;
        public final int mode;
        public final int clients;
        public final long lastPcDataUptimeMs;

        Status(boolean running, int mode, int clients, long lastPcDataUptimeMs)
        {
            this.running = running;
            this.mode = mode;
            this.clients = clients;
            this.lastPcDataUptimeMs = lastPcDataUptimeMs;
        }
    }

    private static final Object STATUS_LOCK = new Object();
    private static boolean sRunning = false;
    private static int sMode = MODE_ACCURATE;
    private static final Set<Object> sClients = new HashSet<Object>();
    private static long sLastPcDataUptimeMs = 0L;
    private static volatile Status sStatus = new Status(false, MODE_ACCURATE, 0, 0L);

    public static Status getStatus()
    {
        return sStatus;
    }

    private static void setRunningStatus(boolean running)
    {
        synchronized (STATUS_LOCK) {
            sRunning = running;
            publishStatusLocked();
        }
    }

    private static void setPointerModeStatus(int mode)
    {
        synchronized (STATUS_LOCK) {
            if (sMode == mode) {
                return;
            }
            sMode = mode;
            publishStatusLocked();
        }
    }

    private static void registerClient(Object client)
    {
        synchronized (STATUS_LOCK) {
            sClients.add(client);
            publishStatusLocked();
        }
    }

    private static void unregisterClient(Object client)
    {
        synchronized (STATUS_LOCK) {
            if (sClients.remove(client)) {
                publishStatusLocked();
            }
        }
    }

    // 服务停止时清空连接记录；旧连接线程随后退出时按对象身份移除，不会误减新连接
    private static void clearClientsStatus()
    {
        synchronized (STATUS_LOCK) {
            if (!sClients.isEmpty()) {
                sClients.clear();
                publishStatusLocked();
            }
        }
    }

    // 限频发布，避免高频鼠标帧反复分配快照；精确到约 250ms 足够状态展示使用
    private static void markPcData()
    {
        final long now = SystemClock.uptimeMillis();
        synchronized (STATUS_LOCK) {
            if (sLastPcDataUptimeMs != 0L && now - sLastPcDataUptimeMs < 250) {
                return;
            }
            sLastPcDataUptimeMs = now;
            publishStatusLocked();
        }
    }

    private static void publishStatusLocked()
    {
        sStatus = new Status(sRunning, sMode, sClients.size(), sLastPcDataUptimeMs);
    }

    private final Runnable scheduleFrameRunnable = new Runnable() {
        @Override
        public void run() {
            if (!destroyed) {
                choreographer.postFrameCallback(MouseAccessibilityService.this);
            }
        }
    };

    private final Runnable keepWarmRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (stateLock) {
                keepWarmPosted = false;
            }
            if (destroyed) {
                return;
            }
            // 心跳保活：只在箭头模式且指针可见时做一次轻量重绘，保持主线程/RenderThread/VSYNC 热态；
            // 空闲隐藏或 accurate 模式下不重绘，避免无意义耗电
            if (cursorShown && !appliedAccurate) {
                cursorContainer.postInvalidateOnAnimation();
            }
        }
    };

    private final Runnable cursorActivityRunnable = new Runnable() {
        @Override
        public void run() {
            synchronized (stateLock) {
                activityPosted = false;
            }
            if (destroyed) {
                return;
            }
            lastActivityUptimeMs = SystemClock.uptimeMillis();
            if (!cursorShown) {
                cursorView.setVisibility(View.VISIBLE);
                cursorShown = true;
            }
        }
    };

    private final Runnable idleCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            checkIdleAndHide();
            mainHandler.postDelayed(this, IDLE_CHECK_INTERVAL_MS);
        }
    };

    @Override
    @RequiresApi(api = Build.VERSION_CODES.O)
    public void onCreate() {
        super.onCreate();
        // 主线程也提到 display 优先级，降低心跳唤醒/首帧应用的调度延迟
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Exception e) {
            Log.w(TAG, "设置主线程优先级失败: " + e.getMessage());
        }
        choreographer = Choreographer.getInstance();
        mainHandler = new Handler(Looper.getMainLooper());
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

        // overlay 坐标基于整块屏幕(含系统栏)，所以取真实分辨率而非可用区域
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        Log.i(TAG, "screen size: " + screenWidth + "x" + screenHeight);

        initMouseCursor();
        receiveThread = new ReceiveThread();

        foregroundThread = new HandlerThread("mouse-cursor-foreground");
        foregroundThread.start();
        foregroundHandler = new Handler(foregroundThread.getLooper());
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (destroyed) {
            return;
        }
        int x;
        int y;
        boolean gameMap;
        boolean lolCursor;
        boolean attackCursor;
        boolean ctrlCursor;
        boolean hasData;
        synchronized (stateLock) {
            hasData = hasPending;
            x = pendingX;
            y = pendingY;
            gameMap = pendingGameMap;
            lolCursor = pendingLolCursor;
            attackCursor = pendingAttackCursor;
            ctrlCursor = pendingCtrlCursor;
            hasPending = false;
            frameScheduled = false;
        }
        if (hasData) {
            applyPosition(x, y, gameMap, lolCursor, attackCursor, ctrlCursor);
        }
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.O)
    public void onDestroy() {
        setRunningStatus(false);
        clearClientsStatus();
        destroyed = true;
        stopForegroundMonitor();
        if (mainHandler != null) {
            mainHandler.removeCallbacks(scheduleFrameRunnable);
            mainHandler.removeCallbacks(keepWarmRunnable);
            mainHandler.removeCallbacks(cursorActivityRunnable);
            mainHandler.removeCallbacks(idleCheckRunnable);
        }
        if (choreographer != null) {
            choreographer.removeFrameCallback(this);
        }
        if (windowManager != null && cursorView != null && cursorView.getWindowId() != null) {
            windowManager.removeView(cursorView);
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException e) {
                Log.e(TAG, "socket关闭异常");
            }
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void enqueuePosition(int px, int py, boolean gameMap, boolean lolCursor, boolean attackCursor, boolean ctrlCursor) {
        boolean needSchedule = false;
        synchronized (stateLock) {
            pendingX = px;
            pendingY = py;
            pendingGameMap = gameMap;
            pendingLolCursor = lolCursor;
            pendingAttackCursor = attackCursor;
            pendingCtrlCursor = ctrlCursor;
            hasPending = true;
            if (!frameScheduled) {
                frameScheduled = true;
                needSchedule = true;
            }
        }
        if (needSchedule) {
            mainHandler.post(scheduleFrameRunnable);
        }
    }

    // 接收线程收到 KEEPALIVE 心跳时调用：唤醒主线程做一次轻量保活，不改变坐标与空闲计时
    private void keepWarm() {
        boolean needPost = false;
        synchronized (stateLock) {
            if (!keepWarmPosted) {
                keepWarmPosted = true;
                needPost = true;
            }
        }
        if (needPost) {
            mainHandler.post(keepWarmRunnable);
        }
    }

    // 接收线程收到 ACTIVITY 活动帧时调用：唤醒主线程刷新空闲计时并重新显示指针
    private void postCursorActivity() {
        boolean needPost = false;
        synchronized (stateLock) {
            if (!activityPosted) {
                activityPosted = true;
                needPost = true;
            }
        }
        if (needPost) {
            mainHandler.post(cursorActivityRunnable);
        }
    }

    private int centeredX(ImageView view) {
        Drawable drawable = view.getDrawable();
        int width = drawable != null ? drawable.getIntrinsicWidth() : 0;
        return (screenWidth - width) / 2;
    }

    private int centeredY(ImageView view) {
        Drawable drawable = view.getDrawable();
        int height = drawable != null ? drawable.getIntrinsicHeight() : 0;
        return (screenHeight - height) / 2;
    }

    // LOL 指针 / 普攻红剑均以左上角尖端为热点，直接对齐屏幕中心（与 accurate 准星中心一致）
    private int lolHotspotOffsetX() {
        Drawable drawable = lolCursorImage.getDrawable();
        int width = drawable != null ? drawable.getIntrinsicWidth() : 0;
        return Math.round(width * LOL_CURSOR_HOTSPOT_X / LOL_CURSOR_SOURCE_SIZE);
    }

    private int lolHotspotOffsetY() {
        Drawable drawable = lolCursorImage.getDrawable();
        int height = drawable != null ? drawable.getIntrinsicHeight() : 0;
        return Math.round(height * LOL_CURSOR_HOTSPOT_Y / LOL_CURSOR_SOURCE_SIZE);
    }

    private int attackHotspotOffsetX() {
        Drawable drawable = attackCursorImage.getDrawable();
        int width = drawable != null ? drawable.getIntrinsicWidth() : 0;
        return Math.round(width * ATTACK_CURSOR_HOTSPOT_X / LOL_CURSOR_SOURCE_SIZE);
    }

    private int attackHotspotOffsetY() {
        Drawable drawable = attackCursorImage.getDrawable();
        int height = drawable != null ? drawable.getIntrinsicHeight() : 0;
        return Math.round(height * ATTACK_CURSOR_HOTSPOT_Y / LOL_CURSOR_SOURCE_SIZE);
    }

    private int ctrlHotspotOffsetX() {
        Drawable drawable = ctrlCursorImage.getDrawable();
        int width = drawable != null ? drawable.getIntrinsicWidth() : 0;
        return Math.round(width * CTRL_CURSOR_HOTSPOT_X / LOL_CURSOR_SOURCE_SIZE);
    }

    private int ctrlHotspotOffsetY() {
        Drawable drawable = ctrlCursorImage.getDrawable();
        int height = drawable != null ? drawable.getIntrinsicHeight() : 0;
        return Math.round(height * CTRL_CURSOR_HOTSPOT_Y / LOL_CURSOR_SOURCE_SIZE);
    }

    // 仅在主线程、每个 VSYNC 最多调用一次：把该帧前的最新坐标应用到 translation，
    // 不逐事件排队，也不再调用 WindowManager.updateViewLayout
    private void applyPosition(int x, int y, boolean gameMap, boolean lolCursor, boolean attackCursor, boolean ctrlCursor) {
        if (destroyed) {
            return;
        }
        final boolean accurate = gameMap;
        final boolean lol = lolCursor;
        // Ctrl+左键直接注入触摸期间优先显示 Ctrl 指针，其次才是普攻红剑
        final boolean ctrl = lol && ctrlCursor;
        final boolean attack = lol && attackCursor && !ctrl;
        final int targetX;
        final int targetY;
        if (lol) {
            // gameMap 置位时居中显示，否则像默认箭头一样跟随鼠标坐标
            final int baseX = accurate ? screenWidth / 2 : x;
            final int baseY = accurate ? screenHeight / 2 : y;
            if (ctrl) {
                targetX = baseX - ctrlHotspotOffsetX();
                targetY = baseY - ctrlHotspotOffsetY();
            } else if (attack) {
                targetX = baseX - attackHotspotOffsetX();
                targetY = baseY - attackHotspotOffsetY();
            } else {
                targetX = baseX - lolHotspotOffsetX();
                targetY = baseY - lolHotspotOffsetY();
            }
        } else if (accurate) {
            // 沿用原 accurate 悬浮窗 Gravity.CENTER 的效果：图标居中显示
            targetX = centeredX(accurateImage);
            targetY = centeredY(accurateImage);
        } else {
            targetX = x;
            targetY = y;
        }

        final long now = SystemClock.uptimeMillis();

        if (accurate != appliedAccurate || lol != appliedLolCursor || attack != appliedAttackCursor
                || ctrl != appliedCtrlCursor) {
            appliedAccurate = accurate;
            appliedLolCursor = lol;
            appliedAttackCursor = attack;
            appliedCtrlCursor = ctrl;
            cursorImage.setVisibility((!accurate && !lol) ? View.VISIBLE : View.GONE);
            accurateImage.setVisibility((accurate && !lol) ? View.VISIBLE : View.GONE);
            lolCursorImage.setVisibility((lol && !ctrl && !attack) ? View.VISIBLE : View.GONE);
            attackCursorImage.setVisibility(attack ? View.VISIBLE : View.GONE);
            ctrlCursorImage.setVisibility(ctrl ? View.VISIBLE : View.GONE);

            final int mode;
            if (lol) {
                if (ctrl) {
                    mode = MODE_CTRL;
                } else {
                    mode = attack ? MODE_ATTACK : MODE_LOL;
                }
            } else if (accurate) {
                mode = MODE_ACCURATE;
            } else {
                mode = MODE_ARROW;
            }
            setPointerModeStatus(mode);
        }

        if (!cursorShown) {
            cursorView.setVisibility(View.VISIBLE);
            cursorShown = true;
            lastActivityUptimeMs = now;
        }

        if (targetX != appliedWindowX || targetY != appliedWindowY) {
            appliedWindowX = targetX;
            appliedWindowY = targetY;
            cursorContainer.setTranslationX(targetX);
            cursorContainer.setTranslationY(targetY);
        }

        appliedCursorX = x;
        appliedCursorY = y;
        // 任意非心跳坐标帧都视为活动：准心坐标固定在中心，不能只看坐标变化
        lastActivityUptimeMs = now;
    }

    private void checkIdleAndHide() {
        if (!cursorShown) {
            return;
        }
        if (SystemClock.uptimeMillis() - lastActivityUptimeMs >= IDLE_HIDE_TIMEOUT_MS) {
            cursorView.setVisibility(View.INVISIBLE);
            cursorShown = false;
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private void initMouseCursor() {
        cursorView = View.inflate(getBaseContext(), R.layout.cursor, null);
        cursorContainer = cursorView.findViewById(R.id.cursorContainer);
        cursorImage = cursorView.findViewById(R.id.cursorImage);
        accurateImage = cursorView.findViewById(R.id.accurateImage);
        lolCursorImage = cursorView.findViewById(R.id.lolCursorImage);
        attackCursorImage = cursorView.findViewById(R.id.attackCursorImage);
        ctrlCursorImage = cursorView.findViewById(R.id.ctrlCursorImage);

        // 全屏透明悬浮窗只创建一次；指针在窗口内部用 translation 移动，避免每次移动都触发 WMS relayout
        cursorLayout = new LayoutParams(
                screenWidth,
                screenHeight,
                LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE |
                        LayoutParams.FLAG_NOT_TOUCHABLE |
                        LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                        LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
        );
        cursorLayout.gravity = Gravity.TOP | Gravity.START;
        cursorLayout.x = 0;
        cursorLayout.y = 0;

        // 初始状态与原实现一致：gameMap 默认 true，显示居中的 accurate 图案
        cursorImage.setVisibility(View.GONE);
        accurateImage.setVisibility(View.VISIBLE);
        lolCursorImage.setVisibility(View.GONE);
        attackCursorImage.setVisibility(View.GONE);
        ctrlCursorImage.setVisibility(View.GONE);
        int initX = centeredX(accurateImage);
        int initY = centeredY(accurateImage);
        cursorContainer.setTranslationX(initX);
        cursorContainer.setTranslationY(initY);
        appliedWindowX = initX;
        appliedWindowY = initY;
        appliedAccurate = true;
        cursorShown = true;
        lastActivityUptimeMs = SystemClock.uptimeMillis();
        setPointerModeStatus(MODE_ACCURATE);
    }

    private final Runnable foregroundPollRunnable = new Runnable() {
        @Override
        public void run() {
            boolean hasSubscribers;
            synchronized (foregroundLock) {
                hasSubscribers = !foregroundSubscribers.isEmpty();
            }
            if (destroyed || !hasSubscribers) {
                foregroundPolling = false;
                return;
            }
            pollForeground();
            if (!destroyed && foregroundHandler != null) {
                foregroundHandler.postDelayed(this, FOREGROUND_POLL_INTERVAL_MS);
            } else {
                foregroundPolling = false;
            }
        }
    };

    private void subscribeForeground(final OutputStream output) {
        if (output == null || foregroundHandler == null) {
            return;
        }
        foregroundHandler.post(new Runnable() {
            @Override
            public void run() {
                boolean added = false;
                synchronized (foregroundLock) {
                    if (!foregroundSubscribers.contains(output)) {
                        foregroundSubscribers.add(output);
                        added = true;
                    }
                }
                if (added && !foregroundLastPackage.isEmpty()) {
                    writeForegroundLine(output, buildForegroundLine(foregroundLastPackage));
                }
                if (!foregroundPolling && foregroundHandler != null) {
                    foregroundPolling = true;
                    foregroundHandler.removeCallbacks(foregroundPollRunnable);
                    foregroundHandler.post(foregroundPollRunnable);
                }
            }
        });
    }

    private void unsubscribeForeground(final OutputStream output) {
        if (output == null || foregroundHandler == null) {
            return;
        }
        foregroundHandler.post(new Runnable() {
            @Override
            public void run() {
                synchronized (foregroundLock) {
                    foregroundSubscribers.remove(output);
                }
            }
        });
    }

    private void stopForegroundMonitor() {
        if (foregroundHandler != null) {
            foregroundHandler.removeCallbacks(foregroundPollRunnable);
            foregroundHandler.removeCallbacksAndMessages(null);
        }
        synchronized (foregroundLock) {
            foregroundSubscribers.clear();
        }
        if (foregroundThread != null) {
            foregroundThread.quitSafely();
            foregroundThread = null;
        }
        foregroundHandler = null;
        foregroundPolling = false;
    }

    private boolean hasUsageStatsPermission() {
        try {
            AppOpsManager appOps = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) {
                return false;
            }
            final int mode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mode = appOps.unsafeCheckOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            } else {
                mode = appOps.checkOpNoThrow(
                        AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    private void pollForeground() {
        if (!hasUsageStatsPermission()) {
            if (!foregroundPermissionWarned) {
                foregroundPermissionWarned = true;
                Log.w(TAG, "Usage access permission not granted; foreground app reporting disabled");
            }
            return;
        }
        foregroundPermissionWarned = false;

        UsageStatsManager usageStatsManager =
                (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
        if (usageStatsManager == null) {
            return;
        }

        final long now = System.currentTimeMillis();
        final long begin = foregroundLastQueryEndMs > 0
                ? Math.max(0, foregroundLastQueryEndMs - 2000)
                : now - FOREGROUND_INITIAL_LOOKBACK_MS;
        UsageEvents events = usageStatsManager.queryEvents(begin, now);
        foregroundLastQueryEndMs = now;
        if (events == null) {
            return;
        }

        String bestPackage = null;
        long bestTime = foregroundLastEventTimeMs;
        UsageEvents.Event event = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            final int type = event.getEventType();
            if (type != UsageEvents.Event.ACTIVITY_RESUMED
                    && type != UsageEvents.Event.MOVE_TO_FOREGROUND) {
                continue;
            }
            final long time = event.getTimeStamp();
            final String pkg = event.getPackageName();
            if (pkg != null && !pkg.isEmpty() && time >= bestTime) {
                bestTime = time;
                bestPackage = pkg;
            }
        }

        if (bestPackage == null) {
            return;
        }
        if (getPackageName().equals(bestPackage)) {
            // 忽略自身（MainActivity/StartServiceActivity）短暂切前台，避免触发 PC 端键位脚本切换
            return;
        }
        foregroundLastEventTimeMs = bestTime;
        if (!bestPackage.equals(foregroundLastPackage)) {
            foregroundLastPackage = bestPackage;
            broadcastForeground(bestPackage);
        }
    }

    private void broadcastForeground(String packageName) {
        final String line = buildForegroundLine(packageName);
        if (line == null) {
            return;
        }
        final List<OutputStream> subscribers;
        synchronized (foregroundLock) {
            subscribers = new ArrayList<>(foregroundSubscribers);
        }
        for (OutputStream output : subscribers) {
            if (!writeForegroundLine(output, line)) {
                synchronized (foregroundLock) {
                    foregroundSubscribers.remove(output);
                }
            }
        }
    }

    private String buildForegroundLine(String packageName) {
        try {
            JSONObject json = new JSONObject();
            json.put("type", "foreground");
            json.put("pkg", packageName);
            json.put("ts", System.currentTimeMillis());
            return json.toString() + "\n";
        } catch (Exception e) {
            return null;
        }
    }

    private boolean writeForegroundLine(OutputStream output, String line) {
        if (output == null || line == null) {
            return false;
        }
        try {
            synchronized (output) {
                output.write(line.getBytes(StandardCharsets.UTF_8));
                output.flush();
            }
            return true;
        } catch (Exception e) {
            Log.d(TAG, "foreground write failed: " + e.getMessage());
            return false;
        }
    }

    private boolean writePongLine(OutputStream output, long sequence) {
        if (output == null) {
            return false;
        }
        try {
            final String line = "{\"type\":\"pong\",\"seq\":" + sequence + "}\n";
            synchronized (output) {
                output.write(line.getBytes(StandardCharsets.UTF_8));
                output.flush();
            }
            return true;
        } catch (Exception e) {
            Log.d(TAG, "pong write failed: " + e.getMessage());
            return false;
        }
    }

    private class ServerThread implements Runnable {
        // 该线程所处理的Socket对应的输入流
        private final DataInputStream input;
        private final OutputStream output;
        private final byte[] packet = new byte[CURSOR_PACKET_SIZE];
        private final ByteBuffer packetBuffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        private boolean subscribedForeground = false;

        public ServerThread(LocalSocket socket) throws IOException {
            Log.i(TAG, "连接成功建立！");
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
            registerClient(this);
        }

        @Override
        public void run() {
            // 接收/解析线程提到 display 优先级，降低高负载下的唤醒延迟
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            } catch (Exception e) {
                Log.w(TAG, "设置接收线程优先级失败: " + e.getMessage());
            }

            try {
                while (!destroyed) {
                    try {
                        input.readFully(packet);
                    } catch (EOFException e) {
                        Log.i(TAG, "连接已关闭");
                        break;
                    } catch (IOException e) {
                        Log.e(TAG, "IO异常", e);
                        break;
                    }
                    markPcData();

                    try {
                        packetBuffer.clear();
                        // 固定 12 字节：前 8 字节在普通帧里是 float x/y，在 PING 帧里是 uint32 序号 + 保留字段。
                        // 先按原始 int 读出，避免 PING 帧的整型位模式被当作浮点解读而失真。
                        final int raw0 = packetBuffer.getInt();
                        final int raw1 = packetBuffer.getInt();
                        final int flags = packetBuffer.getInt();
                        if ((flags & CURSOR_FLAG_PING) != 0) {
                            // 只读回环探测：不移动指针、不改任何状态，立即回传序号
                            final long sequence = raw0 & 0xffffffffL;
                            writePongLine(output, sequence);
                            continue;
                        }
                        if ((flags & CURSOR_FLAG_SUBSCRIBE_FG) != 0 && !subscribedForeground) {
                            subscribedForeground = true;
                            subscribeForeground(output);
                        }
                        if ((flags & CURSOR_FLAG_KEEPALIVE) != 0) {
                            if ((flags & CURSOR_FLAG_ACTIVITY) != 0) {
                                // 活动心跳：只刷新空闲计时/重新显示，不更新指针坐标
                                postCursorActivity();
                            } else {
                                // 心跳帧只做链路/线程保活，不更新指针坐标，也不重置空闲隐藏
                                keepWarm();
                            }
                            continue;
                        }
                        // 客户端发的是 [0,1] 归一化坐标，按本机屏幕真实尺寸还原。
                        // 这样 PC 端改视频分辨率(1080/1920/original)都不会造成指针位置错位。
                        final float nx = Float.intBitsToFloat(raw0);
                        final float ny = Float.intBitsToFloat(raw1);
                        final boolean gameMap = (flags & CURSOR_FLAG_GAME_MAP) != 0;
                        final boolean lolCursor = (flags & CURSOR_FLAG_LOL_CURSOR) != 0;
                        final boolean attackCursor = (flags & CURSOR_FLAG_ATTACK_CURSOR) != 0;
                        final boolean ctrlCursor = (flags & CURSOR_FLAG_CTRL_CURSOR) != 0;
                        final int px = (int) Math.round(nx * screenWidth);
                        final int py = (int) Math.round(ny * screenHeight);
                        final int clampedX = Math.max(0, Math.min(screenWidth - 1, px));
                        final int clampedY = Math.max(0, Math.min(screenHeight - 1, py));
                        enqueuePosition(clampedX, clampedY, gameMap, lolCursor, attackCursor, ctrlCursor);
                    } catch (Exception e) {
                        Log.e(TAG, "数据解析异常", e);
                    }
                }
                if (subscribedForeground) {
                    unsubscribeForeground(output);
                }
            } finally {
                unregisterClient(this);
            }
        }
    }

    private class ReceiveThread extends Thread {
        @Override
        public void run() {
            try {
                serverSocket = new LocalServerSocket("mouse-cursor");
            } catch (IOException e) {
                Log.e(TAG, "ServerSocket创建异常" + e.getMessage());
                return;
            }
            while (!destroyed) {
                try {
                    Log.d(TAG, "等待连接");
                    LocalSocket localSocket = serverSocket.accept();
                    new Thread(new ServerThread(localSocket)).start();
                } catch (Exception e) {
                    Log.e(TAG, "Socket连接异常：" + e.getMessage());
                    if (destroyed) {
                        break;
                    }
                }
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        Log.d(TAG, "onStartCommand()");

        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel chan = new NotificationChannel(
                    NOTIFICATION_CHANNEL_ID, NOTIFICATION_CHANNEL_NAME, NotificationManager.IMPORTANCE_NONE);
            chan.setLightColor(Color.BLUE);
            chan.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            manager.createNotificationChannel(chan);
        }

        Notification notification = new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setOngoing(true)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("鼠标指针后台服务")
                .setPriority(NotificationManager.IMPORTANCE_MIN)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();

        // Android 14 起必须显式传入与 manifest 中 foregroundServiceType 一致的类型，否则会抛异常
        int foregroundServiceType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                : 0;
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType);

        // 服务被重复启动时只初始化一次视图、接收线程与空闲检查
        if (started.compareAndSet(false, true)) {
            if (cursorView.getWindowId() == null) {
                windowManager.addView(cursorView, cursorLayout);
            }
            receiveThread.start();
            mainHandler.postDelayed(idleCheckRunnable, IDLE_CHECK_INTERVAL_MS);
        }
        setRunningStatus(true);
        return START_STICKY;
    }

}
