// SPDX-License-Identifier: Apache-2.0
package io.github.tibohlami.ksplugins.frigate;

import io.github.tibohlami.ksplugins.frigate.ui.FrigateI18n;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.KsViewContext;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;
import me.jxl.kiosk.plugins.PluginViewFactory;
import io.github.tibohlami.ksplugins.frigate.api.FrigateApiClient;
import io.github.tibohlami.ksplugins.frigate.api.FrigateEventsWsClient;
import io.github.tibohlami.ksplugins.frigate.api.FrigateUrlAutoDetector;
import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import io.github.tibohlami.ksplugins.frigate.model.BirdseyeInfo;
import io.github.tibohlami.ksplugins.frigate.model.ConnectionTestResult;
import io.github.tibohlami.ksplugins.frigate.model.FrigateCamera;
import io.github.tibohlami.ksplugins.frigate.model.FrigateEvent;
import io.github.tibohlami.ksplugins.frigate.ui.AsyncImageLoader;
import io.github.tibohlami.ksplugins.frigate.ui.FrigateExplorerOverlay;
import io.github.tibohlami.ksplugins.frigate.ui.FrigatePipManager;
import io.github.tibohlami.ksplugins.frigate.ui.FrigatePlayerOverlay;
import io.github.tibohlami.ksplugins.frigate.ui.FrigateWebStreamController;
import io.github.tibohlami.ksplugins.frigate.ui.FrigateClipCacheManager;
import io.github.tibohlami.ksplugins.frigate.ui.MaterialIcons;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Main entry point for the Frigate NVR Kiosk Satellite plugin.
 */
public final class FrigatePlugin implements KioskPlugin {

    public static final String OVERLAY_EXPLORER = "frigate_explorer";
    public static final String OVERLAY_PLAYER = "frigate_player";
    public static final String VIEW_EXPLORER = "explorer";
    private static final String ENTITY_CAMERA_SELECT = "active_camera";
    private static final String ENTITY_CAMERA_SELECT_NAME = "Active Camera";
    private static final String ENTITY_PIP_CAMERA_SELECT = "active_pip_camera";
    private static final String ENTITY_PIP_CAMERA_SELECT_NAME = "Active PiP Camera";
    private static final String ENTITY_PIP_MODE_SELECT = "activity_overlay_mode";
    private static final String ENTITY_PIP_MODE_SELECT_NAME = "Activity PiP Overlay Mode";
    private static final String[] PIP_MODE_OPTIONS = new String[]{"Disabled", "Dashboard only", "Dashboard & screensaver"};
    private static final String ENTITY_CAMERAS_SUMMARY = "cameras";
    private static final String ENTITY_CAMERAS_SUMMARY_NAME = "Cameras";
    private static final String DASHBOARD_OPEN_CAMERA_PREFIX = "ks://plugin/kiosk-satellite-frigate/openCamera/";
    private static final String DASHBOARD_OPEN_BIRDSEYE = "ks://plugin/kiosk-satellite-frigate/openBirdseye";
    private static final String SELECT_OPTION_CLOSED = "Closed";
    private static final int MAX_SELECT_OPTIONS = 32;
    private static final int MAX_CAMERA_LINK_SENSORS = 27; // Reserve slots for frigate_status, active_camera, active_pip_camera, activity_overlay_mode, cameras
    private static final int MAX_ENTITY_KEY_LENGTH = 40;
    private static final int MAX_ENTITY_NAME_LENGTH = 80;
    private static final int MAX_TEXT_SENSOR_STATE_LENGTH = 512;
    private static final Pattern CAMERA_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    private PluginHost host;
    private FrigateConfig config;
    private FrigateApiClient apiClient;
    private AsyncImageLoader imageLoader;
    private boolean isExplorerOpen = false;
    private boolean isPlayerOpen = false;
    private boolean isExplorerViewVisible = false;
    private volatile boolean isScreensaverActive = false;
    private boolean receivedScreensaverEvent = false;
    private FrigateExplorerOverlay activeExplorerOverlay = null;
    private FrigateExplorerOverlay activeExplorerView = null;
    private final FrigateExplorerOverlay.ExplorerCache explorerCache = new FrigateExplorerOverlay.ExplorerCache();
    private FrigatePlayerOverlay activePlayerOverlay = null;
    private FrigatePipManager pipManager = null;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private long explorerOverlayGeneration = 0L;
    private long playerOverlayGeneration = 0L;
    private FrigateEvent lastPlayerEvent = null;
    private String[] cameraSelectOptions = null;
    private String[] pipCameraSelectOptions = null;
    private List<FrigateCamera> lastAllDiscoveredCameras = Collections.emptyList();
    private List<FrigateCamera> lastDiscoveredCameras = Collections.emptyList();
    private BirdseyeInfo lastBirdseyeInfo = BirdseyeInfo.DISABLED;
    private String activeSelectCamera = SELECT_OPTION_CLOSED;
    private String activeSelectPipCamera = SELECT_OPTION_CLOSED;
    private final Map<String, String> publishedCameraSensors = new LinkedHashMap<>();
    private final Set<String> canceledSetupRuns = Collections.synchronizedSet(new HashSet<String>());

    public FrigatePlugin() {}

    @Override
    public synchronized void start(PluginHost host, Map<String, Object> settings) throws Exception {
        this.host = host;
        FrigateI18n.init(host);
        this.config = new FrigateConfig(host);
        configure(settings);
        this.imageLoader = new AsyncImageLoader();
        this.imageLoader.setHost(host);
        this.imageLoader.setConfig(config);
        this.imageLoader.setAuthToken(config.getAuthToken());
        this.apiClient = new FrigateApiClient(config, host);
        this.pipManager = new FrigatePipManager(host, config, apiClient, new FrigatePipManager.HostBridge() {
            @Override
            public void openCameraLive(String cameraName) {
                openLiveCamera(cameraName);
            }

            @Override
            public void onActivePipCameraChanged(String cameraName) {
                synchronized (FrigatePlugin.this) {
                    String next = (cameraName != null && !cameraName.trim().isEmpty())
                            ? cameraName.trim()
                            : SELECT_OPTION_CLOSED;
                    if (!next.equals(activeSelectPipCamera)) {
                        activeSelectPipCamera = next;
                        publishCurrentPipCameraSelectState();
                    }
                }
            }
        });
        this.pipManager.onConfigurationChanged();
        publishPipModeSelectState();
        registerPluginViews();
        subscribeScreensaverState();
        this.apiClient.ensureAuthenticatedAsync(() -> {
            refreshCameraSelectAsync();
            refreshPipObjectChoicesAsync();
        });

        try {
            host.status(FrigateI18n.tr(null, config, "plugin_status_connected_url", config.getFrigateUrl()), false);
            host.publishTextSensor("frigate_status", "Frigate Status", FrigateI18n.tr(null, config, "plugin_sensor_connected"));
            host.publishTextSensor(ENTITY_CAMERAS_SUMMARY, ENTITY_CAMERAS_SUMMARY_NAME, FrigateI18n.tr(null, config, "plugin_sensor_loading"));
        } catch (Exception ignored) {}

        maybeAutoDetectFrigateUrl();
    }

    private void maybeAutoDetectFrigateUrl() {
        final PluginHost activeHost = this.host;
        final FrigateConfig activeConfig = this.config;
        if (activeHost == null || activeConfig == null || !activeConfig.isDefaultOrEmptyFrigateUrl()) {
            return;
        }
        FrigateUrlAutoDetector.detectAsync(activeHost, activeConfig, new FrigateUrlAutoDetector.Callback() {
            @Override
            public void onDetected(String detectedUrl) {
                onFrigateUrlAutoDetected(activeHost, activeConfig, detectedUrl);
            }
        });
    }

    private synchronized void onFrigateUrlAutoDetected(PluginHost activeHost,
                                                       FrigateConfig activeConfig,
                                                       String detectedUrl) {
        if (this.host != activeHost || this.config != activeConfig || this.host == null || this.config == null) {
            return;
        }
        if (detectedUrl == null || detectedUrl.trim().isEmpty() || !this.config.isDefaultOrEmptyFrigateUrl()) {
            return;
        }
        String cleanUrl = detectedUrl.trim();
        if (cleanUrl.equalsIgnoreCase(this.config.getFrigateUrl())) {
            return;
        }
        Map<String, Object> patch = Collections.<String, Object>singletonMap(FrigateConfig.KEY_FRIGATE_URL, cleanUrl);
        this.config.updateFrom(patch);
        try {
            this.host.updateSettings(patch);
        } catch (Exception ignored) {}
        try {
            this.host.log("Auto-detected Frigate URL: " + cleanUrl);
            this.host.status(FrigateI18n.tr(null, this.config, "plugin_status_connected_url", cleanUrl), false);
        } catch (Exception ignored) {}
        if (this.apiClient != null) {
            this.apiClient.ensureAuthenticatedAsync(() -> refreshCameraSelectAsync());
        }
    }

    @Override
    public synchronized void configure(Map<String, Object> settings) {
        if (settings == null) return;
        boolean uiScaleChanged = false;
        boolean pillChanged = false;
        boolean allowScreensaverChanged = false;
        boolean latestEventsChanged = false;
        boolean birdseyeGridChanged = false;
        boolean includedCamerasChanged = false;
        boolean languageChanged = false;
        if (config != null) {
            String prevUrl = config.getFrigateUrl();
            float prevScale = config.getUiScale();
            boolean prevPill = config.isShowStreamModePill();
            boolean prevAllowScreensaver = config.isAllowScreensaverOverPlayer();
            boolean prevShowLatestEvents = config.isShowLatestEvents();
            String prevLatestEventsSeverity = config.getLatestEventsSeverity();
            boolean prevShowBirdseyeInGrid = config.isShowBirdseyeInGrid();
            Set<String> prevIncludedCameras = new LinkedHashSet<>(config.getIncludedCameras());
            String prevLanguage = config.getLanguage();
            // Mirror host settings in memory without calling host.saveSettings(),
            // which would overwrite/drop host-persisted keys.
            config.updateFrom(settings);
            uiScaleChanged = Math.abs(config.getUiScale() - prevScale) > 0.001f;
            pillChanged = (config.isShowStreamModePill() != prevPill);
            allowScreensaverChanged = (config.isAllowScreensaverOverPlayer() != prevAllowScreensaver);
            latestEventsChanged = (config.isShowLatestEvents() != prevShowLatestEvents)
                    || !config.getLatestEventsSeverity().equals(prevLatestEventsSeverity);
            birdseyeGridChanged = (config.isShowBirdseyeInGrid() != prevShowBirdseyeInGrid);
            includedCamerasChanged = !config.getIncludedCameras().equals(prevIncludedCameras);
            languageChanged = !config.getLanguage().equals(prevLanguage);
            if (imageLoader != null) {
                imageLoader.setConfig(config);
                imageLoader.setAuthToken(config.getAuthToken());
            }
            if (includedCamerasChanged) {
                explorerCache.clear();
                if (!lastAllDiscoveredCameras.isEmpty()) {
                    lastDiscoveredCameras = filterAllowedCameras(lastAllDiscoveredCameras);
                    explorerCache.setCameras(lastDiscoveredCameras);
                    updateCameraSelectOptions(lastDiscoveredCameras);
                }
            }
            if (uiScaleChanged) {
                explorerCache.resetCardHeight();
            }
            if (apiClient != null) {
                if (!prevUrl.equals(config.getFrigateUrl())) {
                    apiClient.resetCachedBirdseyeInfo();
                    explorerCache.clear();
                }
                apiClient.ensureAuthenticatedAsync(() -> {
                    refreshCameraSelectAsync();
                    refreshPipObjectChoicesAsync();
                });
            }
            if (pipManager != null) {
                pipManager.onConfigurationChanged();
            }
            publishPipModeSelectState();
        }
        if (languageChanged && host != null && config != null) {
            try {
                host.status(FrigateI18n.tr(null, config, "plugin_status_connected_url", config.getFrigateUrl()), false);
            } catch (Exception ignored) {}
        }
        if (uiScaleChanged || languageChanged) {
            if (isExplorerOpen) {
                showExplorerModal();
            }
            if (isPlayerOpen && lastPlayerEvent != null) {
                showPlayerModal(lastPlayerEvent);
            }
            if (languageChanged && activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                final FrigateExplorerOverlay expView = activeExplorerView;
                runOnMainThread(expView::onLanguageChanged);
            }
        } else {
            if (includedCamerasChanged) {
                if (isExplorerOpen && activeExplorerOverlay != null && !activeExplorerOverlay.isDestroyed()) {
                    final FrigateExplorerOverlay exp = activeExplorerOverlay;
                    runOnMainThread(exp::onIncludedCamerasSettingChanged);
                }
                if (activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                    final FrigateExplorerOverlay expView = activeExplorerView;
                    runOnMainThread(expView::onIncludedCamerasSettingChanged);
                }
            } else {
                if (latestEventsChanged) {
                    if (isExplorerOpen && activeExplorerOverlay != null && !activeExplorerOverlay.isDestroyed()) {
                        final FrigateExplorerOverlay exp = activeExplorerOverlay;
                        runOnMainThread(exp::onLatestEventsSettingsChanged);
                    }
                    if (activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                        final FrigateExplorerOverlay expView = activeExplorerView;
                        runOnMainThread(expView::onLatestEventsSettingsChanged);
                    }
                }
                if (birdseyeGridChanged) {
                    if (isExplorerOpen && activeExplorerOverlay != null && !activeExplorerOverlay.isDestroyed()) {
                        final FrigateExplorerOverlay exp = activeExplorerOverlay;
                        runOnMainThread(exp::onBirdseyeGridSettingChanged);
                    }
                    if (activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                        final FrigateExplorerOverlay expView = activeExplorerView;
                        runOnMainThread(expView::onBirdseyeGridSettingChanged);
                    }
                }
            }
            if (allowScreensaverChanged) {
                updatePipSuppression();
            }
            if ((pillChanged || allowScreensaverChanged) && isPlayerOpen && lastPlayerEvent != null) {
                showPlayerModal(lastPlayerEvent);
            }
        }
    }

    @Override
    public synchronized void execute(String command, Map<String, Object> arguments) {
        if ("showExplorer".equals(command)) {
            showExplorerModal();
        } else if ("hideExplorer".equals(command)) {
            hideExplorerModal();
        } else if ("hidePlayer".equals(command)) {
            hidePlayerModal();
        } else if ("openCamera".equals(command)) {
            openLiveCamera(extractCameraArgument(arguments));
        } else if ("openBirdseye".equals(command)) {
            openBirdseye();
        } else if ("showCameraPipOverlay".equals(command)) {
            showCameraOverlayCommand(arguments);
        } else if ("hideCameraPipOverlay".equals(command)) {
            if (pipManager != null) {
                pipManager.hideManualOverlay();
            }
        }
    }

    private synchronized void showCameraOverlayCommand(Map<String, Object> arguments) {
        if (config == null || host == null || pipManager == null) return;
        String requested = extractCameraArgument(arguments);
        if (BirdseyeInfo.isBirdseyeCamera(requested)) {
            host.log("Frigate: Birdseye is only supported in fullscreen mode (PiP ignored)");
            return;
        }
        String cam = resolvePipCameraOrDefault(requested);
        if (cam == null || cam.isEmpty()) return;
        if (!config.isCameraAllowed(cam)) {
            host.log("Frigate: Ignored PiP request for excluded camera: " + cam);
            return;
        }

        String pos = getOptionalStringArg(arguments, "position");
        String size = getOptionalStringArg(arguments, "size");
        if (size == null) size = getOptionalStringArg(arguments, "size_pct");
        Integer duration = getOptionalIntArg(arguments, "duration");
        if (duration == null) duration = getOptionalIntArg(arguments, "timeout");
        String layer = getOptionalStringArg(arguments, "layer");
        if (layer == null) layer = getOptionalStringArg(arguments, "screensaver");
        Boolean audio = getOptionalBoolArg(arguments, "audio");

        pipManager.showManualOverlay(cam, pos, size, duration, layer, audio);
    }

    private String resolvePipCameraOrDefault(String requestedCamera) {
        String cam = (requestedCamera != null) ? requestedCamera.trim() : "";
        if (cam.isEmpty() && config != null) {
            cam = config.getDefaultCamera();
        }
        if (BirdseyeInfo.isBirdseyeCamera(cam) || (config != null && !cam.isEmpty() && !config.isCameraAllowed(cam))) {
            cam = "";
        }
        if ((cam == null || cam.isEmpty()) && pipCameraSelectOptions != null && pipCameraSelectOptions.length > 1) {
            cam = pipCameraSelectOptions[1];
        }
        return (cam != null && !cam.trim().isEmpty()) ? cam.trim() : null;
    }

    private static String getOptionalStringArg(Map<String, Object> arguments, String key) {
        if (arguments == null) return null;
        Object val = arguments.get(key);
        if (val == null) return null;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }

    private static Integer getOptionalIntArg(Map<String, Object> arguments, String key) {
        if (arguments == null) return null;
        Object val = arguments.get(key);
        if (val instanceof Number) return ((Number) val).intValue();
        if (val != null) {
            try {
                return (int) Math.round(Double.parseDouble(String.valueOf(val).trim()));
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Boolean getOptionalBoolArg(Map<String, Object> arguments, String key) {
        if (arguments == null) return null;
        Object val = arguments.get(key);
        if (val instanceof Boolean) return (Boolean) val;
        if (val != null) {
            String s = String.valueOf(val).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s)) return true;
            if ("false".equals(s)) return false;
        }
        return null;
    }

    private String extractCameraArgument(Map<String, Object> arguments) {
        if (arguments == null) {
            return null;
        }
        Object argsObj = arguments.get("args");
        if (argsObj instanceof List<?>) {
            List<?> list = (List<?>) argsObj;
            if (!list.isEmpty() && list.get(0) != null) {
                String arg0 = String.valueOf(list.get(0)).trim();
                if (!arg0.isEmpty()) {
                    return arg0;
                }
            }
        }
        Object camObj = arguments.get("camera");
        if (camObj != null) {
            String cam = String.valueOf(camObj).trim();
            if (!cam.isEmpty()) {
                return cam;
            }
        }
        return null;
    }

    private synchronized void openBirdseye() {
        if (config == null || host == null) return;
        if (apiClient != null && apiClient.hasFetchedBirdseyeInfo()
                && !apiClient.getCachedBirdseyeInfo().isEnabled()) {
            host.log("Frigate: Ignored openBirdseye request because Birdseye is disabled in Frigate");
            return;
        }
        showPlayerModal(new FrigateEvent(null, BirdseyeInfo.CAMERA_NAME, "Live", null, 1.0,
                0, 0, true, true, null, null));
    }

    private synchronized void openLiveCamera(String requestedCamera) {
        if (config == null || host == null) return;
        String cam = (requestedCamera != null) ? requestedCamera.trim() : "";
        if (BirdseyeInfo.isBirdseyeCamera(cam)) {
            openBirdseye();
            return;
        }
        if (cam.isEmpty()) {
            cam = config.getDefaultCamera();
            if (cam != null && !cam.isEmpty() && !config.isCameraAllowed(cam)) {
                cam = "";
            }
        }
        if ((cam == null || cam.isEmpty()) && pipCameraSelectOptions != null && pipCameraSelectOptions.length > 1) {
            cam = pipCameraSelectOptions[1];
        } else if ((cam == null || cam.isEmpty()) && cameraSelectOptions != null && cameraSelectOptions.length > 1) {
            cam = cameraSelectOptions[1];
        }
        if (cam == null || cam.isEmpty()) {
            showExplorerModal();
            return;
        }
        // 1. Lexical validation: camera names must be alphanumeric identifiers (no slashes, quotes, or control chars)
        if (!CAMERA_NAME_PATTERN.matcher(cam).matches()) {
            if (host != null) {
                host.log("Frigate: Ignored request with invalid camera name: " + cam);
            }
            return;
        }
        // 1b. Global includedCameras filter
        if (!config.isCameraAllowed(cam)) {
            if (host != null) {
                host.log("Frigate: Ignored request for excluded camera: " + cam);
            }
            return;
        }
        // 2. Strict whitelist: accept only camera names that Frigate has reported (or configured default)
        boolean isReported = cameraSelectOptions != null && containsOption(cameraSelectOptions, cam);
        boolean isConfiguredDefault = cam.equals(config.getDefaultCamera());
        if (!isReported && !isConfiguredDefault) {
            if (host != null) {
                host.log("Frigate: Ignored request for unknown camera: " + cam);
            }
            if (cameraSelectOptions == null || cameraSelectOptions.length <= 1) {
                refreshCameraSelectAsync();
            }
            return;
        }
        showPlayerModal(new FrigateEvent(null, cam, "Live", null, 1.0,
                0, 0, true, true, null, null));
    }

    @Override
    public synchronized void onEvent(String event, Map<String, Object> payload) {
        if ("overlay.closed".equals(event)) {
            if (payload != null) {
                Object key = payload.get("key");
                if (OVERLAY_EXPLORER.equals(key)) {
                    if (activeExplorerOverlay == null || activeExplorerOverlay.isDestroyed()) {
                        isExplorerOpen = false;
        updatePipSuppression();
                    }
                } else if (OVERLAY_PLAYER.equals(key)) {
                    if (activePlayerOverlay == null || activePlayerOverlay.isDestroyed()) {
                        isPlayerOpen = false;
        updatePipSuppression();
                        activeSelectCamera = SELECT_OPTION_CLOSED;
                        publishCurrentCameraSelectState();
                    }
                }
            }
        } else if (("select." + ENTITY_CAMERA_SELECT).equals(event) && payload != null) {
            Object optObj = payload.get("option");
            if (optObj instanceof String) {
                String option = ((String) optObj).trim();
                if (SELECT_OPTION_CLOSED.equals(option)) {
                    hidePlayerModal();
                } else if (containsOption(cameraSelectOptions, option)) {
                    openLiveCamera(option);
                } else {
                    publishCurrentCameraSelectState();
                }
            }
        } else if (("select." + ENTITY_PIP_CAMERA_SELECT).equals(event) && payload != null) {
            Object optObj = payload.get("option");
            if (optObj instanceof String) {
                String option = ((String) optObj).trim();
                if (SELECT_OPTION_CLOSED.equals(option)) {
                    if (pipManager != null) {
                        pipManager.hideManualOverlay();
                    }
                } else if (!BirdseyeInfo.isBirdseyeCamera(option) && containsOption(pipCameraSelectOptions, option)) {
                    if (pipManager != null) {
                        pipManager.showManualOverlay(option, null, null, null, null, null);
                    }
                } else {
                    publishCurrentPipCameraSelectState();
                }
            }
        } else if (("select." + ENTITY_PIP_MODE_SELECT).equals(event) && payload != null) {
            Object optObj = payload.get("option");
            if (optObj instanceof String) {
                String option = ((String) optObj).trim();
                if (containsOption(PIP_MODE_OPTIONS, option) && config != null) {
                    Map<String, Object> patch = Collections.<String, Object>singletonMap(
                            FrigateConfig.KEY_PIP_DISPLAY_MODE, option);
                    config.updateFrom(patch);
                    try {
                        if (host != null) host.updateSettings(patch);
                    } catch (Exception ignored) {}
                    if (pipManager != null) {
                        pipManager.onConfigurationChanged();
                    }
                }
                publishPipModeSelectState();
            }
        } else if ("settings.button".equals(event) && payload != null) {
            Object idObj = payload.get("id");
            Object runObj = payload.get("run");
            if ("testConnection".equals(idObj)) {
                if (runObj instanceof String) {
                    runConnectionTest((String) runObj);
                }
            } else if ("openExplorer".equals(idObj)) {
                showExplorerModal();
                if (runObj instanceof String && host != null) {
                    reportSetupResult(host, (String) runObj, "success",
                            FrigateI18n.tr(null, config, "plugin_explorer_opened"));
                }
            }
        } else if ("ks.screensaver.state".equals(event) && payload != null) {
            receivedScreensaverEvent = true;
            onScreensaverStateChanged(Boolean.TRUE.equals(payload.get("active")));
        } else if ("settings.cancel".equals(event) && payload != null) {
            Object runObj = payload.get("run");
            if (runObj instanceof String) {
                canceledSetupRuns.add((String) runObj);
            }
        }
    }

    private void runConnectionTest(final String runId) {
        final PluginHost currentHost = this.host;
        final FrigateConfig currentConfig = this.config;
        final FrigateApiClient currentClient = this.apiClient;
        final AsyncImageLoader currentLoader = this.imageLoader;
        if (currentHost == null || currentConfig == null || currentClient == null) {
            return;
        }
        if (!reportSetupResult(currentHost, runId, "running",
                FrigateI18n.tr(null, currentConfig, "plugin_testing_connection", currentConfig.getFrigateUrl()))) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                ConnectionTestResult result = currentClient.testConnection();
                if (canceledSetupRuns.remove(runId)) {
                    return;
                }
                if (currentLoader != null) {
                    currentLoader.setAuthToken(currentConfig.getAuthToken());
                }
                reportSetupResult(currentHost, runId, result.ok ? "success" : "error", result.message);
                try {
                    currentHost.status(result.message, !result.ok);
                    currentHost.publishTextSensor("frigate_status", "Frigate Status",
                            FrigateI18n.tr(null, currentConfig, result.ok ? "plugin_sensor_connected" : "plugin_sensor_error"));
                } catch (Throwable ignored) {}
                if (result.ok) {
                    refreshCameraSelectAsync();
                }
            } catch (Throwable t1) {
                try {
                    reportSetupResult(currentHost, runId, "error", t1.getMessage() != null ? t1.getMessage() : "Error");
                } catch (Throwable ignored) {}
            }
        }, "FrigatePlugin-ConnectTest");
        t.setDaemon(true);
        t.start();
    }

    private void refreshCameraSelectAsync() {
        final FrigateApiClient client = this.apiClient;
        if (client == null) return;
        client.fetchAllCameras(new FrigateApiClient.Callback<List<FrigateCamera>>() {
            @Override
            public void onSuccess(List<FrigateCamera> cameras) {
                synchronized (FrigatePlugin.this) {
                    lastAllDiscoveredCameras = (cameras != null) ? new ArrayList<>(cameras) : Collections.emptyList();
                    publishAllCameraSettingChoices(lastAllDiscoveredCameras);
                    lastDiscoveredCameras = filterAllowedCameras(lastAllDiscoveredCameras);
                    explorerCache.setCameras(lastDiscoveredCameras);
                    updateCameraSelectOptions(lastDiscoveredCameras);
                }
            }

            @Override
            public void onError(Exception error) {
                onCameraRefreshError();
            }
        });
        client.fetchBirdseyeInfo(new FrigateApiClient.Callback<BirdseyeInfo>() {
            @Override
            public void onSuccess(BirdseyeInfo info) {
                synchronized (FrigatePlugin.this) {
                    BirdseyeInfo next = (info != null) ? info : BirdseyeInfo.DISABLED;
                    if (!next.equals(lastBirdseyeInfo)) {
                        lastBirdseyeInfo = next;
                        updateCameraSelectOptions(lastDiscoveredCameras);
                    }
                }
            }

            @Override
            public void onError(Exception error) {
                // Keep cached Birdseye info on transient errors
            }
        });
    }

    private List<FrigateCamera> filterAllowedCameras(List<FrigateCamera> allCameras) {
        if (allCameras == null || allCameras.isEmpty()) return Collections.emptyList();
        if (config == null || config.getIncludedCameras().isEmpty()) {
            return new ArrayList<>(allCameras);
        }
        List<FrigateCamera> out = new ArrayList<>(allCameras.size());
        for (FrigateCamera cam : allCameras) {
            if (cam != null && config.isCameraAllowed(cam.getName())) {
                out.add(cam);
            }
        }
        return out;
    }

    private synchronized void publishAllCameraSettingChoices(List<FrigateCamera> allCameras) {
        if (host == null || allCameras == null || allCameras.isEmpty()) return;
        Map<String, String> seen = new LinkedHashMap<>();
        for (FrigateCamera cam : allCameras) {
            if (cam == null || cam.getName() == null) continue;
            String name = cam.getName().trim();
            if (!name.isEmpty() && !BirdseyeInfo.isBirdseyeCamera(name) && !seen.containsKey(name)) {
                seen.put(name, truncate(cam.getFriendlyName(), MAX_ENTITY_NAME_LENGTH));
            }
        }
        if (!seen.isEmpty()) {
            try {
                String[] idArr = seen.keySet().toArray(new String[0]);
                String[] labelArr = seen.values().toArray(new String[0]);
                host.setSettingChoices("includedCameras.camera", idArr, labelArr);
            } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
        }
    }

    private synchronized void onCameraRefreshError() {
        if (host == null) return;
        // Keep previously published cameras on transient errors; show Unavailable only before first load.
        if (cameraSelectOptions == null) {
            try {
                host.publishTextSensor(ENTITY_CAMERAS_SUMMARY, ENTITY_CAMERAS_SUMMARY_NAME,
                        FrigateI18n.tr(null, config, "plugin_sensor_unavailable"));
            } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
        }
    }

    private synchronized void updateCameraSelectOptions(List<FrigateCamera> cameras) {
        if (host == null || cameras == null) return;
        publishCameraReadings(cameras);
        boolean birdseyeEnabled = lastBirdseyeInfo != null && lastBirdseyeInfo.isEnabled();
        boolean hadAnyDiscovered = !lastAllDiscoveredCameras.isEmpty();
        if (cameras.isEmpty() && !birdseyeEnabled && !hadAnyDiscovered) return;

        Set<String> pipUnique = new LinkedHashSet<>();
        pipUnique.add(SELECT_OPTION_CLOSED);

        Set<String> fullUnique = new LinkedHashSet<>();
        fullUnique.add(SELECT_OPTION_CLOSED);
        if (birdseyeEnabled) {
            fullUnique.add(BirdseyeInfo.CAMERA_NAME);
        }

        for (FrigateCamera cam : cameras) {
            if (cam == null || cam.getName() == null) continue;
            String name = cam.getName().trim();
            if (!name.isEmpty() && name.length() <= 80 && !SELECT_OPTION_CLOSED.equals(name)
                    && !BirdseyeInfo.isBirdseyeCamera(name)) {
                if (pipUnique.size() < MAX_SELECT_OPTIONS) {
                    pipUnique.add(name);
                }
                if (fullUnique.size() < MAX_SELECT_OPTIONS) {
                    fullUnique.add(name);
                }
            }
        }

        if (fullUnique.size() > 1 || this.cameraSelectOptions != null) {
            String[] nextFullOptions = fullUnique.toArray(new String[0]);
            boolean fullChanged = !Arrays.equals(this.cameraSelectOptions, nextFullOptions);
            this.cameraSelectOptions = nextFullOptions;
            if (!isPlayerOpen || !containsOption(nextFullOptions, activeSelectCamera)) {
                activeSelectCamera = SELECT_OPTION_CLOSED;
            }
            if (fullChanged) {
                publishCurrentCameraSelectState();
            }
        }

        if (pipUnique.size() > 1 || this.pipCameraSelectOptions != null) {
            String[] nextPipOptions = pipUnique.toArray(new String[0]);
            boolean pipChanged = !Arrays.equals(this.pipCameraSelectOptions, nextPipOptions);
            this.pipCameraSelectOptions = nextPipOptions;
            if (!containsOption(nextPipOptions, activeSelectPipCamera)) {
                activeSelectPipCamera = SELECT_OPTION_CLOSED;
            }
            if (pipChanged) {
                publishCurrentPipCameraSelectState();
            }
        }
    }

    private synchronized void publishCameraReadings(List<FrigateCamera> cameras) {
        if (host == null) return;
        List<String> cameraNames = new ArrayList<>();
        List<String> cameraLabels = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        for (FrigateCamera cam : cameras) {
            if (cam == null || cam.getName() == null) continue;
            String name = cam.getName().trim();
            if (!name.isEmpty() && seenNames.add(name)) {
                cameraNames.add(name);
                cameraLabels.add(truncate(cam.getFriendlyName(), MAX_ENTITY_NAME_LENGTH));
            }
        }

        if (!cameraNames.isEmpty()) {
            try {
                String[] camArr = cameraNames.toArray(new String[0]);
                String[] labelArr = cameraLabels.toArray(new String[0]);
                host.setSettingChoices("pipCameras.camera", camArr, labelArr);
            } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
        }

        String summary;
        if (cameraNames.isEmpty()) {
            summary = FrigateI18n.tr(null, config, "plugin_sensor_none");
        } else {
            StringBuilder sb = new StringBuilder();
            sb.append(cameraNames.size()).append(": ");
            for (int i = 0; i < cameraNames.size(); i++) {
                String entry = (i > 0 ? ", " : "") + cameraNames.get(i);
                if (sb.length() + entry.length() + 3 > MAX_TEXT_SENSOR_STATE_LENGTH) {
                    sb.append("...");
                    break;
                }
                sb.append(entry);
            }
            summary = sb.toString();
        }
        try {
            host.publishTextSensor(ENTITY_CAMERAS_SUMMARY, ENTITY_CAMERAS_SUMMARY_NAME, summary);
        } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}

        Map<String, String> nextSensors = new LinkedHashMap<>();
        Map<String, String> nextNames = new LinkedHashMap<>();
        Set<String> usedKeys = new HashSet<>();
        usedKeys.add("frigate_status");
        usedKeys.add(ENTITY_CAMERA_SELECT);
        usedKeys.add(ENTITY_PIP_CAMERA_SELECT);
        usedKeys.add(ENTITY_PIP_MODE_SELECT);
        usedKeys.add(ENTITY_CAMERAS_SUMMARY);

        if (lastBirdseyeInfo != null && lastBirdseyeInfo.isEnabled() && nextSensors.size() < MAX_CAMERA_LINK_SENSORS) {
            String key = toCameraEntityKey(BirdseyeInfo.CAMERA_NAME, usedKeys);
            nextSensors.put(key, DASHBOARD_OPEN_BIRDSEYE);
            nextNames.put(key, "Birdseye");
        }

        for (String camName : cameraNames) {
            if (nextSensors.size() >= MAX_CAMERA_LINK_SENSORS) break;
            String link = DASHBOARD_OPEN_CAMERA_PREFIX + encodePathSegment(camName);
            if (link.length() > MAX_TEXT_SENSOR_STATE_LENGTH) continue;
            String key = toCameraEntityKey(camName, usedKeys);
            String entityName = truncate("Camera: " + camName, MAX_ENTITY_NAME_LENGTH);
            nextSensors.put(key, link);
            nextNames.put(key, entityName);
        }

        Iterator<Map.Entry<String, String>> existingIt = publishedCameraSensors.entrySet().iterator();
        while (existingIt.hasNext()) {
            Map.Entry<String, String> entry = existingIt.next();
            if (!nextSensors.containsKey(entry.getKey())) {
                try {
                    host.removeTextSensor(entry.getKey());
                } catch (UnsupportedOperationException | LinkageError | IllegalStateException ignored) {}
                existingIt.remove();
            }
        }

        for (Map.Entry<String, String> entry : nextSensors.entrySet()) {
            String key = entry.getKey();
            String link = entry.getValue();
            String entityName = nextNames.get(key);
            String signature = entityName + "\n" + link;
            if (!signature.equals(publishedCameraSensors.get(key))) {
                try {
                    host.publishTextSensor(key, entityName, link);
                    publishedCameraSensors.put(key, signature);
                } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
            }
        }
    }

    private static String toCameraEntityKey(String camName, Set<String> usedKeys) {
        String lower = camName.toLowerCase(Locale.US);
        StringBuilder sanitized = new StringBuilder("cam_");
        boolean lastUnderscore = true;
        for (int i = 0; i < lower.length() && sanitized.length() < MAX_ENTITY_KEY_LENGTH; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sanitized.append(c);
                lastUnderscore = false;
            } else if (!lastUnderscore) {
                sanitized.append('_');
                lastUnderscore = true;
            }
        }
        while (sanitized.length() > 4 && sanitized.charAt(sanitized.length() - 1) == '_') {
            sanitized.setLength(sanitized.length() - 1);
        }
        if (sanitized.length() <= 4) {
            sanitized.append(Integer.toHexString(camName.hashCode() & 0x7fffffff));
        }
        String base = truncate(sanitized.toString(), MAX_ENTITY_KEY_LENGTH);
        String candidate = base;
        int suffix = 2;
        while (usedKeys.contains(candidate)) {
            String suffixStr = "_" + suffix++;
            candidate = truncate(base, MAX_ENTITY_KEY_LENGTH - suffixStr.length()) + suffixStr;
        }
        usedKeys.add(candidate);
        return candidate;
    }

    private void updatePipSuppression() {
        if (pipManager != null) {
            boolean playerUnderScreensaver = config != null && config.isAllowScreensaverOverPlayer();
            boolean playerVisible = isPlayerOpen && (!isScreensaverActive || !playerUnderScreensaver);
            boolean explorerVisible = (isExplorerOpen || isExplorerViewVisible) && !isScreensaverActive;
            pipManager.setSuppressed(explorerVisible || playerVisible);
        }
    }

    private void refreshPipObjectChoicesAsync() {
        final PluginHost activeHost = this.host;
        final FrigateConfig activeConfig = this.config;
        final FrigateApiClient client = this.apiClient;
        if (activeHost == null || activeConfig == null || client == null) return;
        client.fetchTrackedObjects(new FrigateApiClient.Callback<List<String>>() {
            @Override
            public void onSuccess(List<String> labels) {
                publishObjectChoices(activeHost, activeConfig, labels);
            }

            @Override
            public void onError(Exception error) {
                publishObjectChoices(activeHost, activeConfig, java.util.Arrays.asList(
                        "person", "car", "dog", "cat", "package", "bicycle", "motorcycle"));
            }
        });
    }

    private static void publishObjectChoices(PluginHost activeHost, FrigateConfig activeConfig, List<String> labels) {
        if (activeHost == null || labels == null || labels.isEmpty()) return;
        try {
            String[] ids = labels.toArray(new String[0]);
            String[] display = new String[ids.length];
            for (int i = 0; i < ids.length; i++) {
                display[i] = FrigateI18n.translateObjectLabel(null, activeConfig, ids[i]);
            }
            activeHost.setSettingChoices("pipObjects.object", ids, display);
        } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
    }

    private static String encodePathSegment(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
        } catch (Exception ignored) {
            return value;
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) return value;
        return value.substring(0, Math.max(0, maxLength));
    }

    private synchronized void publishCurrentCameraSelectState() {
        if (host == null || cameraSelectOptions == null || cameraSelectOptions.length == 0) return;
        String state = containsOption(cameraSelectOptions, activeSelectCamera)
                ? activeSelectCamera
                : SELECT_OPTION_CLOSED;
        try {
            host.publishSelect(ENTITY_CAMERA_SELECT, ENTITY_CAMERA_SELECT_NAME, cameraSelectOptions, state);
        } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
    }

    private synchronized void publishCurrentPipCameraSelectState() {
        if (host == null || pipCameraSelectOptions == null || pipCameraSelectOptions.length == 0) return;
        String state = containsOption(pipCameraSelectOptions, activeSelectPipCamera)
                ? activeSelectPipCamera
                : SELECT_OPTION_CLOSED;
        try {
            host.publishSelect(ENTITY_PIP_CAMERA_SELECT, ENTITY_PIP_CAMERA_SELECT_NAME, pipCameraSelectOptions, state);
        } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
    }

    private synchronized void publishPipModeSelectState() {
        if (host == null || config == null) return;
        String mode = config.getPipDisplayMode();
        String state = "Disabled";
        if ("dashboard".equals(mode)) {
            state = "Dashboard only";
        } else if ("both".equals(mode)) {
            state = "Dashboard & screensaver";
        }
        try {
            host.publishSelect(ENTITY_PIP_MODE_SELECT, ENTITY_PIP_MODE_SELECT_NAME, PIP_MODE_OPTIONS, state);
        } catch (UnsupportedOperationException | LinkageError | IllegalArgumentException | IllegalStateException ignored) {}
    }

    private static boolean containsOption(String[] options, String target) {
        if (options == null || target == null) return false;
        for (String opt : options) {
            if (target.equals(opt)) return true;
        }
        return false;
    }

    private boolean reportSetupResult(PluginHost h, String runId, String state, String message) {
        if (h == null) return false;
        try {
            return h.setupResult(runId, state, message);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public synchronized void stop() {
        if (config != null) {
            FrigateWebStreamController.clearAuthCookies(config.getFrigateUrl());
        }
        if (host != null) {
            try {
                host.removeTextSensor("frigate_status");
            } catch (Throwable ignored) {}
            try {
                host.hideOverlay(OVERLAY_PLAYER);
            } catch (Throwable ignored) {}
            try {
                host.hideOverlay(OVERLAY_EXPLORER);
            } catch (Throwable ignored) {}
            try {
                host.unregisterView(VIEW_EXPLORER);
            } catch (Throwable ignored) {}
            try {
                host.unsubscribe("screensaver.state");
            } catch (Throwable ignored) {}
        }
        if (apiClient != null) {
            apiClient.shutdown();
            apiClient = null;
        }
        if (imageLoader != null) {
            imageLoader.shutdown();
            imageLoader = null;
        }
        if (pipManager != null) {
            pipManager.stop();
            pipManager = null;
        }
        FrigateEventsWsClient.shutdownShared();
        AsyncImageLoader.clearAllStaticCaches();
        FrigateClipCacheManager.clearAllCachedClips();
        this.host = null;
        this.config = null;
        this.isExplorerOpen = false;
        this.isPlayerOpen = false;
        this.isExplorerViewVisible = false;
        this.isScreensaverActive = false;
        this.receivedScreensaverEvent = false;
        this.activeExplorerOverlay = null;
        this.activeExplorerView = null;
        this.explorerCache.clear();
        this.activePlayerOverlay = null;
        this.explorerOverlayGeneration = 0L;
        this.playerOverlayGeneration = 0L;
        this.lastPlayerEvent = null;
        this.cameraSelectOptions = null;
        this.pipCameraSelectOptions = null;
        this.lastAllDiscoveredCameras = Collections.emptyList();
        this.lastDiscoveredCameras = Collections.emptyList();
        this.lastBirdseyeInfo = BirdseyeInfo.DISABLED;
        this.activeSelectCamera = SELECT_OPTION_CLOSED;
        this.activeSelectPipCamera = SELECT_OPTION_CLOSED;
        this.publishedCameraSensors.clear();
        this.canceledSetupRuns.clear();
    }

    public FrigateConfig getConfig() {
        return config;
    }

    public FrigateApiClient getApiClient() {
        return apiClient;
    }

    public AsyncImageLoader getImageLoader() {
        return imageLoader;
    }

    /**
     * Toggles the full Frigate explorer overlay.
     */
    public synchronized void toggleExplorer() {
        if (host == null) return;

        if (isExplorerOpen) {
            hideExplorerModal();
        } else {
            showExplorerModal();
        }
    }

    private void showExplorerModal() {
        if (host == null) return;
        isExplorerOpen = true;
        updatePipSuppression();
        final long generation = ++explorerOverlayGeneration;

        OverlaySpec spec = OverlaySpec.fullScreen()
                .layer(OverlaySpec.LAYER_VIEWS)
                .touchable(true);

        host.showOverlay(OVERLAY_EXPLORER, spec, new OverlayFactory() {
            @Override
            public View create(Context context, KsTheme theme) {
                isExplorerOpen = true;
        updatePipSuppression();
                FrigateExplorerOverlay overlay = new FrigateExplorerOverlay(
                        context,
                        theme,
                        apiClient,
                        config,
                        imageLoader,
                        () -> hideExplorerModal(),
                        event -> onEventSelected(event)
                );
                overlay.setSharedCache(explorerCache);
                overlay.setPlayerStateProvider(() -> isPlayerOpen || isScreensaverActive);
                activeExplorerOverlay = overlay;
                View root = overlay.buildView();
                root.setTag(overlay);
                return root;
            }

            @Override
            public void onThemeChanged(View view, KsTheme theme) {
                Object tag = (view != null) ? view.getTag() : null;
                if (tag instanceof FrigateExplorerOverlay) {
                    ((FrigateExplorerOverlay) tag).onThemeChanged(theme);
                }
            }

            @Override
            public void onDestroy(View view) {
                Object tag = (view != null) ? view.getTag() : null;
                if (tag instanceof FrigateExplorerOverlay) {
                    FrigateExplorerOverlay deadOverlay = (FrigateExplorerOverlay) tag;
                    if (activeExplorerOverlay == deadOverlay) {
                        activeExplorerOverlay = null;
                        isExplorerOpen = false;
        updatePipSuppression();
                    }
                    deadOverlay.onDestroy();
                }
            }
        });
    }

    public synchronized void hideExplorerModal() {
        if (host == null) return;
        explorerOverlayGeneration++;
        host.hideOverlay(OVERLAY_EXPLORER);
        isExplorerOpen = false;
        updatePipSuppression();
        final FrigateExplorerOverlay deadExplorer = activeExplorerOverlay;
        activeExplorerOverlay = null;
        if (deadExplorer != null) {
            runOnMainThread(deadExplorer::onDestroy);
        }
    }

    /**
     * Opens the native video player modal for the selected event or camera clip.
     */
    public synchronized void showPlayerModal(FrigateEvent event) {
        if (host == null) return;
        isPlayerOpen = true;
        updatePipSuppression();
        lastPlayerEvent = event;
        final long generation = ++playerOverlayGeneration;
        String eventCam = (event != null && event.getCamera() != null) ? event.getCamera().trim() : "";
        if (!eventCam.isEmpty() && containsOption(cameraSelectOptions, eventCam)) {
            activeSelectCamera = eventCam;
            publishCurrentCameraSelectState();
        }

        final boolean allowScreensaver = config != null && config.isAllowScreensaverOverPlayer();
        OverlaySpec spec = OverlaySpec.fullScreen()
                .layer(allowScreensaver ? OverlaySpec.LAYER_VIEWS : OverlaySpec.LAYER_TOP)
                .touchable(true);

        host.showOverlay(OVERLAY_PLAYER, spec, new OverlayFactory() {
            @Override
            public View create(Context context, KsTheme theme) {
                isPlayerOpen = true;
                updatePipSuppression();
                FrigatePlayerOverlay player = new FrigatePlayerOverlay(
                        context,
                        theme,
                        host,
                        apiClient,
                        config,
                        event,
                        () -> hidePlayerModal()
                );
                if (allowScreensaver && isScreensaverActive) {
                    player.setInitiallyHiddenByScreensaver(true);
                }
                activePlayerOverlay = player;
                View root = player.buildView();
                root.setTag(player);
                return root;
            }

            @Override
            public void onThemeChanged(View view, KsTheme theme) {
                Object tag = (view != null) ? view.getTag() : null;
                if (tag instanceof FrigatePlayerOverlay) {
                    ((FrigatePlayerOverlay) tag).onThemeChanged(theme);
                }
            }

            @Override
            public void onDestroy(View view) {
                Object tag = (view != null) ? view.getTag() : null;
                if (tag instanceof FrigatePlayerOverlay) {
                    FrigatePlayerOverlay deadPlayer = (FrigatePlayerOverlay) tag;
                    if (activePlayerOverlay == deadPlayer) {
                        activePlayerOverlay = null;
                        isPlayerOpen = false;
        updatePipSuppression();
                    }
                    deadPlayer.onDestroy();
                }
                if (activeExplorerOverlay != null && !activeExplorerOverlay.isDestroyed()) {
                    activeExplorerOverlay.onResumeFromPlayer();
                }
                if (isExplorerViewVisible && activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                    activeExplorerView.onResumeFromPlayer();
                }
            }
        });
    }

    public synchronized void hidePlayerModal() {
        if (host == null) return;
        playerOverlayGeneration++;
        host.hideOverlay(OVERLAY_PLAYER);
        isPlayerOpen = false;
        updatePipSuppression();
        lastPlayerEvent = null;
        activeSelectCamera = SELECT_OPTION_CLOSED;
        publishCurrentCameraSelectState();
        final FrigatePlayerOverlay deadPlayer = activePlayerOverlay;
        activePlayerOverlay = null;
        final FrigateExplorerOverlay explorer = activeExplorerOverlay;
        final FrigateExplorerOverlay explorerView = isExplorerViewVisible ? activeExplorerView : null;
        runOnMainThread(() -> {
            if (deadPlayer != null) {
                deadPlayer.onDestroy();
            }
            if (explorer != null && !explorer.isDestroyed()) {
                explorer.onResumeFromPlayer();
            }
            if (explorerView != null && !explorerView.isDestroyed()) {
                explorerView.onResumeFromPlayer();
            }
        });
    }

    private void subscribeScreensaverState() {
        final PluginHost activeHost = this.host;
        if (activeHost == null) return;
        try {
            activeHost.subscribe("screensaver.state");
            activeHost.executeCommand("isScreensaverActive", Collections.emptyMap(), (ok, data, error) -> {
                if (ok) {
                    synchronized (FrigatePlugin.this) {
                        if (!receivedScreensaverEvent) {
                            onScreensaverStateChanged(Boolean.TRUE.equals(data));
                        }
                    }
                }
            });
        } catch (UnsupportedOperationException | LinkageError | IllegalStateException | SecurityException ignored) {
            // Host does not expose host.read screensaver events
        }
    }

    private synchronized void onScreensaverStateChanged(boolean active) {
        if (this.isScreensaverActive == active) return;
        this.isScreensaverActive = active;
        updatePipSuppression();
        boolean playerUnderScreensaver = config != null && config.isAllowScreensaverOverPlayer();
        if (playerUnderScreensaver && isPlayerOpen
                && activePlayerOverlay != null && !activePlayerOverlay.isDestroyed()) {
            final FrigatePlayerOverlay player = activePlayerOverlay;
            if (active) {
                runOnMainThread(player::onHiddenByScreensaver);
            } else {
                runOnMainThread(player::onShownAfterScreensaver);
            }
        }
        if (!active && !isPlayerOpen) {
            if (isExplorerOpen && activeExplorerOverlay != null && !activeExplorerOverlay.isDestroyed()) {
                final FrigateExplorerOverlay explorer = activeExplorerOverlay;
                runOnMainThread(explorer::onResumeFromPlayer);
            }
            if (isExplorerViewVisible && activeExplorerView != null && !activeExplorerView.isDestroyed()) {
                final FrigateExplorerOverlay explorerView = activeExplorerView;
                runOnMainThread(explorerView::onResumeFromPlayer);
            }
        }
    }

    private void registerPluginViews() {
        if (host == null) return;
        try {
            host.registerView(VIEW_EXPLORER, new PluginViewFactory() {
                @Override
                public View create(Context context, KsTheme theme, KsViewContext viewContext) {
                    FrigateExplorerOverlay overlay = new FrigateExplorerOverlay(
                            context,
                            theme,
                            apiClient,
                            config,
                            imageLoader,
                            viewContext::close,
                            event -> onEventSelected(event)
                    );
                    overlay.setViewContext(viewContext);
                    overlay.setSharedCache(explorerCache);
                    overlay.setPlayerStateProvider(() -> isPlayerOpen || isScreensaverActive);
                    synchronized (FrigatePlugin.this) {
                        activeExplorerView = overlay;
                    }
                    View root = overlay.buildView();
                    root.setTag(overlay);
                    return root;
                }

                @Override
                public void onThemeChanged(View view, KsTheme theme) {
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onThemeChanged(theme);
                    }
                }

                @Override
                public void onLayoutChanged(View view, KsViewContext viewContext) {
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onHostLayoutChanged(viewContext);
                    }
                }

                @Override
                public void onTabSelected(View view, String tabId) {
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onHostTabSelected(tabId);
                    }
                }

                @Override
                public void onAction(View view, String actionId) {
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onHostAction(actionId);
                    }
                }

                @Override
                public void onShow(View view, List<String> args) {
                    synchronized (FrigatePlugin.this) {
                        isExplorerViewVisible = true;
                        updatePipSuppression();
                    }
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onViewShow(args);
                    }
                }

                @Override
                public void onHide(View view) {
                    synchronized (FrigatePlugin.this) {
                        isExplorerViewVisible = false;
                        updatePipSuppression();
                    }
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        ((FrigateExplorerOverlay) tag).onViewHide();
                    }
                }

                @Override
                public void onDestroy(View view) {
                    Object tag = (view != null) ? view.getTag() : null;
                    if (tag instanceof FrigateExplorerOverlay) {
                        FrigateExplorerOverlay deadView = (FrigateExplorerOverlay) tag;
                        synchronized (FrigatePlugin.this) {
                            if (activeExplorerView == deadView) {
                                activeExplorerView = null;
                                isExplorerViewVisible = false;
                                updatePipSuppression();
                            }
                        }
                        deadView.onDestroy();
                    }
                }
            });
        } catch (UnsupportedOperationException | LinkageError ignored) {
            // Host does not support full-screen plugin views
        }
    }

    private void runOnMainThread(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    /**
     * Invoked when an event card is tapped in the explorer.
     */
    public void onEventSelected(FrigateEvent event) {
        showPlayerModal(event);
    }
}
