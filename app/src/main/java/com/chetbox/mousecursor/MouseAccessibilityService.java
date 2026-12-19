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
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class MouseAccessibilityService extends Service implements Choreographer.FrameCallback{

    private static final String TAG = MouseAccessibilityService.class.getName();

    private View cursorView;
    private View accurateView;
    private LayoutParams cursorLayout;
    private LayoutParams accurateLayout;
    private WindowManager windowManager;
    private NotificationManager notificationManager;
    private LocalServerSocket serverSocket;
    private final AtomicInteger cursorX = new AtomicInteger(0);
    private final AtomicInteger cursorY = new AtomicInteger(0);
    private final AtomicInteger cursorStopTime = new AtomicInteger(0);
    private final AtomicReference<LocalSocket> socket = new AtomicReference<>();
    private final AtomicInteger localAccurateMode = new AtomicInteger(0);
    private Choreographer choreographer;
    private final AtomicBoolean gameMap = new AtomicBoolean(true);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private ReceiveThread receiveThread;
    // 屏幕真实像素尺寸：PC 端发来的是 [0,1] 归一化坐标，在这里按本机屏幕还原
    private int screenWidth = 0;
    private int screenHeight = 0;

    private static final String NOTIFICATION_CHANNEL_ID = "com.chetbox.mousecursor";
    private static final String NOTIFICATION_CHANNEL_NAME = "鼠标指针服务";
    private static final int NOTIFICATION_ID = 110;

    @Override
    @RequiresApi(api = Build.VERSION_CODES.O)
    public void onCreate() {
//        Log.d(TAG, "onCreate()");
        super.onCreate();
        // 初始化 Choreographer
        choreographer = Choreographer.getInstance();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

        // overlay 坐标基于整块屏幕(含系统栏)，所以取真实分辨率而非可用区域
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        Log.i(TAG, "screen size: " + screenWidth + "x" + screenHeight);

        initMouseCursor();
        initAccurate();

//        int LAYOUT_FLAG;
//        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
//            LAYOUT_FLAG = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
//        } else {
//            LAYOUT_FLAG = WindowManager.LayoutParams.TYPE_PHONE;
//        }
        receiveThread = new ReceiveThread();
    }

    @Override
    public void doFrame(long frameTimeNanos) {
//        Log.d(TAG, "同步");
        // 1. 更新视图位置（仅在 VSYNC 信号到来时执行）
        try {
            if (localAccurateMode.get() != 2 &&localAccurateMode.get() != (gameMap.get() ? 1 : 0)) {
                 if (gameMap.get()) {
//                    accurateView.setVisibility(View.VISIBLE);
                    cursorView.setVisibility(View.INVISIBLE);
                    localAccurateMode.set(1);
                } else {
                     accurateView.setVisibility(View.INVISIBLE);
                     cursorView.setVisibility(View.VISIBLE);
                     localAccurateMode.set(0);
                }
                windowManager.updateViewLayout(accurateView, accurateLayout);
            }
             windowManager.updateViewLayout(cursorView, cursorLayout);
        } catch (NumberFormatException e) {
            Log.e(TAG, "数据转换异常",e);
        }
        // 2. 注册下一次回调，实现持续同步
        choreographer.postFrameCallback(this);
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private void initAccurate() {
        accurateView = View.inflate(getBaseContext(), R.layout.accurate, null);
        accurateView.setVisibility(View.INVISIBLE);
        accurateLayout = new LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                        LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
        );
        accurateLayout.gravity = Gravity.CENTER;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private void initMouseCursor() {
        cursorView = View.inflate(getBaseContext(), R.layout.cursor, null);

        cursorLayout = new LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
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
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        choreographer.removeFrameCallback(this); // 移除 VSYNC 回调

        if (windowManager != null) {
            if (cursorView != null) {
            windowManager.removeView(cursorView);
            }
            if (accurateView != null) {
                windowManager.removeView(accurateView);
            }
        }
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException e) {
                Log.e(TAG, "socket关闭异常");
            }
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private class ServerThread implements Runnable {
        //定义当前线程所处理的Socket
        // private Socket socket = null;
        // 该线程所处理的Socket对应的输入流
        private final BufferedReader reader;

        private final  OutputStream senderOutput;

        public ServerThread(LocalSocket socket) throws IOException {
            Log.i(TAG, "连接成功建立！");
            InputStream input = socket.getInputStream();
            reader = new BufferedReader(new InputStreamReader(input));
            this.senderOutput = socket.getOutputStream();
        }

        @Override
        public void run() {
            try {
                String receivedData;
                // 循环读取数据
                while ((receivedData = reader.readLine()) != null) {
                    try {
                        JSONObject jsonObject = new JSONObject(receivedData);
                        // 客户端发的是 [0,1] 归一化坐标，按本机屏幕真实尺寸还原。
                        // 这样 PC 端改视频分辨率(1080/1920/original)都不会造成指针位置错位。
                        final int px = (int) Math.round(jsonObject.getDouble("x") * screenWidth);
                        final int py = (int) Math.round(jsonObject.getDouble("y") * screenHeight);
                        cursorLayout.x = Math.max(0, Math.min(screenWidth - 1, px));
                        cursorLayout.y = Math.max(0, Math.min(screenHeight - 1, py));
                        gameMap.set(jsonObject.getBoolean("gameMap"));
                        if (localAccurateMode.get() == 2) {
                            localAccurateMode.set(-1);
                        }
                    }catch (JSONException e) {
                        Log.e(TAG, "JSON解析异常", e);
                        Log.e(TAG, "JSON数据:"+receivedData);
                    }
                    catch (Exception e) {
                        Log.e(TAG, "未知异常", e);
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "IO异常", e);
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
            ScheduledExecutorService socketSchedule = Executors.newSingleThreadScheduledExecutor();
            Runnable task = () -> {
                try {
                    new Handler(getMainLooper()).post(() -> {
                        if (localAccurateMode.get() == 0 && cursorX.get() == cursorLayout.x && cursorY.get() == cursorLayout.y) {
                            if (cursorStopTime.get() < 5) {
                                cursorStopTime.incrementAndGet();
                                Log.d(TAG, "鼠标停止时间：" + cursorStopTime.get());
                            } else {
                                cursorView.setVisibility(View.INVISIBLE);
                                localAccurateMode.set(2);
                                windowManager.updateViewLayout(cursorView, cursorLayout);
                            }
                        } else {
                            cursorStopTime.set(0);
                            cursorX.set(cursorLayout.x);
                            cursorY.set(cursorLayout.y);
                        }
                    });
                } catch (Exception e) {
                    Log.e(TAG, "socket schedule 异常" + Arrays.toString(e.getStackTrace()));
                }
            };
            socketSchedule.scheduleWithFixedDelay(task, 0,1, TimeUnit.SECONDS);

            while (true) {
                try {
                    Log.d(TAG, "等待连接");
                    LocalSocket localSocket = serverSocket.accept();
                    new Thread(new ServerThread(localSocket)).start();
                    socket.set(localSocket);
                } catch (Exception e) {
                    Log.e(TAG, "Socket连接异常：" + e.getMessage());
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

        // 服务被重复启动时只初始化一次视图与 VSYNC 回调
        if (started.compareAndSet(false, true)) {
            if (cursorView.getWindowId() == null) {
                windowManager.addView(cursorView, cursorLayout);
                windowManager.addView(accurateView, accurateLayout);
            }
            // 注册 VSYNC 回调
            receiveThread.start();
            choreographer.postFrameCallback(this);
        }
        return START_STICKY;
    }

}
