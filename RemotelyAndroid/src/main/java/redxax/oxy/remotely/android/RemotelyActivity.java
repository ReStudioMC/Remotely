package redxax.oxy.remotely.android;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.graphics.Insets;
import android.graphics.Color;
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.KeyEvent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Button;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import restudio.rescreen.platform.android.AndroidReScreenView;

public final class RemotelyActivity extends Activity {
    private AndroidReScreenView screen;
    private FrameLayout content;
    private boolean immersiveWindow;
    private boolean resumed;
    private final OnBackInvokedCallback back = () -> {
        if (screen != null && application().acceptsInput(this)) {
            screen.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE));
            screen.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE));
        } else finish();
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        application().activityLog(this, "Android Activity Created");
        getWindow().setDecorFitsSystemWindows(false);
        content = new FrameLayout(this);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
            Insets safe = immersiveWindow ? Insets.NONE : insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, Math.max(safe.bottom, keyboard.bottom));
            return WindowInsets.CONSUMED;
        });
        setContentView(content);
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        content.requestApplyInsets();
        immersive();
        application().attach(this);
        connectionIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        application().activityLog(this, "Android Activity Intent Received");
        connectionIntent(intent);
    }

    private void connectionIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra("connections-settings", false)) {
            intent.removeExtra("connections-settings");
            application().connectionSettings(this);
        }
    }

    void showScreen(AndroidReScreenView view) {
        screen = view;
        content.removeAllViews();
        content.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (resumed) application().resume(this);
    }

    void detachScreen(AndroidReScreenView view) {
        if (screen != view) return;
        screen = null;
        content.removeView(view);
    }

    void showRetirement(boolean retry) {
        screen = null;
        content.removeAllViews();
        content.setBackgroundColor(Color.rgb(20, 20, 24));
        LinearLayout gate = new LinearLayout(this);
        gate.setOrientation(LinearLayout.VERTICAL);
        gate.setGravity(Gravity.CENTER);
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        gate.setPadding(padding, padding, padding, padding);
        TextView message = new TextView(this);
        message.setText(retry ? "Remotely Could Not Finish Closing" : "Closing Remotely");
        message.setTextColor(Color.WHITE);
        message.setGravity(Gravity.CENTER);
        gate.addView(message);
        if (retry) {
            Button button = new Button(this);
            button.setText("Retry");
            button.setOnClickListener(ignored -> application().retry(this));
            gate.addView(button);
        }
        content.addView(gate, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private RemotelyApplication application() { return (RemotelyApplication) getApplication(); }

    private void immersive() {
        Configuration configuration = getResources().getConfiguration();
        immersiveWindow = configuration.orientation != Configuration.ORIENTATION_PORTRAIT
                || Math.min(configuration.screenWidthDp, configuration.screenHeightDp) >= 600;
        WindowManager.LayoutParams layout = getWindow().getAttributes();
        int cutout = immersiveWindow ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
        if (layout.layoutInDisplayCutoutMode != cutout) {
            layout.layoutInDisplayCutoutMode = cutout;
            getWindow().setAttributes(layout);
        }
        WindowInsetsController insets = getWindow().getInsetsController();
        if (insets != null) {
            insets.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (immersiveWindow) insets.hide(WindowInsets.Type.systemBars());
            else insets.show(WindowInsets.Type.systemBars());
        }
        if (content != null) content.requestApplyInsets();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        application().activityLog(this, "Android Activity Configuration Changed");
        immersive();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) immersive();
    }

    @Override protected void onResume() { super.onResume(); resumed = true; immersive(); application().resume(this); }
    @Override protected void onPause() { resumed = false; application().pause(this); super.onPause(); }
    @Override protected void onDestroy() {
        application().activityLog(this, "Android Activity Destroyed");
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        application().release(this);
        super.onDestroy();
    }
}
