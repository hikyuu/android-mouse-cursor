package com.chetbox.mousecursor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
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

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

public class MouseAccessibilityService extends Service implements Choreographer.FrameCallback {

    private static final String TAG = MouseAccessibilityService.class.getName();

    private static final long IDLE_HIDE_TIMEOUT_MS = 5000;
    private static final long IDLE_CHECK_INTERVAL_MS = 1000;

    // 二进制帧：小端 float x(4) + float y(4) + uint32 flags(4) = 12 字节
    // 与 PC 端 QtScrcpyCore/src/device/mouse/mouse.cpp 的 sendPos 对应
    private static final int CURSOR_PACKET_SIZE = 12;
    private static final int CURSOR_FLAG_GAME_MAP = 0x1;

    private View cursorView;
    private View cursorContainer;
    private ImageView cursorImage;
    private ImageView accurateImage;
    private LayoutParams cursorLayout;
    private WindowManager windowManager;
    private LocalServerSocket serverSocket;
    private Choreographer choreographer;
    private Handler mainHandler;
    private ReceiveThread receiveThread;

    // 接收线程写入、主线程读取的最新坐标状态，统一在 stateLock 下访问
    private final Object stateLock = new Object();
    private int pendingX = 0;
    private int pendingY = 0;
    private boolean pendingGameMap = true;
    private boolean hasPending = false;
    private boolean frameScheduled = false;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private volatile boolean destroyed = false;

    // 以下字段只在主线程访问
    private boolean appliedAccurate = true;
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

    private final Runnable scheduleFrameRunnable = new Runnable() {
        @Override
        public void run() {
            if (!destroyed) {
                choreographer.postFrameCallback(MouseAccessibilityService.this);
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
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (destroyed) {
            return;
        }
        int x;
        int y;
        boolean gameMap;
        boolean hasData;
        synchronized (stateLock) {
            hasData = hasPending;
            x = pendingX;
            y = pendingY;
            gameMap = pendingGameMap;
            hasPending = false;
            frameScheduled = false;
        }
        if (hasData) {
            applyPosition(x, y, gameMap);
        }
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.O)
    public void onDestroy() {
        destroyed = true;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(scheduleFrameRunnable);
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

    private void enqueuePosition(int px, int py, boolean gameMap) {
        boolean needSchedule = false;
        synchronized (stateLock) {
            pendingX = px;
            pendingY = py;
            pendingGameMap = gameMap;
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

    // 仅在主线程、每个 VSYNC 最多调用一次：把该帧前的最新坐标应用到 translation，
    // 不逐事件排队，也不再调用 WindowManager.updateViewLayout
    private void applyPosition(int x, int y, boolean gameMap) {
        if (destroyed) {
            return;
        }
        final boolean accurate = gameMap;
        final int targetX;
        final int targetY;
        if (accurate) {
            // 沿用原 accurate 悬浮窗 Gravity.CENTER 的效果：图标居中显示
            targetX = centeredX(accurateImage);
            targetY = centeredY(accurateImage);
        } else {
            targetX = x;
            targetY = y;
        }

        final long now = SystemClock.uptimeMillis();

        if (accurate != appliedAccurate) {
            appliedAccurate = accurate;
            cursorImage.setVisibility(accurate ? View.GONE : View.VISIBLE);
            accurateImage.setVisibility(accurate ? View.VISIBLE : View.GONE);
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

        if (accurate) {
            // accurate 模式沿用原逻辑：不做空闲隐藏
            lastActivityUptimeMs = now;
        } else if (x != appliedCursorX || y != appliedCursorY) {
            appliedCursorX = x;
            appliedCursorY = y;
            lastActivityUptimeMs = now;
        }
    }

    private void checkIdleAndHide() {
        if (!cursorShown || appliedAccurate) {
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
        int initX = centeredX(accurateImage);
        int initY = centeredY(accurateImage);
        cursorContainer.setTranslationX(initX);
        cursorContainer.setTranslationY(initY);
        appliedWindowX = initX;
        appliedWindowY = initY;
        appliedAccurate = true;
        cursorShown = true;
        lastActivityUptimeMs = SystemClock.uptimeMillis();
    }

    private class ServerThread implements Runnable {
        // 该线程所处理的Socket对应的输入流
        private final DataInputStream input;
        private final byte[] packet = new byte[CURSOR_PACKET_SIZE];
        private final ByteBuffer packetBuffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);

        public ServerThread(LocalSocket socket) throws IOException {
            Log.i(TAG, "连接成功建立！");
            input = new DataInputStream(socket.getInputStream());
        }

        @Override
        public void run() {
            // 接收/解析线程提到 display 优先级，降低高负载下的唤醒延迟
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            } catch (Exception e) {
                Log.w(TAG, "设置接收线程优先级失败: " + e.getMessage());
            }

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

                try {
                    packetBuffer.clear();
                    // 客户端发的是 [0,1] 归一化坐标，按本机屏幕真实尺寸还原。
                    // 这样 PC 端改视频分辨率(1080/1920/original)都不会造成指针位置错位。
                    final float nx = packetBuffer.getFloat();
                    final float ny = packetBuffer.getFloat();
                    final int flags = packetBuffer.getInt();
                    final boolean gameMap = (flags & CURSOR_FLAG_GAME_MAP) != 0;
                    final int px = (int) Math.round(nx * screenWidth);
                    final int py = (int) Math.round(ny * screenHeight);
                    final int clampedX = Math.max(0, Math.min(screenWidth - 1, px));
                    final int clampedY = Math.max(0, Math.min(screenHeight - 1, py));
                    enqueuePosition(clampedX, clampedY, gameMap);
                } catch (Exception e) {
                    Log.e(TAG, "数据解析异常", e);
                }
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
        return START_STICKY;
    }

}
