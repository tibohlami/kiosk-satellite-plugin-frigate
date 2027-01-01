// SPDX-License-Identifier: Apache-2.0
package io.github.tibohlami.ksplugins.frigate.ui;

import android.animation.ObjectAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.KsViewContext;
import me.jxl.kiosk.plugins.KsViewHeader;
import me.jxl.kiosk.plugins.PluginHost;
import io.github.tibohlami.ksplugins.frigate.api.FrigateApiClient;
import io.github.tibohlami.ksplugins.frigate.api.FrigateEventsWsClient;
import io.github.tibohlami.ksplugins.frigate.api.FrigateHttpHelper;
import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import io.github.tibohlami.ksplugins.frigate.model.BirdseyeInfo;
import io.github.tibohlami.ksplugins.frigate.model.FrigateCamera;
import io.github.tibohlami.ksplugins.frigate.model.FrigateEvent;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Modern, full-screen, opaque dashboard for Frigate Explorer.
 * Styled with crisp Material Design vector icons:
 * - Top title bar with Frigate Explorer branding, status subtitle, navigation tabs, refresh button, and close button.
 * - Home view: Horizontal scrollable "Last Events" and Live Cameras grid.
 * - Events view: Chronological event browser with filters and interactive timeline ruler.
 * - Full support for configurable UI scaling (`uiScale`).
 */
public class FrigateExplorerOverlay {

    private static final int RECENT_EVENT_CARD_WIDTH_DP = 180;
    private static final int RECENT_EVENT_CARD_HEIGHT_DP = 135;
    private static final Pattern CAMERA_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    public interface EventClickListener {
        void onEventClick(FrigateEvent event);
    }

    /**
     * Lightweight in-memory state preserved across Plugin View destroy/create cycles
     * so Compass swipes land on an already-populated screen without a blank reload flash.
     */
    public static final class ExplorerCache {
        private final List<FrigateCamera> cameras = new ArrayList<>();
        private boolean hasCameras = false;
        private final List<FrigateEvent> recentEvents = new ArrayList<>();
        private String recentEventsSeverity = null;
        private boolean hasEvents = false;
        private int lastCameraCardHeight = 0;
        private boolean lastCameraCardHeightNarrow = false;

        public synchronized void setCameras(List<FrigateCamera> list) {
            cameras.clear();
            if (list != null) {
                cameras.addAll(list);
            }
            hasCameras = true;
        }

        public synchronized boolean copyCamerasTo(List<FrigateCamera> target) {
            if (!hasCameras || cameras.isEmpty()) return false;
            target.clear();
            target.addAll(cameras);
            return true;
        }

        public synchronized void setRecentEvents(String severity, List<FrigateEvent> list) {
            recentEvents.clear();
            if (list != null) {
                recentEvents.addAll(list);
            }
            recentEventsSeverity = severity;
            hasEvents = true;
        }

        public synchronized boolean copyRecentEventsTo(String expectedSeverity, List<FrigateEvent> target) {
            if (!hasEvents || expectedSeverity == null || !expectedSeverity.equals(recentEventsSeverity)) {
                return false;
            }
            target.clear();
            target.addAll(recentEvents);
            return true;
        }

        public synchronized void setLastCameraCardHeight(int height, boolean narrow) {
            if (height > 0) {
                lastCameraCardHeight = height;
                lastCameraCardHeightNarrow = narrow;
            }
        }

        public synchronized int getLastCameraCardHeight(boolean narrow) {
            return (lastCameraCardHeight > 0 && lastCameraCardHeightNarrow == narrow) ? lastCameraCardHeight : 0;
        }

        public synchronized void resetCardHeight() {
            lastCameraCardHeight = 0;
        }

        public synchronized void clear() {
            cameras.clear();
            hasCameras = false;
            recentEvents.clear();
            recentEventsSeverity = null;
            hasEvents = false;
            lastCameraCardHeight = 0;
        }
    }

    private final Context context;
    private KsTheme theme;
    private final FrigateApiClient apiClient;
    private final FrigateConfig config;
    private final AsyncImageLoader imageLoader;
    private final Runnable onClose;
    private final EventClickListener eventClickListener;
    private final Handler mainHandler;
    private PlayerStateProvider playerStateProvider;
    private KsViewContext viewContext;
    private ExplorerCache sharedCache;
    private boolean isHostedViewVisible = false;
    private boolean isNarrowLayout = false;
    private boolean initialDataLoaded = false;
    private String lastSentHeaderSignature = null;

    public interface PlayerStateProvider {
        boolean isPlayerActive();
    }

    private LinearLayout mainPane;
    private LinearLayout homeTabBtn;
    private LinearLayout eventsTabBtn;
    private LinearLayout birdseyeTabBtn;
    private ScrollView homeScrollView;
    private View eventsBrowserRoot;
    private FrigateEventsBrowserView eventsBrowser;
    private LinearLayout recentEventsContainer;
    private HorizontalScrollView eventsScroll;
    private LinearLayout camerasGridContainer;
    private TextView eventsSectionTitle;
    private TextView camerasSectionTitle;
    private TextView statusTextView;
    private TextView headerTitleView;
    private View statusDotView;
    private TextView statusSubtitleView;
    private FrameLayout refreshBtn;
    private ImageView refreshIconView;
    private FrameLayout closeBtn;
    private ImageView closeIcon;
    private ObjectAnimator refreshSpinAnimator;
    private long refreshSpinStartedAtMs = 0L;

    private boolean isEventsBrowserActive = false;
    private boolean eventsRefreshInFlight = false;

    private final FrigatePreviewPlayerController recentPreviewController;
    private final Map<String, View> recentHighlightMap = new HashMap<>();
    private final Map<String, String> recentSeverityMap = new HashMap<>();
    private final List<TextView> recentEventCameraViews = new ArrayList<>();
    private String selectedRecentEventId = null;
    private int currentCameraCardHeight = 0;
    private BirdseyeInfo birdseyeInfo = BirdseyeInfo.DISABLED;
    private boolean birdseyeCardRendered = false;
    private boolean camerasLoadedOnce = false;
    private final List<FrigateCamera> discoveredCameras = new ArrayList<>();
    private final List<FrigateEvent> loadedEvents = new ArrayList<>();
    private final Map<String, ImageView> cameraPreviewMap = new LinkedHashMap<>();
    private static final long ACTIVE_SNAPSHOT_INTERVAL_MS = 450L;
    private static final long BIRDSEYE_ACTIVE_SNAPSHOT_INTERVAL_MS = 1000L;
    private static final long IDLE_SNAPSHOT_INTERVAL_MS = 3000L;
    private static final long ADAPTIVE_TICK_MS = 450L;
    private static final long ONGOING_RECONCILE_WS_MS = 15000L;

    private final Map<String, View> cameraHighlightMap = new HashMap<>();
    private final Map<String, LinearLayout> cameraBadgeMap = new HashMap<>();
    private final Map<String, Long> lastSnapshotRequestMs = new HashMap<>();
    private final Set<String> activeMotionCameras = new HashSet<>();
    private final Map<String, FrigateEvent> activeEventsById = new LinkedHashMap<>();
    private final Map<String, String> activeReviewSeverityById = new LinkedHashMap<>();
    private final Map<String, String> activeReviewCamById = new HashMap<>();
    private FrigateEventsWsClient explorerWsClient;
    private FrigateEventsWsClient.Listener explorerWsListener;
    private long lastOngoingPollMs = 0L;
    private boolean ongoingPollInFlight = false;
    private volatile boolean isDestroyed = false;

    public boolean isOverlayVisible() {
        if (isDestroyed || mainPane == null) return false;
        if (playerStateProvider != null && playerStateProvider.isPlayerActive()) return false;
        if (viewContext != null) {
            return isHostedViewVisible && mainPane.isShown();
        }
        if (!mainPane.isShown()) return false;
        if (mainPane.getWindowVisibility() != View.VISIBLE) return false;
        if (!mainPane.hasWindowFocus()) return false;
        return true;
    }

    public void setViewContext(KsViewContext viewContext) {
        this.viewContext = viewContext;
        this.isNarrowLayout = viewContext != null && KsViewContext.LAYOUT_NARROW.equals(viewContext.layoutClass());
    }

    public void setSharedCache(ExplorerCache sharedCache) {
        this.sharedCache = sharedCache;
    }

    public void setPlayerStateProvider(PlayerStateProvider provider) {
        this.playerStateProvider = provider;
    }

    public void onViewShow(List<String> args) {
        if (isDestroyed) return;
        isHostedViewVisible = true;
        boolean handledArgs = false;
        if (args != null && !args.isEmpty()) {
            String first = args.get(0);
            if ("events".equalsIgnoreCase(first)) {
                String camArg = (args.size() > 1 && args.get(1) != null && !args.get(1).trim().isEmpty())
                        ? args.get(1).trim()
                        : null;
                if (camArg != null && (!CAMERA_NAME_PATTERN.matcher(camArg).matches()
                        || (config != null && !config.isCameraAllowed(camArg)))) {
                    camArg = null;
                }
                openEventsBrowser(camArg);
                handledArgs = true;
            } else if ("home".equalsIgnoreCase(first)) {
                if (isEventsBrowserActive) {
                    showHomeView();
                    handledArgs = true;
                }
            }
        }
        startExplorerWsClient();
        mainHandler.removeCallbacks(snapshotRefreshTask);
        mainHandler.removeCallbacks(eventsRefreshTask);
        mainHandler.postDelayed(snapshotRefreshTask, ADAPTIVE_TICK_MS);
        mainHandler.postDelayed(eventsRefreshTask, 15000);
        if (!initialDataLoaded) {
            initialDataLoaded = true;
            boolean hadCachedGrid = !cameraPreviewMap.isEmpty();
            boolean hadCachedEvents = !loadedEvents.isEmpty();
            loadCameras();
            loadEvents(hadCachedEvents);
            if (!isEventsBrowserActive && hadCachedGrid) {
                refreshAllCameraSnapshots();
                pollOngoingEvents();
            }
        } else if (!isEventsBrowserActive) {
            refreshAllCameraSnapshots();
            loadEvents(true);
            pollOngoingEvents();
        } else if (!handledArgs && eventsBrowser != null) {
            eventsBrowser.refresh();
        }
        syncHostHeader();
    }

    public void onViewHide() {
        isHostedViewVisible = false;
        mainHandler.removeCallbacks(snapshotRefreshTask);
        mainHandler.removeCallbacks(eventsRefreshTask);
        recentPreviewController.detach();
        if (eventsBrowser != null) {
            eventsBrowser.detachPreview();
        }
        if (explorerWsListener != null) {
            FrigateEventsWsClient.releaseShared(explorerWsListener);
            explorerWsListener = null;
        }
        explorerWsClient = null;
    }

    public void onHostTabSelected(String tabId) {
        if (isDestroyed) return;
        if ("events".equals(tabId)) {
            openEventsBrowser();
        } else if ("home".equals(tabId)) {
            showHomeView();
        }
    }

    public void onHostAction(String actionId) {
        if (isDestroyed) return;
        if ("birdseye".equals(actionId)) {
            if (isBirdseyeEnabled()) {
                openLivePlayer(BirdseyeInfo.CAMERA_NAME);
            }
        } else if ("refresh".equals(actionId)) {
            loadCameras(true);
            if (isEventsBrowserActive && eventsBrowser != null) {
                eventsBrowser.refresh();
            } else {
                refreshAllCameraSnapshots();
                loadEvents(false);
                pollOngoingEvents();
            }
        }
    }

    public void onHostLayoutChanged(KsViewContext ctx) {
        if (isDestroyed || ctx == null) return;
        this.viewContext = ctx;
        boolean narrow = KsViewContext.LAYOUT_NARROW.equals(ctx.layoutClass());
        if (narrow != isNarrowLayout) {
            isNarrowLayout = narrow;
            if (!isEventsBrowserActive) {
                renderCamerasGrid();
            }
        }
        if (eventsBrowser != null) {
            eventsBrowser.onLayoutChanged(ctx);
        }
    }

    public void onLanguageChanged() {
        mainHandler.post(() -> {
            if (isDestroyed) return;
            syncHostHeader();
            renderRecentEvents();
            renderCamerasGrid();
            if (eventsBrowser != null) {
                eventsBrowser.refresh();
            }
        });
    }

    public void syncHostHeader() {
        if (viewContext == null || isDestroyed) return;
        String activeTab = isEventsBrowserActive ? "events" : "home";
        boolean birdseyeEnabled = isBirdseyeEnabled();
        String homeLabel = tr("tab_home");
        String eventsLabel = tr("tab_events");
        String birdseyeLabel = tr("tab_birdseye");
        String refreshLabel = tr("common_refresh");
        String signature = activeTab + "|" + birdseyeEnabled + "|" + homeLabel
                + "|" + eventsLabel + "|" + birdseyeLabel + "|" + refreshLabel;
        if (signature.equals(lastSentHeaderSignature)) {
            return;
        }
        lastSentHeaderSignature = signature;
        KsViewHeader header = KsViewHeader.create()
                .addTab("home", homeLabel, "mdi:home")
                .addTab("events", eventsLabel, "mdi:calendar-clock")
                .activeTab(activeTab);
        if (birdseyeEnabled) {
            header.addAction("birdseye", birdseyeLabel, "mdi:view-grid", false);
        }
        header.addAction("refresh", refreshLabel, "mdi:refresh", false);
        viewContext.setHeader(header);
    }

    public void onResumeFromPlayer() {
        if (isDestroyed || !isOverlayVisible()) return;
        refreshAllCameraSnapshots();
        loadEvents(true);
        pollOngoingEvents();
    }

    private final Runnable snapshotRefreshTask = new Runnable() {
        @Override
        public void run() {
            if (isDestroyed) return;
            if (isOverlayVisible() && !isEventsBrowserActive) {
                refreshCameraSnapshotsAdaptive();
                long now = android.os.SystemClock.elapsedRealtime();
                long pollInterval = (explorerWsClient != null && explorerWsClient.isConnected())
                        ? ONGOING_RECONCILE_WS_MS
                        : IDLE_SNAPSHOT_INTERVAL_MS;
                if (now - lastOngoingPollMs >= pollInterval) {
                    lastOngoingPollMs = now;
                    pollOngoingEvents();
                }
            }
            mainHandler.postDelayed(this, ADAPTIVE_TICK_MS);
        }
    };

    private final Runnable eventsRefreshTask = new Runnable() {
        @Override
        public void run() {
            if (isDestroyed) return;
            if (isOverlayVisible() && !isEventsBrowserActive) {
                loadEvents(true);
            }
            mainHandler.postDelayed(this, 15000);
        }
    };

    public FrigateExplorerOverlay(Context context,
                                  KsTheme theme,
                                  FrigateApiClient apiClient,
                                  FrigateConfig config,
                                  AsyncImageLoader imageLoader,
                                  Runnable onClose,
                                  EventClickListener eventClickListener) {
        this.context = context;
        this.theme = theme;
        this.apiClient = apiClient;
        this.config = config;
        this.imageLoader = imageLoader;
        this.onClose = onClose;
        this.eventClickListener = eventClickListener;
        this.birdseyeInfo = (apiClient != null) ? apiClient.getCachedBirdseyeInfo() : BirdseyeInfo.DISABLED;
        this.recentPreviewController = new FrigatePreviewPlayerController(context, config, apiClient);
        this.mainHandler = new Handler(Looper.getMainLooper());
    }

    /**
     * Scales DP values according to user-configured uiScale.
     */
    private int s(float dp) {
        float scale = (config != null) ? config.getUiScale() : 1.0f;
        return Math.max(1, Math.round(theme.px(Math.round(dp * scale))));
    }

    /**
     * Scales SP font sizes according to user-configured uiScale.
     */
    private float sp(float sp) {
        float scale = (config != null) ? config.getUiScale() : 1.0f;
        return sp * scale;
    }

    public View buildView() {
        // Completely opaque, full screen root layout (no transparency)
        mainPane = new LinearLayout(context);
        mainPane.setOrientation(LinearLayout.VERTICAL);
        mainPane.setBackgroundColor(viewContext != null ? FrigateTheme.groundColor(theme) : FrigateTheme.surface(theme));
        int pad = s(16);
        int topPad = (viewContext != null) ? s(8) : pad;
        mainPane.setPadding(pad, topPad, pad, pad);

        // Top Title Bar (overlay mode only; hosted plugin views use Kiosk Satellite's shared header bar)
        if (viewContext == null) {
            mainPane.addView(buildHeaderBar());
        } else {
            syncHostHeader();
        }

        // Status view (Loading / Errors)
        statusTextView = new TextView(context);
        statusTextView.setVisibility(View.GONE);
        statusTextView.setGravity(Gravity.CENTER);
        statusTextView.setPadding(0, s(8), 0, s(8));
        statusTextView.setTextSize(sp(14));
        statusTextView.setTextColor(FrigateTheme.onSurfaceVariant(theme));
        statusTextView.setTypeface(FrigateTheme.typeface(theme, 400));
        mainPane.addView(statusTextView);

        // Scrollable Home content (Recent Events + Cameras Grid)
        homeScrollView = new ScrollView(context);
        homeScrollView.setFillViewport(true);
        homeScrollView.setVerticalScrollBarEnabled(false);

        LinearLayout contentCol = new LinearLayout(context);
        contentCol.setOrientation(LinearLayout.VERTICAL);

        // --- SECTION 1: Last Events ---
        eventsSectionTitle = new TextView(context);
        eventsSectionTitle.setText(tr("section_last_events"));
        eventsSectionTitle.setTextSize(sp(18));
        eventsSectionTitle.setTextColor(FrigateTheme.onSurface(theme));
        eventsSectionTitle.setTypeface(FrigateTheme.typeface(theme, 600));
        eventsSectionTitle.setIncludeFontPadding(false);
        eventsSectionTitle.setPadding(0, 0, 0, s(4));
        contentCol.addView(eventsSectionTitle);

        eventsScroll = new HorizontalScrollView(context);
        eventsScroll.setHorizontalScrollBarEnabled(false);
        eventsScroll.setPadding(0, 0, 0, s(20));

        recentEventsContainer = new LinearLayout(context);
        recentEventsContainer.setOrientation(LinearLayout.HORIZONTAL);
        eventsScroll.addView(recentEventsContainer);
        contentCol.addView(eventsScroll);
        updateLatestEventsSectionVisibility();

        // --- SECTION 2: Cameras ---
        camerasSectionTitle = new TextView(context);
        camerasSectionTitle.setText(tr("section_cameras"));
        camerasSectionTitle.setTextSize(sp(18));
        camerasSectionTitle.setTextColor(FrigateTheme.onSurface(theme));
        camerasSectionTitle.setTypeface(FrigateTheme.typeface(theme, 600));
        camerasSectionTitle.setIncludeFontPadding(false);
        camerasSectionTitle.setPadding(0, 0, 0, s(4));
        contentCol.addView(camerasSectionTitle);

        camerasGridContainer = new LinearLayout(context);
        camerasGridContainer.setOrientation(LinearLayout.VERTICAL);
        contentCol.addView(camerasGridContainer);

        View.OnLayoutChangeListener gridFitListener =
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (top != oldTop || bottom != oldBottom || right != oldRight || left != oldLeft) {
                        adjustCameraGridHeightIfNeeded();
                    }
                };
        homeScrollView.addOnLayoutChangeListener(gridFitListener);
        camerasGridContainer.addOnLayoutChangeListener(gridFitListener);

        homeScrollView.addView(contentCol, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        mainPane.addView(homeScrollView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        // Pre-populate synchronously from shared in-memory cache so the very first frame after a Compass swipe
        // already displays cameras, snapshots, and recent events without a blank reload flash.
        boolean preRenderedEvents = false;
        boolean preRenderedCameras = false;
        if (sharedCache != null) {
            if (sharedCache.copyCamerasTo(discoveredCameras)) {
                camerasLoadedOnce = true;
                preRenderedCameras = true;
            }
            if (shouldShowLatestEvents() && sharedCache.copyRecentEventsTo(latestEventsSeverity(), loadedEvents)) {
                preRenderedEvents = true;
            }
        }
        if (preRenderedEvents) {
            renderRecentEvents();
        }
        if (preRenderedCameras || shouldShowBirdseyeGridCard()) {
            renderCamerasGrid(viewContext == null);
        }

        // Initial Data Loading (in hosted view mode, deferred until onViewShow so hidden Compass arms stay idle)
        if (viewContext == null) {
            initialDataLoaded = true;
            loadCameras();
            loadEvents(preRenderedEvents);
            startExplorerWsClient();
            mainHandler.postDelayed(snapshotRefreshTask, ADAPTIVE_TICK_MS);
            mainHandler.postDelayed(eventsRefreshTask, 15000);
        }

        return mainPane;
    }

    public void onDestroy() {
        isDestroyed = true;
        mainHandler.removeCallbacks(snapshotRefreshTask);
        mainHandler.removeCallbacks(eventsRefreshTask);
        mainHandler.removeCallbacks(stopRefreshSpinnerRunnable);
        stopRefreshSpinnerNow();
        if (explorerWsListener != null) {
            FrigateEventsWsClient.releaseShared(explorerWsListener);
            explorerWsListener = null;
        }
        explorerWsClient = null;
        activeMotionCameras.clear();
        activeEventsById.clear();
        activeReviewSeverityById.clear();
        activeReviewCamById.clear();
        lastSnapshotRequestMs.clear();
        cameraPreviewMap.clear();
        cameraHighlightMap.clear();
        cameraBadgeMap.clear();
        recentPreviewController.release();
        recentHighlightMap.clear();
        recentSeverityMap.clear();
        recentEventCameraViews.clear();
        if (eventsBrowser != null) {
            eventsBrowser.onDestroy();
        }
    }

    public boolean isDestroyed() {
        return isDestroyed;
    }

    private void showHomeView() {
        isEventsBrowserActive = false;
        if (eventsBrowser != null) {
            eventsBrowser.detachPreview();
        }
        if (eventsBrowserRoot != null) {
            eventsBrowserRoot.setVisibility(View.GONE);
        }
        if (homeScrollView != null) {
            homeScrollView.setVisibility(View.VISIBLE);
        }
        updateHeaderTabSelection();
        loadEvents(true);
        refreshAllCameraSnapshots();
        pollOngoingEvents();
    }

    private void openEventsBrowser() {
        openEventsBrowser(null);
    }

    private void openEventsBrowser(String initialCameraFilter) {
        recentPreviewController.detach();
        isEventsBrowserActive = true;
        if (statusTextView != null) {
            statusTextView.setVisibility(View.GONE);
        }
        if (homeScrollView != null) {
            homeScrollView.setVisibility(View.GONE);
        }
        if (eventsBrowser == null) {
            eventsBrowser = new FrigateEventsBrowserView(
                    context, theme, apiClient, config, imageLoader, eventClickListener);
            if (viewContext != null) {
                eventsBrowser.setViewContext(viewContext);
            }
            eventsBrowserRoot = eventsBrowser.buildView();
            eventsBrowser.setCameras(discoveredCameras);
            mainPane.addView(eventsBrowserRoot, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));
        } else {
            eventsBrowserRoot.setVisibility(View.VISIBLE);
        }
        if (initialCameraFilter != null) {
            eventsBrowser.setCameraFilterAndRefresh(initialCameraFilter);
        } else {
            eventsBrowser.refresh();
        }
        updateHeaderTabSelection();
    }

    public void onThemeChanged(KsTheme newTheme) {
        if (newTheme == null || isDestroyed) return;
        this.theme = newTheme;
        if (eventsBrowser != null) {
            eventsBrowser.onThemeChanged(newTheme);
        }
        applyTheme();
    }

    private void applyTheme() {
        if (mainPane != null) {
            mainPane.setBackgroundColor(viewContext != null ? FrigateTheme.groundColor(theme) : FrigateTheme.surface(theme));
        }
        if (headerTitleView != null) {
            headerTitleView.setTextColor(FrigateTheme.onSurface(theme));
            headerTitleView.setTypeface(FrigateTheme.typeface(theme, 700));
        }
        if (statusDotView != null) {
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(FrigateTheme.success(theme));
            statusDotView.setBackground(dotBg);
        }
        if (statusSubtitleView != null) {
            statusSubtitleView.setTextColor(FrigateTheme.success(theme));
            statusSubtitleView.setTypeface(FrigateTheme.typeface(theme, 500));
        }
        if (refreshBtn != null) {
            FrigateUiUtils.applyCloseButtonFeedback(
                    refreshBtn,
                    FrigateTheme.surfaceContainerHigh(theme),
                    FrigateTheme.surfaceContainerHighest(theme),
                    FrigateTheme.outlineVariant(theme),
                    FrigateTheme.outline(theme),
                    s(FrigateTheme.radiusControl(theme)),
                    s(1)
            );
        }
        if (refreshIconView != null) {
            refreshIconView.setImageDrawable(
                    MaterialIcons.getDrawable(MaterialIcons.REFRESH, FrigateTheme.onSurfaceVariant(theme), s(20), theme));
        }
        if (closeBtn != null) {
            int errColor = FrigateTheme.error(theme);
            int errBgNormal = Color.argb(35, Color.red(errColor), Color.green(errColor), Color.blue(errColor));
            int errBgPressed = Color.argb(85, Color.red(errColor), Color.green(errColor), Color.blue(errColor));
            int errStrokeNormal = Color.argb(95, Color.red(errColor), Color.green(errColor), Color.blue(errColor));
            FrigateUiUtils.applyCloseButtonFeedback(
                    closeBtn,
                    errBgNormal,
                    errBgPressed,
                    errStrokeNormal,
                    errColor,
                    s(FrigateTheme.radiusControl(theme)),
                    s(1)
            );
        }
        if (closeIcon != null) {
            closeIcon.setImageDrawable(
                    MaterialIcons.getDrawable(MaterialIcons.CLOSE, FrigateTheme.error(theme), s(20), theme));
        }
        if (statusTextView != null) {
            statusTextView.setTextColor(FrigateTheme.onSurfaceVariant(theme));
            statusTextView.setTypeface(FrigateTheme.typeface(theme, 400));
        }
        if (eventsSectionTitle != null) {
            eventsSectionTitle.setTextColor(FrigateTheme.onSurface(theme));
            eventsSectionTitle.setTypeface(FrigateTheme.typeface(theme, 600));
        }
        if (camerasSectionTitle != null) {
            camerasSectionTitle.setTextColor(FrigateTheme.onSurface(theme));
            camerasSectionTitle.setTypeface(FrigateTheme.typeface(theme, 600));
        }
        updateHeaderTabSelection();
        renderRecentEvents();
        renderCamerasGrid();
    }

    private static class HeaderTabViews {
        final ImageView iv;
        final TextView tv;
        final GradientDrawable bg;
        final String iconName;

        HeaderTabViews(ImageView iv, TextView tv, GradientDrawable bg, String iconName) {
            this.iv = iv;
            this.tv = tv;
            this.bg = bg;
            this.iconName = iconName;
        }
    }

    private void updateHeaderTabSelection() {
        styleHeaderTab(homeTabBtn, !isEventsBrowserActive);
        styleHeaderTab(eventsTabBtn, isEventsBrowserActive);
        styleHeaderTab(birdseyeTabBtn, false);
        syncHostHeader();
    }

    private boolean isBirdseyeEnabled() {
        return birdseyeInfo != null && birdseyeInfo.isEnabled();
    }

    private boolean shouldShowBirdseyeGridCard() {
        return isBirdseyeEnabled() && config != null && config.isShowBirdseyeInGrid();
    }

    private void updateBirdseyeHeaderVisibility() {
        if (birdseyeTabBtn != null) {
            birdseyeTabBtn.setVisibility(isBirdseyeEnabled() ? View.VISIBLE : View.GONE);
        }
        syncHostHeader();
    }

    private void styleHeaderTab(LinearLayout tab, boolean active) {
        if (tab == null) return;
        Object tag = tab.getTag();
        if (!(tag instanceof HeaderTabViews)) return;
        HeaderTabViews views = (HeaderTabViews) tag;
        int textColor;
        if (active) {
            views.bg.setColor(FrigateTheme.primary(theme));
            views.bg.setStroke(0, 0);
            textColor = FrigateTheme.onPrimary(theme);
            views.tv.setTypeface(FrigateTheme.typeface(theme, 600));
        } else {
            views.bg.setColor(FrigateTheme.surfaceContainerHigh(theme));
            views.bg.setStroke(s(1), FrigateTheme.outlineVariant(theme));
            textColor = FrigateTheme.onSurfaceVariant(theme);
            views.tv.setTypeface(FrigateTheme.typeface(theme, 500));
        }
        tab.setBackground(views.bg);
        views.iv.setImageDrawable(MaterialIcons.getDrawable(views.iconName, textColor, s(16), theme));
        views.tv.setTextColor(textColor);
    }

    private View buildHeaderBar() {
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, s(14));

        // 1. Compact Frigate badge icon + Title (keeps original RED badge)
        FrameLayout logoView = new FrameLayout(context);
        GradientDrawable logoBg = new GradientDrawable();
        logoBg.setColor(Color.parseColor("#E53935"));
        logoBg.setCornerRadius(s(10));
        logoView.setBackground(logoBg);
        int logoSize = s(40);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(logoSize, logoSize);
        logoLp.rightMargin = s(12);
        logoView.setLayoutParams(logoLp);
        int logoIconSize = s(26);
        ImageView logoIcon = MaterialIcons.createIconView(context, MaterialIcons.CAMERA, Color.WHITE, logoIconSize, theme);
        FrameLayout.LayoutParams liLp = new FrameLayout.LayoutParams(logoIconSize, logoIconSize);
        liLp.gravity = Gravity.CENTER;
        logoView.addView(logoIcon, liLp);
        header.addView(logoView);

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = new TextView(context);
        this.headerTitleView = titleView;
        titleView.setText(tr("app_name"));
        titleView.setTextSize(sp(18));
        titleView.setTextColor(FrigateTheme.onSurface(theme));
        titleView.setTypeface(FrigateTheme.typeface(theme, 700));
        titleView.setMaxLines(1);
        titleView.setIncludeFontPadding(false);
        titleCol.addView(titleView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Perfectly aligned "Connected" status row
        LinearLayout statusRow = new LinearLayout(context);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);

        int succColor = FrigateTheme.success(theme);
        View dot = new View(context);
        this.statusDotView = dot;
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(succColor);
        dot.setBackground(dotBg);
        int dotSize = s(7);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotLp.gravity = Gravity.CENTER_VERTICAL;
        dotLp.rightMargin = s(6);
        statusRow.addView(dot, dotLp);

        TextView statusSubtitle = new TextView(context);
        this.statusSubtitleView = statusSubtitle;
        statusSubtitle.setText(tr("common_connected"));
        statusSubtitle.setTextSize(sp(11));
        statusSubtitle.setTextColor(succColor);
        statusSubtitle.setTypeface(FrigateTheme.typeface(theme, 500));
        statusSubtitle.setSingleLine(true);
        statusSubtitle.setIncludeFontPadding(false);
        statusSubtitle.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.gravity = Gravity.CENTER_VERTICAL;
        statusRow.addView(statusSubtitle, subLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = s(3);
        titleCol.addView(statusRow, rowLp);

        header.addView(titleCol, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 2. Top navigation tabs
        homeTabBtn = buildHeaderTab(tr("tab_home"), MaterialIcons.HOME, !isEventsBrowserActive, v -> showHomeView());
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        homeLp.leftMargin = s(18);
        header.addView(homeTabBtn, homeLp);

        eventsTabBtn = buildHeaderTab(tr("tab_events"), MaterialIcons.CALENDAR, isEventsBrowserActive, v -> openEventsBrowser());
        LinearLayout.LayoutParams eventsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        eventsLp.leftMargin = s(8);
        header.addView(eventsTabBtn, eventsLp);

        birdseyeTabBtn = buildHeaderTab(tr("tab_birdseye"), MaterialIcons.BIRDSEYE, false,
                v -> openLivePlayer(BirdseyeInfo.CAMERA_NAME));
        LinearLayout.LayoutParams birdseyeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        birdseyeLp.leftMargin = s(8);
        birdseyeTabBtn.setVisibility(isBirdseyeEnabled() ? View.VISIBLE : View.GONE);
        header.addView(birdseyeTabBtn, birdseyeLp);
        updateHeaderTabSelection();

        // Flexible spacer
        View spacer = new View(context);
        header.addView(spacer, new LinearLayout.LayoutParams(0, s(1), 1.0f));

        // 3. Refresh icon button on the right, next to Close button
        int actionBtnSize = s(36);
        FrameLayout refreshBtn = new FrameLayout(context);
        this.refreshBtn = refreshBtn;
        FrigateUiUtils.applyCloseButtonFeedback(
                refreshBtn,
                FrigateTheme.surfaceContainerHigh(theme),
                FrigateTheme.surfaceContainerHighest(theme),
                FrigateTheme.outlineVariant(theme),
                FrigateTheme.outline(theme),
                s(FrigateTheme.radiusControl(theme)),
                s(1)
        );
        LinearLayout.LayoutParams refLp = new LinearLayout.LayoutParams(actionBtnSize, actionBtnSize);
        refLp.rightMargin = s(10);
        refreshBtn.setLayoutParams(refLp);

        int refIconSize = s(20);
        refreshIconView = MaterialIcons.createIconView(
                context, MaterialIcons.REFRESH, FrigateTheme.onSurfaceVariant(theme), refIconSize, theme);
        FrameLayout.LayoutParams rflp = new FrameLayout.LayoutParams(refIconSize, refIconSize);
        rflp.gravity = Gravity.CENTER;
        refreshBtn.addView(refreshIconView, rflp);
        refreshBtn.setOnClickListener(v -> {
            loadCameras(true);
            if (isEventsBrowserActive && eventsBrowser != null) {
                eventsBrowser.refresh();
            } else {
                refreshAllCameraSnapshots();
                loadEvents(false);
                pollOngoingEvents();
            }
        });
        header.addView(refreshBtn);

        // 5. Close button at top-right
        int errColor = FrigateTheme.error(theme);
        int errBgNormal = Color.argb(35, Color.red(errColor), Color.green(errColor), Color.blue(errColor));
        int errBgPressed = Color.argb(85, Color.red(errColor), Color.green(errColor), Color.blue(errColor));
        int errStrokeNormal = Color.argb(95, Color.red(errColor), Color.green(errColor), Color.blue(errColor));

        FrameLayout closeBtn = new FrameLayout(context);
        this.closeBtn = closeBtn;
        FrigateUiUtils.applyCloseButtonFeedback(
                closeBtn,
                errBgNormal,
                errBgPressed,
                errStrokeNormal,
                errColor,
                s(FrigateTheme.radiusControl(theme)),
                s(1)
        );
        closeBtn.setLayoutParams(new LinearLayout.LayoutParams(actionBtnSize, actionBtnSize));

        int closeIconSize = s(20);
        ImageView closeIcon = MaterialIcons.createIconView(
                context, MaterialIcons.CLOSE, errColor, closeIconSize, theme);
        this.closeIcon = closeIcon;
        FrameLayout.LayoutParams cllp = new FrameLayout.LayoutParams(closeIconSize, closeIconSize);
        cllp.gravity = Gravity.CENTER;
        closeBtn.addView(closeIcon, cllp);
        closeBtn.setOnClickListener(v -> {
            FrigateUiUtils.markButtonClosing(v);
            if (onClose != null) onClose.run();
        });
        header.addView(closeBtn);

        return header;
    }

    private LinearLayout buildHeaderTab(String label, String iconName, boolean active, View.OnClickListener onClick) {
        LinearLayout tab = new LinearLayout(context);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        tab.setPadding(s(13), s(8), s(13), s(8));
        tab.setOnClickListener(onClick);

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(s(FrigateTheme.radiusControl(theme)));
        int textColor = active ? FrigateTheme.onPrimary(theme) : FrigateTheme.onSurfaceVariant(theme);
        if (active) {
            bg.setColor(FrigateTheme.primary(theme));
        } else {
            bg.setColor(FrigateTheme.surfaceContainerHigh(theme));
            bg.setStroke(s(1), FrigateTheme.outlineVariant(theme));
        }
        tab.setBackground(bg);

        ImageView iv = MaterialIcons.createIconView(context, iconName, textColor, s(16), theme);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(s(16), s(16));
        ivLp.gravity = Gravity.CENTER_VERTICAL;
        ivLp.rightMargin = s(7);
        tab.addView(iv, ivLp);

        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextSize(sp(13));
        tv.setTextColor(textColor);
        tv.setTypeface(FrigateTheme.typeface(theme, active ? 600 : 500));
        tv.setSingleLine(true);
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tvLp.gravity = Gravity.CENTER_VERTICAL;
        tab.addView(tv, tvLp);

        tab.setTag(new HeaderTabViews(iv, tv, bg, iconName));
        return tab;
    }

    private void loadCameras() {
        loadCameras(false);
    }

    private void loadCameras(boolean forceRefreshConfig) {
        if (forceRefreshConfig) {
            apiClient.invalidateConfigCache();
        }
        apiClient.fetchCameras(new FrigateApiClient.Callback<List<FrigateCamera>>() {
            @Override
            public void onSuccess(List<FrigateCamera> cameras) {
                mainHandler.post(() -> {
                    if (isDestroyed) return;
                    camerasLoadedOnce = true;
                    boolean changed = haveCamerasChanged(discoveredCameras, cameras);
                    discoveredCameras.clear();
                    if (cameras != null) {
                        discoveredCameras.addAll(cameras);
                    }
                    if (sharedCache != null) {
                        sharedCache.setCameras(discoveredCameras);
                    }
                    boolean gridAlreadyRendered = !cameraPreviewMap.isEmpty()
                            || (birdseyeCardRendered && shouldShowBirdseyeGridCard());
                    if (changed || !gridAlreadyRendered) {
                        renderCamerasGrid(true);
                    } else if (camerasSectionTitle != null) {
                        camerasSectionTitle.setText(tr("section_cameras_count", discoveredCameras.size()));
                    }
                    refreshRecentEventCameraLabels();
                    if (eventsBrowser != null) {
                        eventsBrowser.setCameras(discoveredCameras);
                    }
                });
            }

            @Override
            public void onError(Exception error) {
                // Silently continue
            }
        });
        apiClient.fetchBirdseyeInfo(false, new FrigateApiClient.Callback<BirdseyeInfo>() {
            @Override
            public void onSuccess(BirdseyeInfo info) {
                mainHandler.post(() -> {
                    if (isDestroyed) return;
                    BirdseyeInfo next = (info != null) ? info : BirdseyeInfo.DISABLED;
                    boolean changed = !next.equals(birdseyeInfo);
                    birdseyeInfo = next;
                    updateBirdseyeHeaderVisibility();
                    if (changed && (shouldShowBirdseyeGridCard() || birdseyeCardRendered)) {
                        renderCamerasGrid();
                    }
                });
            }

            @Override
            public void onError(Exception error) {
                // Keep cached Birdseye info on transient errors
            }
        });
    }

    private static final long REFRESH_SPIN_DURATION_MS = 600L;

    private final Runnable stopRefreshSpinnerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!eventsRefreshInFlight) {
                stopRefreshSpinnerNow();
            }
        }
    };

    private void startRefreshSpinner() {
        if (refreshIconView == null || isDestroyed) return;
        mainHandler.removeCallbacks(stopRefreshSpinnerRunnable);
        if (refreshSpinAnimator == null) {
            refreshSpinAnimator = ObjectAnimator.ofFloat(refreshIconView, "rotation", 0f, 360f);
            refreshSpinAnimator.setDuration(REFRESH_SPIN_DURATION_MS);
            refreshSpinAnimator.setRepeatCount(ObjectAnimator.INFINITE);
            refreshSpinAnimator.setInterpolator(new LinearInterpolator());
        }
        if (!refreshSpinAnimator.isStarted()) {
            refreshSpinStartedAtMs = android.os.SystemClock.elapsedRealtime();
            refreshSpinAnimator.start();
        }
    }

    private void stopRefreshSpinner() {
        if (isDestroyed) {
            stopRefreshSpinnerNow();
            return;
        }
        long elapsed = android.os.SystemClock.elapsedRealtime() - refreshSpinStartedAtMs;
        long remaining = (elapsed < REFRESH_SPIN_DURATION_MS)
                ? (REFRESH_SPIN_DURATION_MS - elapsed)
                : (REFRESH_SPIN_DURATION_MS - (elapsed % REFRESH_SPIN_DURATION_MS));
        mainHandler.removeCallbacks(stopRefreshSpinnerRunnable);
        mainHandler.postDelayed(stopRefreshSpinnerRunnable, Math.max(0L, remaining));
    }

    private void stopRefreshSpinnerNow() {
        if (refreshSpinAnimator != null) {
            refreshSpinAnimator.cancel();
        }
        if (refreshIconView != null) {
            refreshIconView.setRotation(0f);
        }
    }

    private String latestEventsSeverity() {
        return config == null ? "all" : config.getLatestEventsSeverity();
    }

    public void onLatestEventsSettingsChanged() {
        mainHandler.post(() -> {
            if (isDestroyed) return;
            updateLatestEventsSectionVisibility();
            if (shouldShowLatestEvents()) {
                // Drop cards from the previous filter so a failed reload cannot leave them up
                loadedEvents.clear();
                renderRecentEvents();
                loadEvents(false);
            }
            if (homeScrollView != null) {
                homeScrollView.requestLayout();
            }
        });
    }

    public void onBirdseyeGridSettingChanged() {
        mainHandler.post(() -> {
            if (isDestroyed) return;
            updateBirdseyeHeaderVisibility();
            renderCamerasGrid();
            if (homeScrollView != null) {
                homeScrollView.requestLayout();
            }
        });
    }

    public void onIncludedCamerasSettingChanged() {
        mainHandler.post(() -> {
            if (isDestroyed) return;
            activeMotionCameras.clear();
            activeEventsById.clear();
            activeReviewSeverityById.clear();
            activeReviewCamById.clear();
            lastSnapshotRequestMs.clear();
            loadCameras(false);
            if (shouldShowLatestEvents()) {
                loadedEvents.clear();
                renderRecentEvents();
                loadEvents(false);
            }
            if (eventsBrowser != null) {
                eventsBrowser.refresh();
            }
        });
    }

    private boolean shouldShowLatestEvents() {
        return config == null || config.isShowLatestEvents();
    }

    private void updateLatestEventsSectionVisibility() {
        boolean visible = shouldShowLatestEvents();
        int vis = visible ? View.VISIBLE : View.GONE;
        if (eventsSectionTitle != null) {
            eventsSectionTitle.setVisibility(vis);
        }
        if (eventsScroll != null) {
            eventsScroll.setVisibility(vis);
        }
        if (!visible) {
            recentPreviewController.detach();
            recentHighlightMap.clear();
            recentSeverityMap.clear();
            recentEventCameraViews.clear();
            selectedRecentEventId = null;
            loadedEvents.clear();
            if (recentEventsContainer != null) {
                recentEventsContainer.removeAllViews();
            }
        }
    }

    private void loadEvents(final boolean silent) {
        if (isDestroyed) return;
        updateLatestEventsSectionVisibility();
        if (!shouldShowLatestEvents()) {
            eventsRefreshInFlight = false;
            stopRefreshSpinner();
            if (statusTextView != null) {
                statusTextView.setVisibility(View.GONE);
            }
            return;
        }
        if (eventsRefreshInFlight) return;
        eventsRefreshInFlight = true;
        startRefreshSpinner();

        if (!silent && loadedEvents.isEmpty()) {
            statusTextView.setVisibility(View.VISIBLE);
            statusTextView.setText(tr("explorer_loading_events"));
        }

        final String severity = latestEventsSeverity();
        apiClient.fetchRecentEventsEnriched(30, severity, new FrigateApiClient.Callback<List<FrigateEvent>>() {
            @Override
            public void onSuccess(List<FrigateEvent> events) {
                mainHandler.post(() -> {
                    eventsRefreshInFlight = false;
                    stopRefreshSpinner();
                    if (isDestroyed) return;
                    // The setting changed while this request was in flight
                    if (!severity.equals(latestEventsSeverity())) {
                        loadEvents(silent);
                        return;
                    }
                    statusTextView.setVisibility(View.GONE);
                    if (sharedCache != null) {
                        sharedCache.setRecentEvents(severity, events);
                    }
                    if (haveEventsChanged(loadedEvents, events)) {
                        loadedEvents.clear();
                        if (events != null) {
                            loadedEvents.addAll(events);
                        }
                        renderRecentEvents();
                    }
                });
            }

            @Override
            public void onError(Exception error) {
                mainHandler.post(() -> {
                    eventsRefreshInFlight = false;
                    stopRefreshSpinner();
                    if (isDestroyed) return;
                    if (!severity.equals(latestEventsSeverity())) {
                        loadEvents(silent);
                        return;
                    }
                    if (!silent && loadedEvents.isEmpty()) {
                        statusTextView.setVisibility(View.VISIBLE);
                        statusTextView.setText(tr("explorer_error_loading", error.getMessage()));
                    }
                });
            }
        });
    }

    private boolean haveEventsChanged(List<FrigateEvent> current, List<FrigateEvent> next) {
        if (next == null) return !current.isEmpty();
        if (current.isEmpty()) return true;
        if (current.size() != next.size()) return true;
        for (int i = 0; i < current.size(); i++) {
            FrigateEvent a = current.get(i);
            FrigateEvent b = next.get(i);
            if (!String.valueOf(a.getId()).equals(String.valueOf(b.getId()))
                    || Math.abs(a.getEndTime() - b.getEndTime()) > 0.01
                    || a.hasClip() != b.hasClip()
                    || a.hasSnapshot() != b.hasSnapshot()
                    || !String.valueOf(a.getSeverity()).equals(String.valueOf(b.getSeverity()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Renders the top horizontal scroll row of recent events cards (matching Frigate Web UI).
     */
    private void renderRecentEvents() {
        recentPreviewController.detach();
        recentHighlightMap.clear();
        recentSeverityMap.clear();
        recentEventCameraViews.clear();
        selectedRecentEventId = null;
        recentEventsContainer.removeAllViews();
        eventsSectionTitle.setText(tr("section_last_events_count", loadedEvents.size()));

        if (loadedEvents.isEmpty()) {
            TextView emptyText = new TextView(context);
            emptyText.setText(tr("explorer_no_events_filter"));
            emptyText.setTextSize(sp(14));
            emptyText.setTextColor(FrigateTheme.onSurfaceVariant(theme));
            emptyText.setTypeface(FrigateTheme.typeface(theme, 400));
            emptyText.setPadding(0, s(16), 0, s(16));
            recentEventsContainer.addView(emptyText);
            return;
        }

        for (FrigateEvent event : loadedEvents) {
            recentEventsContainer.addView(buildRecentEventCard(event));
        }
    }

    private View buildRecentEventCard(FrigateEvent event) {
        FrameLayout card = new FrameLayout(context);
        int cardWidth = s(RECENT_EVENT_CARD_WIDTH_DP);
        int cardHeight = s(RECENT_EVENT_CARD_HEIGHT_DP);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(cardWidth, cardHeight);
        cardLp.rightMargin = s(12);
        card.setLayoutParams(cardLp);

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(FrigateTheme.surfaceContainer(theme));
        cardBg.setCornerRadius(s(FrigateTheme.radiusControl(theme)));
        cardBg.setStroke(s(1), FrigateTheme.outlineVariant(theme));
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        // 1. Thumbnail image filling card
        ImageView thumbView = new ImageView(context);
        thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(thumbView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        imageLoader.load(event.getEffectiveThumbnailUrl(apiClient.getThumbnailUrl(event.getId())), thumbView);

        // 2. Top-left Detection Badge matching Events page dimensions
        int m = s(7);
        LinearLayout badge = new LinearLayout(context);
        badge.setOrientation(LinearLayout.HORIZONTAL);
        badge.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(Color.argb(215, 15, 23, 42));
        bBg.setCornerRadius(s(8));
        badge.setBackground(bBg);
        badge.setPadding(s(7), s(3), s(7), s(3));

        FrigateUiUtils.populateEventObjectsBadge(badge, context, config, theme, event, s(13), s(4), sp(11));

        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bLp.gravity = Gravity.TOP | Gravity.LEFT;
        bLp.setMargins(m, m, 0, 0);
        card.addView(badge, bLp);

        // 2b. Top-right Severity + Duration Pill (exact same as Events page)
        String severity = (event.getSeverity() != null && !event.getSeverity().isEmpty())
                ? event.getSeverity()
                : "detection";
        boolean isAlert = "alert".equalsIgnoreCase(severity);
        TextView typeBadge = new TextView(context);
        String typeText = tr(isAlert ? "browser_badge_alert" : "browser_badge_detection");
        String dur = event.getFormattedDuration(context, config);
        if (dur != null && !dur.isEmpty()) {
            typeText += " · " + dur;
        }
        if (!event.hasClip()) {
            typeText += " · " + tr("browser_badge_no_video");
        }
        typeBadge.setText(typeText);
        typeBadge.setTextSize(sp(10));
        typeBadge.setTextColor(Color.WHITE);
        typeBadge.setTypeface(FrigateTheme.typeface(theme, 600));
        typeBadge.setIncludeFontPadding(false);
        typeBadge.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable tbBg = new GradientDrawable();
        tbBg.setColor(isAlert ? Color.argb(225, 225, 29, 72) : Color.argb(215, 217, 119, 6));
        tbBg.setCornerRadius(s(8));
        typeBadge.setBackground(tbBg);
        typeBadge.setPadding(s(6), s(3), s(6), s(3));
        FrameLayout.LayoutParams tbLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tbLp.gravity = Gravity.TOP | Gravity.RIGHT;
        tbLp.setMargins(0, m, m, 0);
        card.addView(typeBadge, tbLp);

        // 3. Bottom Gradient overlay bar with Camera & Time
        LinearLayout bottomBar = new LinearLayout(context);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(Color.argb(225, 10, 14, 22));
        barBg.setCornerRadius(s(8));
        bottomBar.setBackground(barBg);
        bottomBar.setPadding(s(8), s(4), s(8), s(4));

        TextView timeView = new TextView(context);
        timeView.setText(formatShortTime(event.getStartTime()));
        timeView.setTextSize(sp(12));
        timeView.setTextColor(Color.parseColor("#F1F5F9"));
        timeView.setSingleLine(true);
        timeView.setIncludeFontPadding(false);
        bottomBar.addView(timeView);

        TextView camView = new TextView(context);
        camView.setText(resolveCameraFriendlyName(event.getCamera()));
        camView.setTag(event.getCamera());
        recentEventCameraViews.add(camView);
        camView.setTextSize(sp(11));
        camView.setTextColor(Color.parseColor("#94A3B8"));
        camView.setSingleLine(true);
        camView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        camView.setGravity(Gravity.END);
        camView.setIncludeFontPadding(false);
        camView.setPadding(s(6), 0, 0, 0);
        bottomBar.addView(camView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));

        FrameLayout.LayoutParams bbLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        bbLp.gravity = Gravity.BOTTOM;
        bbLp.setMargins(m, 0, m, m);
        card.addView(bottomBar, bbLp);

        // 4. Highlight border overlay
        View highlightBorder = new View(context);
        highlightBorder.setVisibility(View.GONE);
        card.addView(highlightBorder, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        if (event.getId() != null) {
            recentHighlightMap.put(event.getId(), highlightBorder);
            recentSeverityMap.put(event.getId(), severity);
        }

        card.setOnClickListener(v -> {
            if (config != null && config.isPreviewClipsOnSelection()) {
                handleRecentEventClickWithPreview(event, card);
            } else {
                if (eventClickListener != null) {
                    eventClickListener.onEventClick(event);
                }
            }
        });

        return card;
    }

    private void handleRecentEventClickWithPreview(FrigateEvent event, FrameLayout card) {
        if (event == null) return;
        String evId = event.getId();

        if (selectedRecentEventId != null && selectedRecentEventId.equals(evId) && recentPreviewController.isAttachedTo(card)) {
            if (eventClickListener != null) {
                eventClickListener.onEventClick(event);
            }
            return;
        }

        selectedRecentEventId = evId;
        updateRecentEventHighlights();

        String clipUrl = apiClient.getEventPreviewClipUrl(event);
        String clipPath = FrigateHttpHelper.getUrlPath(clipUrl);
        PluginHost host = (config != null) ? config.getHost() : null;
        FrigateHttpHelper.logDebug(host, config, "Frigate: [RecentEvents] selected " + evId + " clip=" + clipPath);

        if (clipUrl != null && !clipUrl.isEmpty()) {
            recentPreviewController.attachTo(card, event, clipUrl);
        } else {
            recentPreviewController.detach();
        }
    }

    private void updateRecentEventHighlights() {
        for (Map.Entry<String, View> entry : recentHighlightMap.entrySet()) {
            String evId = entry.getKey();
            View overlay = entry.getValue();
            boolean isSelected = selectedRecentEventId != null && selectedRecentEventId.equals(evId);
            if (!isSelected) {
                overlay.setVisibility(View.GONE);
                continue;
            }
            boolean isAlert = "alert".equalsIgnoreCase(recentSeverityMap.get(evId));
            int accent = isAlert ? Color.parseColor("#F43F5E") : Color.parseColor("#F59E0B");
            int strokePx = s(3);
            GradientDrawable hlBg = new GradientDrawable();
            hlBg.setColor(Color.argb(38, Color.red(accent), Color.green(accent), Color.blue(accent)));
            hlBg.setCornerRadius(Math.max(0f, s(FrigateTheme.radiusControl(theme)) - (strokePx / 2f)));
            hlBg.setStroke(strokePx, accent);
            overlay.setBackground(hlBg);
            overlay.setVisibility(View.VISIBLE);
        }
    }

    private String resolveCameraFriendlyName(String rawCamera) {
        if (rawCamera == null || rawCamera.trim().isEmpty()) return "";
        for (FrigateCamera cam : discoveredCameras) {
            if (cam != null && cam.getName() != null && cam.getName().equalsIgnoreCase(rawCamera.trim())) {
                return cam.getFriendlyName();
            }
        }
        return apiClient != null
                ? apiClient.getCameraFriendlyName(rawCamera)
                : FrigateCamera.formatName(rawCamera);
    }

    private void refreshRecentEventCameraLabels() {
        for (TextView tv : recentEventCameraViews) {
            Object tag = tv.getTag();
            if (tag instanceof String) {
                tv.setText(resolveCameraFriendlyName((String) tag));
            }
        }
    }

    private boolean haveCamerasChanged(List<FrigateCamera> current, List<FrigateCamera> next) {
        if (next == null) return !current.isEmpty();
        if (current.size() != next.size()) return true;
        for (int i = 0; i < current.size(); i++) {
            FrigateCamera a = current.get(i);
            FrigateCamera b = next.get(i);
            if (!String.valueOf(a.getName()).equals(String.valueOf(b.getName()))
                    || !String.valueOf(a.getFriendlyName()).equals(String.valueOf(b.getFriendlyName()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Renders the grid of cameras with latest snapshots, sized so at least 2 rows fit without scrolling.
     */
    private void renderCamerasGrid() {
        renderCamerasGrid(true);
    }

    private void renderCamerasGrid(boolean fetchSnapshotsNow) {
        camerasGridContainer.removeAllViews();
        cameraPreviewMap.clear();
        cameraHighlightMap.clear();
        cameraBadgeMap.clear();
        boolean showBirdseyeCard = shouldShowBirdseyeGridCard();
        birdseyeCardRendered = showBirdseyeCard;
        camerasSectionTitle.setText(tr("section_cameras_count", discoveredCameras.size()));

        int totalCards = discoveredCameras.size() + (showBirdseyeCard ? 1 : 0);
        if (totalCards == 0) {
            currentCameraCardHeight = 0;
            TextView emptyText = new TextView(context);
            boolean hasFilter = config != null && !config.getIncludedCameras().isEmpty();
            emptyText.setText(camerasLoadedOnce && hasFilter
                    ? tr("explorer_no_cameras_filter")
                    : tr("explorer_searching_cameras"));
            emptyText.setTextSize(sp(14));
            emptyText.setTextColor(Color.parseColor("#64748B"));
            camerasGridContainer.addView(emptyText);
            return;
        }

        int columns = isNarrowLayout ? 1 : 2; // 1 column on narrow portrait screens, 2 on landscape/roomy screens
        int rowGap = s(12);
        int availGridHeight = getMeasuredAvailableCameraGridHeight();
        int cardHeight = computeTargetCameraCardHeight(availGridHeight);
        currentCameraCardHeight = cardHeight;
        if (availGridHeight > 0 && sharedCache != null) {
            sharedCache.setLastCameraCardHeight(cardHeight, isNarrowLayout);
        }

        LinearLayout currentRow = null;

        for (int i = 0; i < totalCards; i++) {
            if (i % columns == 0) {
                currentRow = new LinearLayout(context);
                currentRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                if (i > 0) {
                    rowLp.topMargin = rowGap;
                }
                currentRow.setLayoutParams(rowLp);
                camerasGridContainer.addView(currentRow);
            }

            View cameraCard;
            if (showBirdseyeCard && i == 0) {
                cameraCard = buildBirdseyeGridCard(cardHeight, fetchSnapshotsNow);
            } else {
                FrigateCamera camera = discoveredCameras.get(showBirdseyeCard ? (i - 1) : i);
                cameraCard = buildCameraCard(camera, cardHeight, fetchSnapshotsNow);
            }
            LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(
                    0, cardHeight, 1.0f);
            if (i % columns > 0) {
                itemLp.leftMargin = s(16);
            }
            currentRow.addView(cameraCard, itemLp);
        }

        // Pad incomplete final row with invisible spacers so single cards stay aligned in their column
        int remainder = totalCards % columns;
        if (remainder != 0 && currentRow != null) {
            int missing = columns - remainder;
            for (int m = 0; m < missing; m++) {
                View emptySlot = new View(context);
                LinearLayout.LayoutParams emptyLp = new LinearLayout.LayoutParams(
                        0, cardHeight, 1.0f);
                emptyLp.leftMargin = s(16);
                currentRow.addView(emptySlot, emptyLp);
            }
        }

        camerasGridContainer.post(this::adjustCameraGridHeightIfNeeded);
        pollOngoingEvents();
    }

    private int getMeasuredAvailableCameraGridHeight() {
        if (homeScrollView == null || camerasGridContainer == null) {
            return -1;
        }
        int scrollH = homeScrollView.getHeight();
        int gridTop = camerasGridContainer.getTop();
        if (scrollH <= 0 || gridTop < 0) {
            return -1;
        }
        return scrollH - gridTop;
    }

    private int computeTargetCameraCardHeight(int availGridHeight) {
        int columns = isNarrowLayout ? 1 : 2;
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int gridWidth = (camerasGridContainer != null && camerasGridContainer.getWidth() > 0)
                ? camerasGridContainer.getWidth()
                : (dm.widthPixels - s(32));
        int colGap = columns > 1 ? s(16) : 0;
        int colWidth = Math.max(s(220), (gridWidth - colGap) / columns);
        int ideal16x9Height = Math.round(colWidth * 9f / 16f);

        int rowGap = s(12);
        int usableGridHeight = availGridHeight;
        if (usableGridHeight <= 0) {
            if (sharedCache != null) {
                int cachedHeight = sharedCache.getLastCameraCardHeight(isNarrowLayout);
                if (cachedHeight > 0) {
                    return cachedHeight;
                }
            }
            int estChrome = s(32) + s(54) + s(38) + s(157) + s(36);
            usableGridHeight = Math.max(s(240), dm.heightPixels - estChrome);
        }
        int twoRowFitHeight = (usableGridHeight - rowGap) / 2;
        int minH = s(RECENT_EVENT_CARD_HEIGHT_DP); // Camera cards must be at least the height of recent event thumbnails
        return Math.max(minH, Math.min(ideal16x9Height, twoRowFitHeight));
    }

    private void adjustCameraGridHeightIfNeeded() {
        if (isDestroyed || isEventsBrowserActive || camerasGridContainer == null
                || (discoveredCameras.isEmpty() && !birdseyeCardRendered)) {
            return;
        }
        int availGridHeight = getMeasuredAvailableCameraGridHeight();
        if (availGridHeight <= 0) {
            return;
        }
        int targetHeight = computeTargetCameraCardHeight(availGridHeight);
        if (Math.abs(targetHeight - currentCameraCardHeight) > 2) {
            mainHandler.post(() -> {
                if (!isDestroyed && !isEventsBrowserActive) {
                    applyCameraCardHeight(targetHeight);
                }
            });
        }
    }

    private void applyCameraCardHeight(int newHeight) {
        if (camerasGridContainer == null || newHeight <= 0) {
            return;
        }
        currentCameraCardHeight = newHeight;
        if (sharedCache != null) {
            sharedCache.setLastCameraCardHeight(newHeight, isNarrowLayout);
        }
        for (int r = 0; r < camerasGridContainer.getChildCount(); r++) {
            View rowView = camerasGridContainer.getChildAt(r);
            if (!(rowView instanceof LinearLayout)) continue;
            LinearLayout row = (LinearLayout) rowView;
            for (int c = 0; c < row.getChildCount(); c++) {
                View cell = row.getChildAt(c);
                android.view.ViewGroup.LayoutParams lp = cell.getLayoutParams();
                if (lp != null && lp.height != newHeight) {
                    lp.height = newHeight;
                    cell.setLayoutParams(lp);
                }
            }
        }
        camerasGridContainer.requestLayout();
    }

    private void applyCachedSnapshotIfAvailable(String cameraName, ImageView view) {
        if (cameraName == null || view == null || apiClient == null) return;
        Bitmap cached = AsyncImageLoader.getLastKnownSnapshot(apiClient.getLatestWebpUrl(cameraName));
        if (cached != null && !cached.isRecycled()) {
            view.setImageBitmap(cached);
        }
    }

    private View buildCameraCard(FrigateCamera camera, int cardHeight, boolean fetchSnapshotsNow) {
        FrameLayout card = new FrameLayout(context);
        card.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, cardHeight));

        GradientDrawable cardBg = new GradientDrawable();
        int cardBgColor = FrigateTheme.isDark(theme)
                ? Color.parseColor("#000000")
                : FrigateTheme.surfaceContainer(theme);
        cardBg.setColor(cardBgColor); // Clean aspect-ratio backdrop adapted to dark/light theme
        cardBg.setCornerRadius(s(FrigateTheme.radiusRow(theme)));
        cardBg.setStroke(s(1), FrigateTheme.outlineVariant(theme));
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        // 1. Live Snapshot image with FIT_CENTER so nothing is cropped or shrinked!
        ImageView camPreview = new ImageView(context);
        camPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        card.addView(camPreview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        cameraPreviewMap.put(camera.getName(), camPreview);
        applyCachedSnapshotIfAvailable(camera.getName(), camPreview);
        if (fetchSnapshotsNow) {
            loadCameraWebpSnapshot(camera.getName(), camPreview, System.currentTimeMillis());
        }

        // 2. Highlight border overlay (3dp outline matching Frigate's LivePlayer.tsx)
        View highlightBorder = new View(context);
        highlightBorder.setVisibility(View.GONE);
        card.addView(highlightBorder, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        cameraHighlightMap.put(camera.getName(), highlightBorder);

        // 3. Activity pills row on Top-Left (matching fullscreen & thumbnail layouts)
        LinearLayout activityBadgeRow = new LinearLayout(context);
        activityBadgeRow.setOrientation(LinearLayout.HORIZONTAL);
        activityBadgeRow.setGravity(Gravity.CENTER_VERTICAL);
        activityBadgeRow.setVisibility(View.GONE);

        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.TOP | Gravity.LEFT;
        int margin = s(12);
        badgeLp.setMargins(margin, margin, 0, 0);
        card.addView(activityBadgeRow, badgeLp);

        cameraBadgeMap.put(camera.getName(), activityBadgeRow);

        // 3 & 4. Bottom overlay bar with Camera Name Pill (left) and Action Buttons (right)
        LinearLayout bottomRow = new LinearLayout(context);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout nameBadgeSlot = new FrameLayout(context);
        LinearLayout nameBadge = new LinearLayout(context);
        nameBadge.setOrientation(LinearLayout.HORIZONTAL);
        nameBadge.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable nbBg = new GradientDrawable();
        nbBg.setColor(Color.argb(225, 15, 23, 42));
        nbBg.setCornerRadius(s(10));
        nameBadge.setBackground(nbBg);
        nameBadge.setPadding(s(10), s(6), s(12), s(6));

        ImageView nbIcon = MaterialIcons.createIconView(context, MaterialIcons.CAMERA, Color.WHITE, s(16), theme);
        LinearLayout.LayoutParams nbIconLp = new LinearLayout.LayoutParams(s(16), s(16));
        nbIconLp.gravity = Gravity.CENTER_VERTICAL;
        nbIconLp.rightMargin = s(6);
        nameBadge.addView(nbIcon, nbIconLp);

        TextView nbText = new TextView(context);
        nbText.setText(camera.getFriendlyName());
        nbText.setTextSize(sp(13));
        nbText.setTextColor(Color.WHITE);
        nbText.setTypeface(FrigateTheme.typeface(theme, 600));
        nbText.setSingleLine(true);
        nbText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nbText.setIncludeFontPadding(false);
        nbText.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nbTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nbTextLp.gravity = Gravity.CENTER_VERTICAL;
        nameBadge.addView(nbText, nbTextLp);

        nameBadgeSlot.addView(nameBadge, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.LEFT | Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams slotLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        slotLp.rightMargin = s(8);
        bottomRow.addView(nameBadgeSlot, slotLp);

        // Action Buttons on Bottom-Right with Material Movie & Play icons
        LinearLayout actionsRow = new LinearLayout(context);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);

        // Filter events button
        LinearLayout eventsBtn = new LinearLayout(context);
        eventsBtn.setOrientation(LinearLayout.HORIZONTAL);
        eventsBtn.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable ebBg = new GradientDrawable();
        ebBg.setColor(Color.argb(225, 30, 41, 59));
        ebBg.setCornerRadius(s(10));
        eventsBtn.setBackground(ebBg);
        eventsBtn.setPadding(s(10), s(6), s(12), s(6));

        ImageView ebIcon = MaterialIcons.createIconView(context, MaterialIcons.MOVIE, Color.WHITE, s(15), theme);
        LinearLayout.LayoutParams ebIconLp = new LinearLayout.LayoutParams(s(15), s(15));
        ebIconLp.gravity = Gravity.CENTER_VERTICAL;
        ebIconLp.rightMargin = s(6);
        eventsBtn.addView(ebIcon, ebIconLp);

        TextView ebText = new TextView(context);
        ebText.setText(tr("camera_btn_events"));
        ebText.setTextSize(sp(12));
        ebText.setTextColor(Color.WHITE);
        ebText.setTypeface(FrigateTheme.typeface(theme, 600));
        ebText.setIncludeFontPadding(false);
        ebText.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ebTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ebTextLp.gravity = Gravity.CENTER_VERTICAL;
        eventsBtn.addView(ebText, ebTextLp);

        eventsBtn.setOnClickListener(v -> openEventsBrowser(camera.getName()));
        actionsRow.addView(eventsBtn);

        // Live stream button (kept in RED #E53935 per user requirement)
        LinearLayout playBtn = new LinearLayout(context);
        playBtn.setOrientation(LinearLayout.HORIZONTAL);
        playBtn.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable pbBg = new GradientDrawable();
        pbBg.setColor(Color.parseColor("#E53935"));
        pbBg.setCornerRadius(s(10));
        playBtn.setBackground(pbBg);
        playBtn.setPadding(s(11), s(6), s(13), s(6));

        ImageView pbIcon = MaterialIcons.createIconView(context, MaterialIcons.PLAY, Color.WHITE, s(16), theme);
        LinearLayout.LayoutParams pbIconLp = new LinearLayout.LayoutParams(s(16), s(16));
        pbIconLp.gravity = Gravity.CENTER_VERTICAL;
        pbIconLp.rightMargin = s(6);
        playBtn.addView(pbIcon, pbIconLp);

        TextView pbText = new TextView(context);
        pbText.setText(tr("camera_btn_live"));
        pbText.setTextSize(sp(12));
        pbText.setTextColor(Color.WHITE);
        pbText.setTypeface(FrigateTheme.typeface(theme, 600));
        pbText.setIncludeFontPadding(false);
        pbText.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pbTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbTextLp.gravity = Gravity.CENTER_VERTICAL;
        playBtn.addView(pbText, pbTextLp);

        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbLp.leftMargin = s(8);
        actionsRow.addView(playBtn, pbLp);

        playBtn.setOnClickListener(v -> openLivePlayer(camera.getName()));

        bottomRow.addView(actionsRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams brLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        brLp.gravity = Gravity.BOTTOM;
        brLp.setMargins(margin, 0, margin, margin);
        card.addView(bottomRow, brLp);

        card.setOnClickListener(v -> openLivePlayer(camera.getName()));

        return card;
    }

    private String formatBirdseyeModeLabel() {
        String modeKey = (birdseyeInfo != null) ? birdseyeInfo.getMode() : "objects";
        if ("continuous".equals(modeKey)) {
            return tr("birdseye_mode_continuous");
        } else if ("motion".equals(modeKey)) {
            return tr("birdseye_mode_motion");
        }
        return tr("birdseye_mode_objects");
    }

    private View buildBirdseyeGridCard(int cardHeight, boolean fetchSnapshotsNow) {
        FrameLayout card = new FrameLayout(context);
        card.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, cardHeight));

        boolean hasRestream = birdseyeInfo != null && birdseyeInfo.isRestream();
        boolean isDark = FrigateTheme.isDark(theme);

        GradientDrawable cardBg;
        if (hasRestream) {
            cardBg = new GradientDrawable();
            cardBg.setColor(isDark ? Color.parseColor("#000000") : FrigateTheme.surfaceContainer(theme));
        } else {
            int[] gradColors = isDark
                    ? new int[]{Color.parseColor("#0F172A"), Color.parseColor("#1E293B")}
                    : new int[]{FrigateTheme.surfaceContainerHigh(theme), FrigateTheme.surfaceContainer(theme)};
            cardBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, gradColors);
        }
        cardBg.setCornerRadius(s(FrigateTheme.radiusRow(theme)));
        cardBg.setStroke(s(1), FrigateTheme.outlineVariant(theme));
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        int margin = s(12);

        if (hasRestream) {
            // Live snapshot identical to regular camera cards (refreshed adaptively via cameraPreviewMap)
            ImageView camPreview = new ImageView(context);
            camPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
            card.addView(camPreview, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            cameraPreviewMap.put(BirdseyeInfo.CAMERA_NAME, camPreview);
            applyCachedSnapshotIfAvailable(BirdseyeInfo.CAMERA_NAME, camPreview);
            if (fetchSnapshotsNow) {
                loadCameraWebpSnapshot(BirdseyeInfo.CAMERA_NAME, camPreview, System.currentTimeMillis());
            }
        } else {
            // Clean Birdseye placeholder when restream is disabled (no /api/birdseye/latest.webp available)
            LinearLayout placeholder = new LinearLayout(context);
            placeholder.setOrientation(LinearLayout.VERTICAL);
            placeholder.setGravity(Gravity.CENTER);
            placeholder.setPadding(s(16), s(12), s(16), s(44));

            FrameLayout iconBadge = new FrameLayout(context);
            GradientDrawable ibBg = new GradientDrawable();
            int primary = FrigateTheme.primary(theme);
            ibBg.setColor(Color.argb(38, Color.red(primary), Color.green(primary), Color.blue(primary)));
            ibBg.setCornerRadius(s(14));
            ibBg.setStroke(s(1), Color.argb(95, Color.red(primary), Color.green(primary), Color.blue(primary)));
            iconBadge.setBackground(ibBg);
            int badgeBox = s(48);
            LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(badgeBox, badgeBox);
            ibLp.bottomMargin = s(10);
            iconBadge.setLayoutParams(ibLp);

            int iconSize = s(26);
            ImageView bigIcon = MaterialIcons.createIconView(context, MaterialIcons.BIRDSEYE, primary, iconSize, theme);
            FrameLayout.LayoutParams biLp = new FrameLayout.LayoutParams(iconSize, iconSize);
            biLp.gravity = Gravity.CENTER;
            iconBadge.addView(bigIcon, biLp);
            placeholder.addView(iconBadge);

            TextView phTitle = new TextView(context);
            phTitle.setText(tr("birdseye_title"));
            phTitle.setTextSize(sp(15));
            phTitle.setTextColor(FrigateTheme.onSurface(theme));
            phTitle.setTypeface(FrigateTheme.typeface(theme, 700));
            phTitle.setIncludeFontPadding(false);
            phTitle.setGravity(Gravity.CENTER);
            placeholder.addView(phTitle);

            TextView phSub = new TextView(context);
            phSub.setText(tr("birdseye_placeholder_subtitle") + " · " + formatBirdseyeModeLabel());
            phSub.setTextSize(sp(12));
            phSub.setTextColor(FrigateTheme.onSurfaceVariant(theme));
            phSub.setTypeface(FrigateTheme.typeface(theme, 500));
            phSub.setIncludeFontPadding(false);
            phSub.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = s(4);
            placeholder.addView(phSub, subLp);

            TextView phHint = new TextView(context);
            phHint.setText(tr("birdseye_placeholder_tap"));
            phHint.setTextSize(sp(11));
            int muted = FrigateTheme.onSurfaceVariant(theme);
            phHint.setTextColor(Color.argb(175, Color.red(muted), Color.green(muted), Color.blue(muted)));
            phHint.setTypeface(FrigateTheme.typeface(theme, 400));
            phHint.setIncludeFontPadding(false);
            phHint.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            hintLp.topMargin = s(6);
            placeholder.addView(phHint, hintLp);

            card.addView(placeholder, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        }

        // Bottom-Left Birdseye Name Pill
        LinearLayout nameBadge = new LinearLayout(context);
        nameBadge.setOrientation(LinearLayout.HORIZONTAL);
        nameBadge.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable nbBg = new GradientDrawable();
        nbBg.setColor(Color.argb(225, 15, 23, 42));
        nbBg.setCornerRadius(s(10));
        nameBadge.setBackground(nbBg);
        nameBadge.setPadding(s(10), s(6), s(12), s(6));

        ImageView nbIcon = MaterialIcons.createIconView(context, MaterialIcons.BIRDSEYE, Color.WHITE, s(16), theme);
        LinearLayout.LayoutParams nbIconLp = new LinearLayout.LayoutParams(s(16), s(16));
        nbIconLp.gravity = Gravity.CENTER_VERTICAL;
        nbIconLp.rightMargin = s(6);
        nameBadge.addView(nbIcon, nbIconLp);

        TextView nbText = new TextView(context);
        nbText.setText(tr("birdseye_title"));
        nbText.setTextSize(sp(13));
        nbText.setTextColor(Color.WHITE);
        nbText.setTypeface(FrigateTheme.typeface(theme, 600));
        nbText.setIncludeFontPadding(false);
        nbText.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nbTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nbTextLp.gravity = Gravity.CENTER_VERTICAL;
        nameBadge.addView(nbText, nbTextLp);

        FrameLayout.LayoutParams nbLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        nbLp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        nbLp.setMargins(margin, 0, 0, margin);
        card.addView(nameBadge, nbLp);

        // Bottom-Right Live stream button (matching regular camera cards)
        LinearLayout playBtn = new LinearLayout(context);
        playBtn.setOrientation(LinearLayout.HORIZONTAL);
        playBtn.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable pbBg = new GradientDrawable();
        pbBg.setColor(Color.parseColor("#E53935"));
        pbBg.setCornerRadius(s(10));
        playBtn.setBackground(pbBg);
        playBtn.setPadding(s(11), s(6), s(13), s(6));

        ImageView pbIcon = MaterialIcons.createIconView(context, MaterialIcons.PLAY, Color.WHITE, s(16), theme);
        LinearLayout.LayoutParams pbIconLp = new LinearLayout.LayoutParams(s(16), s(16));
        pbIconLp.gravity = Gravity.CENTER_VERTICAL;
        pbIconLp.rightMargin = s(6);
        playBtn.addView(pbIcon, pbIconLp);

        TextView pbText = new TextView(context);
        pbText.setText(tr("camera_btn_live"));
        pbText.setTextSize(sp(12));
        pbText.setTextColor(Color.WHITE);
        pbText.setTypeface(FrigateTheme.typeface(theme, 600));
        pbText.setIncludeFontPadding(false);
        pbText.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pbTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pbTextLp.gravity = Gravity.CENTER_VERTICAL;
        playBtn.addView(pbText, pbTextLp);

        playBtn.setOnClickListener(v -> openLivePlayer(BirdseyeInfo.CAMERA_NAME));

        FrameLayout.LayoutParams actLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        actLp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        actLp.setMargins(0, 0, margin, margin);
        card.addView(playBtn, actLp);

        card.setOnClickListener(v -> openLivePlayer(BirdseyeInfo.CAMERA_NAME));

        return card;
    }

    private void loadCameraWebpSnapshot(String cameraName, ImageView view, long nowWallMs) {
        if (cameraName == null || view == null || apiClient == null) return;
        int measuredH = view.getHeight();
        int height = (measuredH > 0) ? Math.max(240, Math.min(480, measuredH)) : 320;
        int reqW = Math.round(height * 16f / 9f);
        String url = apiClient.getLatestWebpUrl(cameraName) + "?height=" + height + "&t=" + nowWallMs;
        imageLoader.loadFresh(url, view, reqW, height);
        lastSnapshotRequestMs.put(cameraName, android.os.SystemClock.elapsedRealtime());
    }

    private boolean isCameraActive(String cameraName) {
        if (cameraName == null) return false;
        if (BirdseyeInfo.isBirdseyeCamera(cameraName)) {
            return !activeMotionCameras.isEmpty()
                    || !activeEventsById.isEmpty()
                    || !activeReviewCamById.isEmpty();
        }
        if (activeMotionCameras.contains(cameraName)) return true;
        for (FrigateEvent ev : activeEventsById.values()) {
            if (ev != null && cameraName.equals(ev.getCamera())) return true;
        }
        for (String cam : activeReviewCamById.values()) {
            if (cameraName.equals(cam)) return true;
        }
        return false;
    }

    private void refreshCameraSnapshotsAdaptive() {
        long nowWall = System.currentTimeMillis();
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        for (Map.Entry<String, ImageView> entry : cameraPreviewMap.entrySet()) {
            String cam = entry.getKey();
            long activeInterval = BirdseyeInfo.isBirdseyeCamera(cam)
                    ? BIRDSEYE_ACTIVE_SNAPSHOT_INTERVAL_MS
                    : ACTIVE_SNAPSHOT_INTERVAL_MS;
            long interval = isCameraActive(cam) ? activeInterval : IDLE_SNAPSHOT_INTERVAL_MS;
            Long last = lastSnapshotRequestMs.get(cam);
            if (last == null || (nowElapsed - last) >= interval) {
                loadCameraWebpSnapshot(cam, entry.getValue(), nowWall);
            }
        }
    }

    private void refreshCameraSnapshotIfDue(String cameraName) {
        if (isDestroyed || !isOverlayVisible() || isEventsBrowserActive || cameraName == null) return;
        ImageView view = cameraPreviewMap.get(cameraName);
        if (view == null) return;
        Long last = lastSnapshotRequestMs.get(cameraName);
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        if (last == null || (nowElapsed - last) >= ACTIVE_SNAPSHOT_INTERVAL_MS) {
            loadCameraWebpSnapshot(cameraName, view, System.currentTimeMillis());
        }
    }

    private void refreshAllCameraSnapshots() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ImageView> entry : cameraPreviewMap.entrySet()) {
            loadCameraWebpSnapshot(entry.getKey(), entry.getValue(), now);
        }
    }

    private void openLivePlayer(String cameraName) {
        if (eventClickListener != null) {
            FrigateEvent liveCamEvent = new FrigateEvent(
                    null, cameraName, "Live", null, 1.0,
                    0, 0, true, true, null, null);
            eventClickListener.onEventClick(liveCamEvent);
        }
    }

    private void startExplorerWsClient() {
        if (explorerWsClient != null || isDestroyed) return;
        PluginHost host = (config != null) ? config.getHost() : null;
        explorerWsListener = new FrigateEventsWsClient.Listener() {
            @Override
            public void onWsConnected() {
                if (isDestroyed) return;
                pollOngoingEvents();
            }

            @Override
            public void onWsDisconnected() {}

            @Override
            public void onFrigateEventMessage(String type, JSONObject afterObj, JSONObject beforeObj) {
                if (isDestroyed || !isOverlayVisible() || isEventsBrowserActive) return;
                handleWsEvent(type, afterObj != null ? afterObj : beforeObj);
            }

            @Override
            public void onFrigateReviewMessage(String type, JSONObject afterObj, JSONObject beforeObj) {
                if (isDestroyed || !isOverlayVisible() || isEventsBrowserActive) return;
                handleWsReview(type, afterObj != null ? afterObj : beforeObj);
            }

            @Override
            public void onFrigateMotionMessage(String camera, boolean active) {
                if (isDestroyed || camera == null || camera.isEmpty()) return;
                if (config != null && !config.isCameraAllowed(camera)) return;
                if (active) {
                    if (activeMotionCameras.add(camera)) {
                        refreshCameraSnapshotIfDue(camera);
                    }
                } else {
                    activeMotionCameras.remove(camera);
                }
            }
        };
        explorerWsClient = FrigateEventsWsClient.acquireShared(config, host, explorerWsListener);
    }

    private void handleWsEvent(String type, JSONObject obj) {
        if (obj == null) return;
        String id = obj.optString("id", "");
        String cam = obj.optString("camera", "");
        if (id.isEmpty() || cam.isEmpty()) return;
        if (config != null && !config.isCameraAllowed(cam)) return;

        boolean ended = "end".equalsIgnoreCase(type)
                || obj.optBoolean("false_positive", false)
                || (!obj.isNull("end_time") && obj.optDouble("end_time", 0) > 0);
        if (ended) {
            if (activeEventsById.remove(id) != null) {
                applyOngoingEvents(new ArrayList<>(activeEventsById.values()));
            }
            return;
        }

        String label = obj.optString("label", "");
        if (label.trim().isEmpty()) return;
        String sev = obj.optString("severity", "detection");
        double score = obj.optDouble("top_score", obj.optDouble("score", 0.0));
        double startTime = obj.optDouble("start_time", 0.0);
        FrigateEvent ev = new FrigateEvent(
                id, cam, label, null, score,
                startTime, 0.0, false, true, null, sev);
        activeEventsById.put(id, ev);
        applyOngoingEvents(new ArrayList<>(activeEventsById.values()));
        refreshCameraSnapshotIfDue(cam);
    }

    private void handleWsReview(String type, JSONObject obj) {
        if (obj == null) return;
        String revId = obj.optString("id", "");
        String cam = obj.optString("camera", "");
        if (revId.isEmpty() || cam.isEmpty()) return;
        if (config != null && !config.isCameraAllowed(cam)) return;

        boolean ended = "end".equalsIgnoreCase(type)
                || (!obj.isNull("end_time") && obj.optDouble("end_time", 0) > 0);
        if (ended) {
            activeReviewSeverityById.remove(revId);
            activeReviewCamById.remove(revId);
            applyOngoingEvents(new ArrayList<>(activeEventsById.values()));
            return;
        }

        String sev = obj.optString("severity", "detection");
        activeReviewSeverityById.put(revId, sev);
        activeReviewCamById.put(revId, cam);
        applyOngoingEvents(new ArrayList<>(activeEventsById.values()));
        refreshCameraSnapshotIfDue(cam);
    }

    private void pollOngoingEvents() {
        if (ongoingPollInFlight || isDestroyed || !isOverlayVisible() || isEventsBrowserActive) return;
        if (config != null && !config.isHighlightOngoingEvents()) {
            clearCameraHighlights();
            return;
        }
        ongoingPollInFlight = true;
        apiClient.fetchInProgressEvents(null, new FrigateApiClient.Callback<List<FrigateEvent>>() {
            @Override
            public void onSuccess(List<FrigateEvent> events) {
                mainHandler.post(() -> {
                    ongoingPollInFlight = false;
                    if (isDestroyed || !isOverlayVisible() || isEventsBrowserActive) return;
                    activeEventsById.clear();
                    if (events != null) {
                        for (FrigateEvent ev : events) {
                            if (ev == null) continue;
                            String id = ev.getId();
                            if (id == null || id.isEmpty()) {
                                id = ev.getCamera() + ":" + ev.getLabel() + ":" + ev.getStartTime();
                            }
                            activeEventsById.put(id, ev);
                        }
                    }
                    if (activeEventsById.isEmpty()) {
                        activeReviewSeverityById.clear();
                        activeReviewCamById.clear();
                    }
                    applyOngoingEvents(new ArrayList<>(activeEventsById.values()));
                });
            }

            @Override
            public void onError(Exception e) {
                mainHandler.post(() -> {
                    ongoingPollInFlight = false;
                });
            }
        });
    }

    private void applyOngoingEvents(List<FrigateEvent> ongoingEvents) {
        if (isDestroyed || cameraHighlightMap.isEmpty()) return;

        boolean enabled = config == null || config.isHighlightOngoingEvents();
        if (!enabled || ongoingEvents == null || ongoingEvents.isEmpty()) {
            clearCameraHighlights();
            return;
        }

        Map<String, List<FrigateEvent>> activeByCam = new HashMap<>();
        for (FrigateEvent ev : ongoingEvents) {
            if (ev == null || ev.getCamera() == null) continue;
            String cam = ev.getCamera();
            List<FrigateEvent> list = activeByCam.get(cam);
            if (list == null) {
                list = new ArrayList<>();
                activeByCam.put(cam, list);
            }
            list.add(ev);
        }

        for (Map.Entry<String, View> entry : cameraHighlightMap.entrySet()) {
            String camName = entry.getKey();
            View highlightView = entry.getValue();
            LinearLayout badgeRow = cameraBadgeMap.get(camName);

            List<FrigateEvent> camEvents = activeByCam.get(camName);
            if (camEvents == null || camEvents.isEmpty()) {
                if (highlightView != null && highlightView.getVisibility() != View.GONE) {
                    highlightView.setVisibility(View.GONE);
                }
                if (badgeRow != null) {
                    if (badgeRow.getVisibility() != View.GONE) badgeRow.setVisibility(View.GONE);
                    badgeRow.removeAllViews();
                }
                continue;
            }

            // Overall camera alert vs detection border
            boolean hasAlert = false;
            for (Map.Entry<String, String> revEntry : activeReviewCamById.entrySet()) {
                if (camName.equals(revEntry.getValue())
                        && "alert".equalsIgnoreCase(activeReviewSeverityById.get(revEntry.getKey()))) {
                    hasAlert = true;
                    break;
                }
            }
            if (!hasAlert) {
                for (FrigateEvent ev : camEvents) {
                    if ("alert".equalsIgnoreCase(ev.getSeverity())) {
                        hasAlert = true;
                        break;
                    }
                }
            }
            int borderAccent = hasAlert ? Color.parseColor("#F43F5E") : Color.parseColor("#F59E0B");

            if (highlightView != null) {
                int strokePx = s(3);
                GradientDrawable hlBg = new GradientDrawable();
                hlBg.setColor(Color.argb(35, Color.red(borderAccent), Color.green(borderAccent), Color.blue(borderAccent)));
                hlBg.setCornerRadius(Math.max(0f, s(FrigateTheme.radiusRow(theme)) - (strokePx / 2f)));
                hlBg.setStroke(strokePx, borderAccent);
                highlightView.setBackground(hlBg);
                highlightView.setVisibility(View.VISIBLE);
            }

            if (badgeRow != null) {
                // Group by object label, retaining highest severity per label
                Map<String, String> severityByLabel = new LinkedHashMap<>();
                for (FrigateEvent ev : camEvents) {
                    String label = ev.getLabel();
                    if (label == null || label.trim().isEmpty()) label = "motion";
                    label = label.toLowerCase(Locale.ROOT);
                    String existing = severityByLabel.get(label);
                    if (existing == null || ("alert".equalsIgnoreCase(ev.getSeverity()) && !"alert".equalsIgnoreCase(existing))) {
                        severityByLabel.put(label, ev.getSeverity());
                    }
                }

                // Sort: alert labels first, then detections
                List<Map.Entry<String, String>> sortedEntries = new ArrayList<>(severityByLabel.entrySet());
                Collections.sort(sortedEntries, (a, b) -> {
                    boolean aAlert = "alert".equalsIgnoreCase(a.getValue());
                    boolean bAlert = "alert".equalsIgnoreCase(b.getValue());
                    if (aAlert != bAlert) return aAlert ? -1 : 1;
                    return 0;
                });

                badgeRow.removeAllViews();
                int shown = 0;
                for (Map.Entry<String, String> item : sortedEntries) {
                    if (shown >= 3) break;
                    String label = item.getKey();
                    boolean isAlert = "alert".equalsIgnoreCase(item.getValue());
                    int pillAccent = isAlert ? Color.parseColor("#F43F5E") : Color.parseColor("#F59E0B");

                    FrameLayout pill = new FrameLayout(context);
                    pill.setPadding(s(8), s(6), s(8), s(6));

                    GradientDrawable pillBg = new GradientDrawable();
                    int bgTint = Color.argb(230,
                            (int) (15 * 0.65 + Color.red(pillAccent) * 0.35),
                            (int) (23 * 0.65 + Color.green(pillAccent) * 0.35),
                            (int) (42 * 0.65 + Color.blue(pillAccent) * 0.35));
                    pillBg.setColor(bgTint);
                    pillBg.setCornerRadius(s(FrigateTheme.radiusControl(theme)));
                    pillBg.setStroke(s(1.5f), pillAccent);
                    pill.setBackground(pillBg);

                    String iconName = FrigateEvent.getMaterialIconForLabel(label);
                    ImageView iconView = new ImageView(context);
                    iconView.setImageDrawable(MaterialIcons.getDrawable(iconName, pillAccent, s(18), theme));
                    iconView.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                    pill.addView(iconView, new FrameLayout.LayoutParams(s(18), s(18), Gravity.CENTER));

                    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    if (shown > 0) {
                        pLp.leftMargin = s(6);
                    }
                    badgeRow.addView(pill, pLp);
                    shown++;
                }
                badgeRow.setVisibility(View.VISIBLE);
            }
        }
    }

    private void clearCameraHighlights() {
        for (View v : cameraHighlightMap.values()) {
            if (v != null && v.getVisibility() != View.GONE) {
                v.setVisibility(View.GONE);
            }
        }
        for (LinearLayout v : cameraBadgeMap.values()) {
            if (v != null) {
                if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
                v.removeAllViews();
            }
        }
    }

    private String tr(String key, Object... args) {
        return FrigateI18n.tr(context, config, key, args);
    }

    private String formatShortTime(double epochSeconds) {
        if (epochSeconds <= 0) return "--:--";
        long epochMs = (long) (epochSeconds * 1000L);
        Calendar eventCal = Calendar.getInstance();
        eventCal.setTimeInMillis(epochMs);
        Calendar nowCal = Calendar.getInstance();

        String timeStr = FrigateDateTimeUtils.formatTimeShort(context, config, epochMs);
        if (eventCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && eventCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return timeStr;
        }

        nowCal.add(Calendar.DAY_OF_YEAR, -1);
        if (eventCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
                && eventCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)) {
            return tr("event_yesterday_time", timeStr);
        }

        return FrigateDateTimeUtils.formatShortMonthDayTime(context, config, epochMs);
    }
}
