package com.chetbox.mousecursor;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;

/**
 * 无界面启动入口：由 PC 端通过 adb 启动，只负责拉起鼠标指针前台服务。
 * 未授予悬浮窗权限时退回到 MainActivity 展示授权引导。
 */
public class StartServiceActivity extends Activity {
    private static final String TAG = "StartServiceActivity";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Settings.canDrawOverlays(this)) {
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }
        try {
            Intent service = new Intent(this, MouseAccessibilityService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "start mouse cursor service failed: " + e.getMessage());
        }
        finish();
    }
}
