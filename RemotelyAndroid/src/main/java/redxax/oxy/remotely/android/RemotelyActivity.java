package redxax.oxy.remotely.android;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.graphics.Insets;
import android.graphics.Color;
import android.provider.OpenableColumns;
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
import restudio.rebase.minecraft.assets.PanoramaPlatform.SelectedZip;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.android.AndroidReScreenView;

import java.util.ArrayList;
import java.util.List;

public final class RemotelyActivity extends Activity {
    private static final int DOCUMENT_PICKER = 102;
    private AndroidReScreenView screen;
    private Async<List<Uri>> documentSelection;
    private FrameLayout content;
    private boolean immersiveWindow;
    private int keyboardOverlap;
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
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setStatusBarContrastEnforced(false);
        content = new FrameLayout(this);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
            Insets safe = immersiveWindow ? Insets.NONE : insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            keyboardOverlap = Math.max(0, keyboard.bottom - safe.bottom);
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom + keyboardOverlap);
            if (screen != null) screen.setViewportInsets(safe.top, keyboardOverlap);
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

    Async<SelectedZip> pickPanorama() {
        ContentResolver resolver = getApplicationContext().getContentResolver();
        return pickDocument("application/*", "application/zip", "application/x-zip-compressed", "application/octet-stream")
                .thenCompose(uri -> uri == null ? Async.completed(null) : Async.supplyAsync(() -> {
                    String name = "Panorama.zip";
                    try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                        if (cursor != null && cursor.moveToFirst()) {
                            String value = cursor.getString(0);
                            if (value != null && !value.isBlank()) name = value;
                        }
                    }
                    return new SelectedZip(name, () -> resolver.openInputStream(uri));
                }));
    }

    Async<Uri> pickDocument(String mimeType, String... mimeTypes) {
        return pickDocuments(false, mimeType, mimeTypes).thenApply(files -> files.isEmpty() ? null : files.getFirst());
    }

    Async<List<Uri>> pickDocuments(boolean multiple, String mimeType, String... mimeTypes) {
        if (documentSelection != null) return Async.failed(new IllegalStateException("The File Picker Is Already Open"));
        Async<List<Uri>> result = Async.pending();
        documentSelection = result;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mimeType);
        if (multiple) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        if (mimeTypes.length > 0) intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
        try {
            startActivityForResult(intent, DOCUMENT_PICKER);
        } catch (RuntimeException failure) {
            documentSelection = null;
            result.fail(new IllegalStateException("Could Not Open The File Picker", failure));
        }
        return result;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != DOCUMENT_PICKER || documentSelection == null) return;
        Async<List<Uri>> result = documentSelection;
        documentSelection = null;
        if (resultCode != RESULT_OK || data == null) {
            result.complete(List.of());
        } else if (data.getClipData() != null) {
            var clips = data.getClipData();
            List<Uri> uris = new ArrayList<>(clips.getItemCount());
            for (int i = 0; i < clips.getItemCount(); i++) {
                Uri uri = clips.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
            result.complete(List.copyOf(uris));
        } else {
            Uri uri = data.getData();
            result.complete(uri == null ? List.of() : List.of(uri));
        }
    }

    void showScreen(AndroidReScreenView view) {
        screen = view;
        view.setViewportInsets(content.getPaddingTop(), keyboardOverlap);
        content.setBackground(null);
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
            insets.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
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
        if (documentSelection != null) {
            Async<List<Uri>> result = documentSelection;
            documentSelection = null;
            result.complete(List.of());
        }
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        application().release(this);
        super.onDestroy();
    }
}
