package com.chetbox.mousecursor;

import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

public class MainActivity extends Activity {

    private static final String TAG = "MainActivity";

    private static final long POLL_INTERVAL_MS = 500;
    private static final long SERVICE_START_SETTLE_MS = 250;
    private static final int MAX_COLUMN_WIDTH_DP = 520;

    private static final int ACTION_NONE = 0;
    private static final int ACTION_OVERLAY = 1;
    private static final int ACTION_SERVICE = 2;

    private static final class TopState {
        final int key;
        final int headlineRes;
        final int bodyRes;
        final int action;
        final int actionLabelRes;

        TopState(int key, int headlineRes, int bodyRes, int action, int actionLabelRes) {
            this.key = key;
            this.headlineRes = headlineRes;
            this.bodyRes = bodyRes;
            this.action = action;
            this.actionLabelRes = actionLabelRes;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());

    private LinearLayout contentColumn;
    private LinearLayout topBlock;
    private TextView statusHeadline;
    private TextView statusBody;
    private Button primaryAction;

    private ImageView checkOverlayIcon;
    private TextView checkOverlayStatus;
    private ImageView checkServiceIcon;
    private TextView checkServiceStatus;
    private ImageView checkPcIcon;
    private TextView checkPcStatus;
    private ImageView checkUsageIcon;
    private TextView checkUsageStatus;
    private TextView checkUsageAction;

    private boolean resumed = false;
    private boolean hasRenderedTop = false;
    private int topGeneration = 0;
    private int lastTopKey = Integer.MIN_VALUE;
    private int currentAction = ACTION_NONE;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (resumed) {
                handler.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        applyColumnWidth();

        primaryAction.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPrimaryAction();
            }
        });
        checkUsageAction.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUsageAccessSettings();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        handler.removeCallbacks(refreshRunnable);

        boolean startRequested = false;
        if (hasOverlayPermission() && !MouseAccessibilityService.getStatus().running) {
            startPointerService();
            startRequested = true;
        }
        if (startRequested) {
            // 等前台服务完成 onStartCommand 再取状态，避免刚启动就闪出“未运行”
            handler.postDelayed(refreshRunnable, SERVICE_START_SETTLE_MS);
        } else {
            refreshRunnable.run();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(refreshRunnable);
        super.onPause();
    }

    private void bindViews() {
        contentColumn = findViewById(R.id.contentColumn);
        topBlock = findViewById(R.id.topBlock);
        statusHeadline = findViewById(R.id.statusHeadline);
        statusBody = findViewById(R.id.statusBody);
        primaryAction = findViewById(R.id.primaryAction);

        checkOverlayIcon = findViewById(R.id.checkOverlayIcon);
        checkOverlayStatus = findViewById(R.id.checkOverlayStatus);
        checkServiceIcon = findViewById(R.id.checkServiceIcon);
        checkServiceStatus = findViewById(R.id.checkServiceStatus);
        checkPcIcon = findViewById(R.id.checkPcIcon);
        checkPcStatus = findViewById(R.id.checkPcStatus);
        checkUsageIcon = findViewById(R.id.checkUsageIcon);
        checkUsageStatus = findViewById(R.id.checkUsageStatus);
        checkUsageAction = findViewById(R.id.checkUsageAction);
    }

    private void applyColumnWidth() {
        // 平板横屏使用双栏布局，两栏按权重自适应，没有单列宽度限制
        if (contentColumn == null) {
            return;
        }
        final float density = getResources().getDisplayMetrics().density;
        final int screenWidth = getResources().getDisplayMetrics().widthPixels;
        final int width = Math.min(screenWidth, Math.round(MAX_COLUMN_WIDTH_DP * density));
        ViewGroup.LayoutParams params = contentColumn.getLayoutParams();
        if (params.width != width) {
            params.width = width;
            contentColumn.setLayoutParams(params);
        }
    }

    private void refreshStatus() {
        final boolean overlay = hasOverlayPermission();
        final boolean usage = hasUsageStatsPermission();
        final MouseAccessibilityService.Status status = MouseAccessibilityService.getStatus();
        final boolean running = status.running;
        final boolean connected = running && status.clients > 0;

        renderTop(buildTopState(overlay, running, connected, status.mode));
        renderChecks(overlay, running, connected, usage);
    }

    private TopState buildTopState(boolean overlay, boolean running, boolean connected, int mode) {
        if (!overlay) {
            return new TopState(1,
                    R.string.state_no_overlay_headline,
                    R.string.state_no_overlay_body,
                    ACTION_OVERLAY,
                    R.string.action_open_overlay);
        }
        if (!running) {
            return new TopState(2,
                    R.string.state_service_stopped_headline,
                    R.string.state_service_stopped_body,
                    ACTION_SERVICE,
                    R.string.action_start_service);
        }
        if (!connected) {
            return new TopState(3,
                    R.string.state_ready_headline,
                    R.string.state_ready_body,
                    ACTION_NONE,
                    0);
        }

        final int bodyRes;
        switch (mode) {
            case MouseAccessibilityService.MODE_ARROW:
                bodyRes = R.string.state_connected_arrow_body;
                break;
            case MouseAccessibilityService.MODE_LOL:
                bodyRes = R.string.state_connected_lol_body;
                break;
            case MouseAccessibilityService.MODE_ATTACK:
                bodyRes = R.string.state_connected_attack_body;
                break;
            case MouseAccessibilityService.MODE_CTRL:
                bodyRes = R.string.state_connected_ctrl_body;
                break;
            case MouseAccessibilityService.MODE_ACCURATE:
            default:
                bodyRes = R.string.state_connected_accurate_body;
                break;
        }
        return new TopState(10 + mode,
                R.string.state_connected_headline,
                bodyRes,
                ACTION_NONE,
                0);
    }

    private void renderTop(final TopState state) {
        if (hasRenderedTop && state.key == lastTopKey) {
            return;
        }
        final boolean first = !hasRenderedTop;
        lastTopKey = state.key;
        hasRenderedTop = true;

        if (first) {
            topGeneration++;
            topBlock.animate().cancel();
            topBlock.setAlpha(1f);
            applyTop(state, false);
            return;
        }

        // 状态变化时只做 180ms 交叉淡入，不位移；系统移除动画时动画时长为 0，直接切换
        final int generation = ++topGeneration;
        topBlock.animate().cancel();
        topBlock.animate().alpha(0f).setDuration(90).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (generation != topGeneration) {
                    return;
                }
                applyTop(state, true);
                topBlock.animate().alpha(1f).setDuration(90).start();
            }
        }).start();
    }

    private void applyTop(TopState state, boolean announceChange) {
        statusHeadline.setText(state.headlineRes);
        statusBody.setText(state.bodyRes);
        currentAction = state.action;
        if (state.action == ACTION_NONE) {
            primaryAction.setVisibility(View.GONE);
        } else {
            primaryAction.setText(state.actionLabelRes);
            primaryAction.setVisibility(View.VISIBLE);
        }
        if (announceChange) {
            topBlock.announceForAccessibility(
                    statusHeadline.getText().toString() + " " + statusBody.getText().toString());
        }
    }

    private void renderChecks(boolean overlay, boolean running, boolean connected, boolean usage) {
        setCheckState(checkOverlayIcon, checkOverlayStatus, overlay, true,
                R.string.status_enabled, R.string.status_disabled);
        setCheckState(checkServiceIcon, checkServiceStatus, running, true,
                R.string.status_running, R.string.status_not_running);
        setCheckState(checkPcIcon, checkPcStatus, connected, false,
                R.string.status_connected, R.string.status_waiting);
        setCheckState(checkUsageIcon, checkUsageStatus, usage, false,
                R.string.status_enabled, R.string.status_disabled);
        checkUsageAction.setVisibility(usage ? View.GONE : View.VISIBLE);
    }

    private void setCheckState(ImageView icon, TextView statusView, boolean done,
                               boolean missingIsError, int doneRes, int pendingRes) {
        if (done) {
            icon.setImageResource(R.drawable.ic_check_on);
            statusView.setText(doneRes);
            statusView.setTextColor(ContextCompat.getColor(this, R.color.ink));
        } else {
            icon.setImageResource(missingIsError ? R.drawable.ic_check_missing : R.drawable.ic_check_off);
            statusView.setText(pendingRes);
            statusView.setTextColor(ContextCompat.getColor(this,
                    missingIsError ? R.color.seal_red : R.color.graphite));
        }
    }

    private void onPrimaryAction() {
        if (currentAction == ACTION_OVERLAY) {
            openOverlayPermissionSettings();
        } else if (currentAction == ACTION_SERVICE) {
            startPointerService();
            handler.removeCallbacks(refreshRunnable);
            handler.postDelayed(refreshRunnable, SERVICE_START_SETTLE_MS);
        }
    }

    private void openOverlayPermissionSettings() {
        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName())));
    }

    private void openUsageAccessSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS));
        } catch (Exception e) {
            Log.w(TAG, "ACTION_USAGE_ACCESS_SETTINGS failed: " + e.getMessage());
        }
    }

    private void startPointerService() {
        try {
            startService(new Intent(this, MouseAccessibilityService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "start mouse cursor service failed: " + e.getMessage());
        }
    }

    private boolean hasOverlayPermission() {
        return Settings.canDrawOverlays(this);
    }

    private boolean hasUsageStatsPermission() {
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
    }
}
