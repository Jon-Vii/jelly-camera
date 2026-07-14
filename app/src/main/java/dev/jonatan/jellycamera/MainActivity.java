package dev.jonatan.jellycamera;

import android.Manifest;
import android.animation.AnimatorInflater;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Range;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Map;

public final class MainActivity extends Activity implements CameraEngine.Listener {
    private static final int CAMERA_PERMISSION = 7;
    private static final String PREFS = "camera_preferences";
    private static final String PREF_DETAIL = "detail_mode";
    private static final String PREF_RAW = "raw_mode";
    private static final String PREF_GRID = "grid_visible";
    private static final String PREF_EV = "exposure_index";
    private static final String PREF_HINT_SHOWN = "controls_hint_shown";
    private static final String PREF_PERMISSION_ASKED = "camera_permission_asked";
    private AutoFitTextureView preview;
    private OverlayView overlay;
    private CameraEngine camera;
    private Button qualityButton;
    private Button detailButton;
    private Button jpegButton;
    private Button rawButton;
    private ImageButton flashButton;
    private ImageButton controlsButton;
    private ImageButton flipButton;
    private Button shutter;
    private Button gridButton;
    private Button infoButton;
    private LinearLayout controlsPanel;
    private LinearLayout topBar;
    private LinearLayout bottomBar;
    private FrameLayout captureRow;
    private SeekBar evSlider;
    private TextView status;
    private TextView evLabel;
    private TextView modeLabel;
    private View captureFeedback;
    private String currentResolution = "";
    private SharedPreferences preferences;
    private boolean maxDetail;
    private boolean raw;
    private boolean flash;
    private boolean controlsOpen;
    private boolean gridVisible = true;
    private boolean frontCamera;
    private int evMin;
    private int exposureIndex;
    private float evStep = 1f;
    private boolean controlsHintPending;
    private boolean rawAvailable;
    private boolean flashAvailable;
    private boolean evAvailable;
    private boolean evConfigured;
    private boolean configuringEv;
    private boolean focusAvailable;
    private boolean cameraReady;
    private boolean captureInProgress;
    private String pendingReadyMessage;
    private AlertDialog permissionDialog;
    private final Runnable captureTimeout = () -> {
        if (!captureInProgress) return;
        captureInProgress = false;
        updateControlAvailability();
        status.setText(R.string.capture_timeout);
        Toast.makeText(this, R.string.capture_timeout, Toast.LENGTH_LONG).show();
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        preferences = getSharedPreferences(PREFS, MODE_PRIVATE);
        controlsHintPending = !preferences.getBoolean(PREF_HINT_SHOWN, false);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        setContentView(buildUi());
        applyOrientationLayout(getResources().getConfiguration().orientation);
        camera = new CameraEngine(this, preview, this);
        restorePreferences();
        updateControlAvailability();
        preview.setSurfaceTextureListener(textureListener);
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        preview = new AutoFitTextureView(this);
        FrameLayout.LayoutParams previewParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        root.addView(preview, previewParams);

        overlay = new OverlayView(this);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(1, 1, Gravity.CENTER);
        root.addView(overlay, overlayParams);
        captureFeedback = new View(this);
        captureFeedback.setBackgroundColor(Color.WHITE);
        captureFeedback.setAlpha(0f);
        captureFeedback.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams feedbackParams = new FrameLayout.LayoutParams(1, 1, Gravity.CENTER);
        root.addView(captureFeedback, feedbackParams);
        preview.addOnLayoutChangeListener((view, left, top, right, bottom,
                                           oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = right - left;
            int height = bottom - top;
            resizeCenteredOverlay(overlay, width, height);
            resizeCenteredOverlay(captureFeedback, width, height);
        });
        preview.setOnTouchListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                view.performClick();
                if (controlsOpen) {
                    setControlsOpen(false);
                    return true;
                }
                if (cameraReady && !captureInProgress && focusAvailable) {
                    camera.focus(event.getX(), event.getY());
                    overlay.showFocus(event.getX(), event.getY());
                }
                return true;
            }
            return true;
        });

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER);
        topBar.setPadding(dp(6), dp(4), dp(6), dp(4));
        topBar.setBackgroundColor(0xF2000000);

        modeLabel = label("Quality · JPG");
        modeLabel.setTextSize(11);
        modeLabel.setGravity(Gravity.CENTER);
        modeLabel.setBackgroundResource(R.drawable.bg_mode_chip);
        flashButton = iconButton(R.drawable.ic_flash_off, R.string.flash_off);
        controlsButton = iconButton(R.drawable.ic_tune, R.string.open_controls);
        topBar.addView(modeLabel, weighted(1.35f));
        topBar.addView(flashButton, fixedTopControl());
        topBar.addView(controlsButton, fixedTopControl());
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60), Gravity.TOP);
        root.addView(topBar, topParams);

        controlsPanel = buildControlsPanel();
        controlsPanel.setVisibility(View.GONE);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        panelParams.setMargins(dp(7), dp(65), dp(7), 0);
        root.addView(controlsPanel, panelParams);
        controlsPanel.setElevation(dp(6));
        // Keep the persistent controls in their own top layer while the panel is open.
        topBar.bringToFront();

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setPadding(dp(10), dp(5), dp(10), dp(7));
        bottomBar.setBackgroundColor(0xF2000000);

        status = label("Starting camera…");
        status.setTextSize(10.5f);
        status.setGravity(Gravity.CENTER);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bottomBar.addView(status, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(25)));

        captureRow = new FrameLayout(this);
        shutter = new Button(this);
        shutter.setContentDescription(getString(R.string.take_photo));
        shutter.setBackgroundResource(R.drawable.bg_shutter);
        shutter.setStateListAnimator(AnimatorInflater.loadStateListAnimator(this, R.animator.shutter_scale));
        shutter.setPadding(0, 0, 0, 0);
        FrameLayout.LayoutParams shutterParams = new FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER);
        captureRow.addView(shutter, shutterParams);

        flipButton = iconButton(R.drawable.ic_flip_camera, R.string.flip_camera);
        FrameLayout.LayoutParams flipParams = new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.END | Gravity.CENTER_VERTICAL);
        flipParams.setMargins(0, 0, dp(3), 0);
        captureRow.addView(flipButton, flipParams);
        bottomBar.addView(captureRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(70)));
        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(107), Gravity.BOTTOM);
        root.addView(bottomBar, bottomParams);

        flashButton.setOnClickListener(v -> {
            flash = !flash;
            updateFlashButton();
            camera.setFlash(flash);
            showTransientStatus(getString(flash
                    ? R.string.flash_capture_hint : R.string.flash_disabled_hint), 2400);
        });
        controlsButton.setOnClickListener(v -> setControlsOpen(!controlsOpen));
        flipButton.setOnClickListener(v -> {
            setControlsOpen(false);
            if (raw) setFormat(false, jpegButton);
            boolean switchingToFront = !frontCamera;
            camera.setMaxDetail(!switchingToFront && maxDetail);
            pendingReadyMessage = null;
            beginCameraTransition(R.string.switching_camera);
            camera.switchCamera();
        });
        shutter.setOnClickListener(v -> {
            setControlsOpen(false);
            shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            int rotation = preview.getDisplay() == null ? Surface.ROTATION_0 : preview.getDisplay().getRotation();
            if (camera.capture(rotation)) {
                captureInProgress = true;
                updateControlAvailability();
                showCaptureFeedback();
                status.setText(R.string.capturing);
                shutter.removeCallbacks(captureTimeout);
                shutter.postDelayed(captureTimeout, 12_000);
            }
        });
        return root;
    }

    private LinearLayout buildControlsPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(8), dp(10), dp(10));
        panel.setBackgroundResource(R.drawable.bg_controls_panel);

        TextView title = label(getString(R.string.camera_controls_title));
        title.setTextSize(10);
        title.setTextColor(0xFFFFE66D);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setAccessibilityHeading(true);
        panel.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(27)));

        qualityButton = panelButton("Quality");
        detailButton = panelButton("48 MP");
        qualityButton.setContentDescription(getString(R.string.quality_resolution));
        detailButton.setContentDescription(getString(R.string.detail_resolution));
        qualityButton.setSelected(true);
        panel.addView(settingRow("Resolution", qualityButton, detailButton),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        jpegButton = panelButton("JPG");
        rawButton = panelButton("RAW");
        jpegButton.setContentDescription(getString(R.string.jpeg_format));
        rawButton.setContentDescription(getString(R.string.raw_format));
        jpegButton.setSelected(true);
        panel.addView(settingRow("Format", jpegButton, rawButton),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        LinearLayout evRow = new LinearLayout(this);
        evRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView exposureTitle = label("Exposure");
        exposureTitle.setTextSize(10.5f);
        evRow.addView(exposureTitle, new LinearLayout.LayoutParams(dp(67), ViewGroup.LayoutParams.MATCH_PARENT));
        evLabel = label("EV 0");
        evLabel.setGravity(Gravity.CENTER);
        evLabel.setTextSize(10.5f);
        evRow.addView(evLabel, new LinearLayout.LayoutParams(dp(50), ViewGroup.LayoutParams.MATCH_PARENT));
        evSlider = new SeekBar(this);
        evSlider.setId(View.generateViewId());
        evSlider.setContentDescription(getString(R.string.exposure_compensation));
        exposureTitle.setLabelFor(evSlider.getId());
        evSlider.setProgressTintList(ColorStateList.valueOf(0xFFFFE66D));
        evSlider.setThumbTintList(ColorStateList.valueOf(0xFFFFE66D));
        evSlider.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF505050));
        evRow.addView(evSlider, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        panel.addView(evRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        LinearLayout utilityRow = new LinearLayout(this);
        utilityRow.setGravity(Gravity.CENTER);
        gridButton = panelButton("Grid on");
        gridButton.setSelected(true);
        infoButton = panelButton(getString(R.string.details));
        infoButton.setContentDescription(getString(R.string.camera_details));
        utilityRow.addView(gridButton, weighted(1f));
        utilityRow.addView(infoButton, weighted(1f));
        panel.addView(utilityRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        qualityButton.setOnClickListener(v -> setResolution(false));
        detailButton.setOnClickListener(v -> setResolution(true));
        jpegButton.setOnClickListener(v -> setFormat(false, jpegButton));
        rawButton.setOnClickListener(v -> setFormat(true, jpegButton));
        gridButton.setOnClickListener(v -> {
            gridVisible = !gridVisible;
            gridButton.setSelected(gridVisible);
            gridButton.setText(gridVisible ? "Grid on" : "Grid off");
            overlay.setGridVisible(gridVisible);
            preferences.edit().putBoolean(PREF_GRID, gridVisible).apply();
        });
        infoButton.setOnClickListener(v -> showCameraDetails());
        evSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (configuringEv) return;
                exposureIndex = evMin + progress;
                updateEvLabel();
                if (fromUser) {
                    preferences.edit().putInt(PREF_EV, exposureIndex).apply();
                    camera.setEv(exposureIndex);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        return panel;
    }

    private LinearLayout settingRow(String titleText, Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label(titleText);
        title.setTextSize(10.5f);
        row.addView(title, new LinearLayout.LayoutParams(dp(67), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(first, weighted(1f));
        row.addView(second, weighted(1f));
        return row;
    }

    private void setResolution(boolean detail) {
        if (frontCamera || raw || maxDetail == detail) return;
        pendingReadyMessage = getString(detail ? R.string.detail_mode_hint : R.string.quality_mode_hint);
        beginCameraTransition(R.string.switching_mode);
        maxDetail = detail;
        qualityButton.setSelected(!detail);
        detailButton.setSelected(detail);
        updateModeLabel();
        preferences.edit().putBoolean(PREF_DETAIL, detail).apply();
        camera.setMaxDetail(detail);
    }

    private void setFormat(boolean useRaw, Button jpegButton) {
        if (raw == useRaw) return;
        pendingReadyMessage = getString(useRaw ? R.string.raw_mode_hint : R.string.jpeg_mode_hint);
        beginCameraTransition(R.string.switching_mode);
        raw = useRaw;
        jpegButton.setSelected(!useRaw);
        rawButton.setSelected(useRaw);
        updateControlAvailability();
        updateModeLabel();
        preferences.edit().putBoolean(PREF_RAW, useRaw).apply();
        camera.setRaw(useRaw);
    }

    private void beginCameraTransition(int statusText) {
        shutter.removeCallbacks(captureTimeout);
        cameraReady = false;
        captureInProgress = false;
        updateControlAvailability();
        status.setText(statusText);
    }

    private void updateControlAvailability() {
        boolean interactive = cameraReady && !captureInProgress;
        shutter.setEnabled(interactive);
        shutter.setAlpha(interactive ? 1f : 0.42f);
        flipButton.setEnabled(interactive);
        flipButton.setAlpha(interactive ? 1f : 0.42f);
        flashButton.setEnabled(interactive && flashAvailable);
        flashButton.setAlpha(interactive && flashAvailable ? 1f : 0.42f);
        updateFlashButton();
        qualityButton.setEnabled(interactive && !frontCamera && !raw);
        detailButton.setEnabled(interactive && !frontCamera && !raw);
        jpegButton.setEnabled(interactive);
        rawButton.setEnabled(interactive && rawAvailable);
        evSlider.setEnabled(interactive && evAvailable);
        infoButton.setEnabled(interactive);
    }

    private void updateFlashButton() {
        boolean showEnabledState = flashAvailable && flash;
        flashButton.setSelected(showEnabledState);
        flashButton.setImageResource(showEnabledState ? R.drawable.ic_flash_on : R.drawable.ic_flash_off);
        flashButton.setContentDescription(getString(flashAvailable
                ? (flash ? R.string.flash_on : R.string.flash_off)
                : R.string.flash_unavailable));
        flashButton.setTooltipText(flashButton.getContentDescription());
    }

    private void showCaptureFeedback() {
        captureFeedback.animate().cancel();
        captureFeedback.setAlpha(0f);
        captureFeedback.animate().alpha(0.18f).setDuration(35).withEndAction(() ->
                captureFeedback.animate().alpha(0f).setDuration(150).start()).start();
    }

    private void resizeCenteredOverlay(View view, int width, int height) {
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (params.width == width && params.height == height) return;
        params.width = width;
        params.height = height;
        params.gravity = Gravity.CENTER;
        view.setLayoutParams(params);
    }

    private void showTransientStatus(String message, long durationMs) {
        status.setText(message);
        status.postDelayed(() -> {
            if (message.contentEquals(status.getText()) && !currentResolution.isEmpty()) {
                status.setText(currentResolution);
            }
        }, durationMs);
    }

    private void showCameraDetails() {
        Map<String, String> details = camera.capabilityDetails();
        if (details.isEmpty()) {
            Toast.makeText(this, R.string.camera_not_ready, Toast.LENGTH_SHORT).show();
            return;
        }

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(6), dp(20), dp(8));
        content.setAccessibilityPaneTitle(getString(R.string.camera_details));
        for (Map.Entry<String, String> detail : details.entrySet()) {
            TextView name = label(detail.getKey());
            name.setTextSize(9.5f);
            name.setTextColor(0xFFFFE66D);

            TextView value = label(detail.getValue());
            value.setTextSize(12);
            value.setSingleLine(false);
            value.setPadding(0, dp(1), 0, dp(7));

            content.addView(name, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            content.addView(value, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            View divider = new View(this);
            divider.setBackgroundColor(0xFF343434);
            content.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(content);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.camera_details)
                .setView(scroll)
                .setPositiveButton(R.string.close, null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setTextColor(0xFFFFE66D));
        dialog.show();
    }

    private void updateModeLabel() {
        String mode = frontCamera ? (raw ? "Front · RAW" : "Front · JPG")
                : raw ? "RAW" : (maxDetail ? "48 MP · JPG" : "Quality · JPG");
        float evValue = exposureIndex * evStep;
        if (evConfigured && Math.abs(evValue) >= 0.05f) {
            mode += " · " + getString(R.string.ev_value, evValue);
        }
        modeLabel.setText(mode);
    }

    private void updateEvLabel() {
        float value = exposureIndex * evStep;
        if (Math.abs(value) < 0.05f) {
            evLabel.setText(R.string.ev_zero);
        } else {
            evLabel.setText(getString(R.string.ev_value, value));
        }
        updateModeLabel();
    }

    private void restorePreferences() {
        maxDetail = preferences.getBoolean(PREF_DETAIL, false);
        raw = preferences.getBoolean(PREF_RAW, false);
        gridVisible = preferences.getBoolean(PREF_GRID, true);
        exposureIndex = preferences.getInt(PREF_EV, 0);

        qualityButton.setSelected(!maxDetail);
        detailButton.setSelected(maxDetail);
        jpegButton.setSelected(!raw);
        rawButton.setSelected(raw);
        gridButton.setSelected(gridVisible);
        gridButton.setText(gridVisible ? "Grid on" : "Grid off");
        overlay.setGridVisible(gridVisible);
        updateModeLabel();

        camera.setMaxDetail(maxDetail);
        camera.setRaw(raw);
        camera.setEv(exposureIndex);
    }

    private void setControlsOpen(boolean open) {
        controlsOpen = open;
        updateBottomBarForControls(true);
        controlsButton.setSelected(open);
        controlsButton.setContentDescription(getString(open
                ? R.string.close_controls : R.string.open_controls));
        controlsButton.setTooltipText(controlsButton.getContentDescription());
        controlsPanel.animate().cancel();
        if (open) {
            controlsPanel.setAlpha(0f);
            controlsPanel.setTranslationY(-dp(8));
            controlsPanel.setVisibility(View.VISIBLE);
            controlsPanel.animate().alpha(1f).translationY(0f).setDuration(150).start();
            controlsPanel.announceForAccessibility(getString(R.string.controls_opened));
        } else if (controlsPanel.getVisibility() == View.VISIBLE) {
            controlsPanel.animate().alpha(0f).translationY(-dp(8)).setDuration(120)
                    .withEndAction(() -> controlsPanel.setVisibility(View.GONE)).start();
        }
    }

    private Button smallButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextColor(Color.WHITE);
        button.setTextSize(10.5f);
        button.setAllCaps(false);
        button.setPadding(0, 0, 0, 0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setBackgroundResource(R.drawable.bg_control_button);
        button.setTextColor(getColorStateList(R.color.control_button_text));
        return button;
    }

    private Button panelButton(String text) {
        Button button = smallButton(text);
        button.setTextSize(11);
        return button;
    }

    private ImageButton iconButton(int icon, int description) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(icon);
        button.setContentDescription(getString(description));
        button.setTooltipText(getString(description));
        button.setImageTintList(getColorStateList(R.color.control_button_text));
        button.setBackgroundResource(R.drawable.bg_control_button);
        button.setPadding(dp(13), dp(13), dp(13), dp(13));
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        return button;
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.WHITE);
        view.setTextSize(11);
        view.setSingleLine(true);
        return view;
    }

    private LinearLayout.LayoutParams weighted(float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
        params.setMargins(dp(2), 0, dp(2), 0);
        return params;
    }

    private LinearLayout.LayoutParams fixedTopControl() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.MATCH_PARENT);
        params.setMargins(dp(2), 0, dp(2), 0);
        return params;
    }

    private void applyOrientationLayout(int orientation) {
        boolean landscape = orientation == Configuration.ORIENTATION_LANDSCAPE;

        topBar.setPadding(dp(6), dp(landscape ? 2 : 4), dp(6), dp(landscape ? 2 : 4));
        FrameLayout.LayoutParams topParams = (FrameLayout.LayoutParams) topBar.getLayoutParams();
        topParams.height = dp(landscape ? 52 : 60);
        topBar.setLayoutParams(topParams);
        setTopControlWidth(flashButton, landscape ? 48 : 52);
        setTopControlWidth(controlsButton, landscape ? 48 : 52);

        FrameLayout.LayoutParams panelParams = (FrameLayout.LayoutParams) controlsPanel.getLayoutParams();
        panelParams.topMargin = dp(landscape ? 57 : 65);
        controlsPanel.setLayoutParams(panelParams);

        bottomBar.setPadding(dp(10), dp(landscape ? 2 : 5), dp(10), dp(landscape ? 2 : 7));
        FrameLayout.LayoutParams bottomParams = (FrameLayout.LayoutParams) bottomBar.getLayoutParams();
        bottomParams.height = dp(landscape ? 82 : 107);
        bottomBar.setLayoutParams(bottomParams);

        LinearLayout.LayoutParams statusParams = (LinearLayout.LayoutParams) status.getLayoutParams();
        statusParams.height = dp(landscape ? 20 : 25);
        status.setLayoutParams(statusParams);

        LinearLayout.LayoutParams captureParams = (LinearLayout.LayoutParams) captureRow.getLayoutParams();
        captureParams.height = dp(landscape ? 58 : 70);
        captureRow.setLayoutParams(captureParams);

        int shutterSize = dp(landscape ? 56 : 66);
        FrameLayout.LayoutParams shutterParams = (FrameLayout.LayoutParams) shutter.getLayoutParams();
        shutterParams.width = shutterSize;
        shutterParams.height = shutterSize;
        shutter.setLayoutParams(shutterParams);

        int flipSize = dp(landscape ? 48 : 52);
        FrameLayout.LayoutParams flipParams = (FrameLayout.LayoutParams) flipButton.getLayoutParams();
        flipParams.width = flipSize;
        flipParams.height = flipSize;
        flipButton.setLayoutParams(flipParams);

        updateBottomBarForControls(false);
    }

    private void setTopControlWidth(View control, int widthDp) {
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) control.getLayoutParams();
        params.width = dp(widthDp);
        control.setLayoutParams(params);
    }

    private void updateBottomBarForControls(boolean animate) {
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        boolean hide = controlsOpen && landscape;
        bottomBar.animate().cancel();
        if (hide) {
            if (animate && bottomBar.getVisibility() == View.VISIBLE) {
                bottomBar.animate().alpha(0f).setDuration(100)
                        .withEndAction(() -> bottomBar.setVisibility(View.INVISIBLE)).start();
            } else {
                bottomBar.setAlpha(0f);
                bottomBar.setVisibility(View.INVISIBLE);
            }
        } else {
            boolean wasHidden = bottomBar.getVisibility() != View.VISIBLE;
            bottomBar.setVisibility(View.VISIBLE);
            if (animate && wasHidden) {
                bottomBar.setAlpha(0f);
                bottomBar.animate().alpha(1f).setDuration(120).start();
            } else {
                bottomBar.setAlpha(1f);
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyOrientationLayout(newConfig.orientation);
        if (camera != null) preview.post(camera::configureTransform);
    }

    @Override protected void onResume() {
        super.onResume();
        beginCameraTransition(R.string.opening_camera);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            dismissPermissionDialog();
            if (preview.isAvailable()) camera.start();
        } else if (preferences.getBoolean(PREF_PERMISSION_ASKED, false)) {
            showCameraPermissionDialog();
        } else {
            requestCameraPermission();
        }
    }

    @Override protected void onPause() {
        shutter.removeCallbacks(captureTimeout);
        cameraReady = false;
        captureInProgress = false;
        updateControlAvailability();
        camera.stop();
        super.onPause();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == CAMERA_PERMISSION && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            dismissPermissionDialog();
            beginCameraTransition(R.string.opening_camera);
            if (preview.isAvailable()) camera.start();
        } else if (requestCode == CAMERA_PERMISSION) {
            showCameraPermissionDialog();
        }
    }

    private void requestCameraPermission() {
        preferences.edit().putBoolean(PREF_PERMISSION_ASKED, true).apply();
        status.setText(R.string.requesting_camera_access);
        requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
    }

    private void showCameraPermissionDialog() {
        if (isFinishing() || isDestroyed()
                || permissionDialog != null && permissionDialog.isShowing()) return;
        boolean canRetry = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA);
        status.setText(R.string.camera_access_required);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.camera_permission_title)
                .setMessage(canRetry
                        ? R.string.camera_permission_retry_message
                        : R.string.camera_permission_settings_message)
                .setPositiveButton(canRetry ? R.string.try_again : R.string.open_settings,
                        (ignored, which) -> {
                            if (canRetry) {
                                requestCameraPermission();
                            } else {
                                openAppSettings();
                            }
                        })
                .setNegativeButton(R.string.close, (ignored, which) -> finish())
                .create();
        permissionDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            if (permissionDialog == dialog) permissionDialog = null;
        });
        dialog.show();
    }

    private void openAppSettings() {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null));
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Toast.makeText(this, R.string.could_not_open_settings, Toast.LENGTH_LONG).show();
        }
    }

    private void dismissPermissionDialog() {
        if (permissionDialog != null) permissionDialog.dismiss();
    }

    private final TextureView.SurfaceTextureListener textureListener = new TextureView.SurfaceTextureListener() {
        @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) camera.start();
        }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            camera.configureTransform();
        }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) { return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) { }
    };

    @Override public void onReady(String resolution, boolean rawAvailable, boolean flashAvailable,
                                  Range<Integer> evRange, float reportedEvStep, boolean reportedFrontCamera,
                                  boolean reportedFocusAvailable) {
        runOnUiThread(() -> {
            currentResolution = resolution;
            frontCamera = reportedFrontCamera;
            qualityButton.setSelected(frontCamera || !maxDetail);
            detailButton.setSelected(!frontCamera && maxDetail);
            this.rawAvailable = rawAvailable;
            this.flashAvailable = flashAvailable;
            focusAvailable = reportedFocusAvailable;
            if (raw && !rawAvailable) {
                raw = false;
                jpegButton.setSelected(true);
                rawButton.setSelected(false);
                preferences.edit().putBoolean(PREF_RAW, false).apply();
            }
            updateModeLabel();
            evStep = reportedEvStep > 0f ? reportedEvStep : 1f;
            evConfigured = true;
            evMin = evRange.getLower();
            exposureIndex = Math.max(evRange.getLower(), Math.min(exposureIndex, evRange.getUpper()));
            configuringEv = true;
            try {
                evSlider.setMax(Math.max(0, evRange.getUpper() - evMin));
                evSlider.setProgress(exposureIndex - evMin);
            } finally {
                configuringEv = false;
            }
            evAvailable = evRange.getUpper() > evRange.getLower();
            updateEvLabel();
            camera.setEv(exposureIndex);
            updateControlAvailability();
        });
    }

    @Override public void onSessionReady() {
        runOnUiThread(() -> {
            cameraReady = true;
            captureInProgress = false;
            updateControlAvailability();
            if (controlsHintPending) {
                String hint = getString(R.string.controls_hint);
                controlsHintPending = false;
                preferences.edit().putBoolean(PREF_HINT_SHOWN, true).apply();
                showTransientStatus(hint, 3500);
            } else if (pendingReadyMessage != null) {
                showTransientStatus(pendingReadyMessage, 2800);
            } else {
                status.setText(currentResolution);
            }
            pendingReadyMessage = null;
        });
    }

    @Override public void onSaved(String message) {
        runOnUiThread(() -> {
            shutter.removeCallbacks(captureTimeout);
            captureInProgress = false;
            pendingReadyMessage = null;
            updateControlAvailability();
            status.setText(message);
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            status.postDelayed(() -> {
                if (message.contentEquals(status.getText()) && !currentResolution.isEmpty()) {
                    status.setText(currentResolution);
                }
            }, 1800);
        });
    }

    @Override public void onError(String message) {
        runOnUiThread(() -> {
            shutter.removeCallbacks(captureTimeout);
            captureInProgress = false;
            pendingReadyMessage = null;
            updateControlAvailability();
            status.setText(message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }
}
