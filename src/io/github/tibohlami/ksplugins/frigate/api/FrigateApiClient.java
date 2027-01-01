package io.github.tibohlami.ksplugins.frigate.api;

import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import me.jxl.kiosk.plugins.PluginHost;
import io.github.tibohlami.ksplugins.frigate.model.BirdseyeInfo;
import io.github.tibohlami.ksplugins.frigate.model.ConnectionTestResult;
import io.github.tibohlami.ksplugins.frigate.model.DaySummary;
import io.github.tibohlami.ksplugins.frigate.model.FrigateCamera;
import io.github.tibohlami.ksplugins.frigate.model.FrigateEvent;
import io.github.tibohlami.ksplugins.frigate.model.PreviewSegment;
import io.github.tibohlami.ksplugins.frigate.model.PtzInfo;
import io.github.tibohlami.ksplugins.frigate.model.RecordingSegment;
import io.github.tibohlami.ksplugins.frigate.model.ReviewSegment;
import io.github.tibohlami.ksplugins.frigate.model.TimelineBoxEntry;
import io.github.tibohlami.ksplugins.frigate.ui.FrigateI18n;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

/**
 * Lightweight, asynchronous REST API client for Frigate 0.18+.
 * Uses native Java HttpURLConnection and background thread executor.
 */
public class FrigateApiClient {

    public interface Callback<T> {
        void onSuccess(T result);
        void onError(Exception error);
    }

    private static final long CONFIG_CACHE_TTL_MS = 15_000L;
    private static final long SUMMARY_CACHE_TTL_MS = 300_000L;

    private final FrigateConfig config;
    private PluginHost host;
    private final ExecutorService executor;
    private final Object loginLock = new Object();
    private final Object configFetchLock = new Object();
    private final Object configMetadataLock = new Object();
    private final Object summaryCacheLock = new Object();
    private volatile boolean isShutdown = false;
    private volatile BirdseyeInfo cachedBirdseyeInfo = null;
    private volatile Map<String, String> cachedCameraFriendlyNames = Collections.emptyMap();
    private volatile boolean cameraFriendlyNamesLoaded = false;
    private final AtomicLong configCacheGeneration = new AtomicLong(0L);
    private String cachedConfigJson = null;
    private String cachedConfigUrl = null;
    private long cachedConfigAtMs = 0L;
    private long cachedConfigGen = -1L;
    private List<DaySummary> cachedEventsSummary = null;
    private String cachedEventsSummaryKey = null;
    private long cachedEventsSummaryAtMs = 0L;
    private List<DaySummary> cachedReviewSummary = null;
    private String cachedReviewSummaryKey = null;
    private long cachedReviewSummaryAtMs = 0L;

    public FrigateApiClient(FrigateConfig config) {
        this(config, null);
    }

    public FrigateApiClient(FrigateConfig config, PluginHost host) {
        this.config = config;
        this.host = host;
        this.executor = Executors.newFixedThreadPool(3);
    }

    public void setHost(PluginHost host) {
        this.host = host;
    }

    public boolean hasGlobalCameraFilter() {
        return config != null && !config.getIncludedCameras().isEmpty();
    }

    /**
     * Combines an optional caller-supplied camera CSV filter with the global {@code includedCameras}
     * setting. Returns {@code ""} for unfiltered queries, a non-empty CSV for filtered queries,
     * or {@code null} if the requested cameras have no overlap with {@code includedCameras}.
     */
    static String resolveEffectiveCameraFilter(String requestedCameraCsv, Set<String> includedCameras) {
        boolean hasGlobal = includedCameras != null && !includedCameras.isEmpty();
        List<String> requested = new ArrayList<>();
        if (requestedCameraCsv != null) {
            for (String part : requestedCameraCsv.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty() && !"all".equalsIgnoreCase(trimmed)) {
                    requested.add(trimmed);
                }
            }
        }
        if (!hasGlobal) {
            return joinRawCsv(requested);
        }
        if (requested.isEmpty()) {
            return joinRawCsv(includedCameras);
        }
        List<String> intersection = new ArrayList<>();
        for (String req : requested) {
            for (String allowed : includedCameras) {
                if (allowed != null && allowed.equalsIgnoreCase(req)) {
                    intersection.add(req);
                    break;
                }
            }
        }
        if (intersection.isEmpty()) {
            return null;
        }
        return joinRawCsv(intersection);
    }

    private static String joinRawCsv(Iterable<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String item : items) {
            if (item == null) continue;
            String trimmed = item.trim();
            if (trimmed.isEmpty()) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(trimmed);
        }
        return sb.toString();
    }

    private List<FrigateCamera> filterAllowedCameras(List<FrigateCamera> cameras) {
        if (cameras == null || cameras.isEmpty()) return Collections.emptyList();
        if (!hasGlobalCameraFilter()) return cameras;
        List<FrigateCamera> out = new ArrayList<>(cameras.size());
        for (FrigateCamera cam : cameras) {
            if (cam != null && config.isCameraAllowed(cam.getName())) {
                out.add(cam);
            }
        }
        return out;
    }

    private List<FrigateEvent> filterAllowedEvents(List<FrigateEvent> events) {
        if (events == null || events.isEmpty()) return Collections.emptyList();
        if (!hasGlobalCameraFilter()) return events;
        List<FrigateEvent> out = new ArrayList<>(events.size());
        for (FrigateEvent ev : events) {
            if (ev != null && config.isCameraAllowed(ev.getCamera())) {
                out.add(ev);
            }
        }
        return out;
    }

    private List<ReviewSegment> filterAllowedReviews(List<ReviewSegment> reviews) {
        if (reviews == null || reviews.isEmpty()) return Collections.emptyList();
        if (!hasGlobalCameraFilter()) return reviews;
        List<ReviewSegment> out = new ArrayList<>(reviews.size());
        for (ReviewSegment rev : reviews) {
            if (rev != null && config.isCameraAllowed(rev.camera)) {
                out.add(rev);
            }
        }
        return out;
    }

    private List<DaySummary> filterAllowedDaySummaries(List<DaySummary> summaries) {
        if (summaries == null || summaries.isEmpty()) return Collections.emptyList();
        if (!hasGlobalCameraFilter()) return summaries;
        List<DaySummary> out = new ArrayList<>(summaries.size());
        for (DaySummary ds : summaries) {
            if (ds != null && config.isCameraAllowed(ds.camera)) {
                out.add(ds);
            }
        }
        return out;
    }

    private static String joinEncodedCsv(String rawCsvOrSingle) throws Exception {
        if (rawCsvOrSingle == null) return "";
        String[] parts = rawCsvOrSingle.split(",");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String trimmed = part.trim();
            if (trimmed.isEmpty() || "all".equalsIgnoreCase(trimmed)) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(URLEncoder.encode(trimmed, "UTF-8"));
        }
        return sb.toString();
    }

    public void shutdown() {
        isShutdown = true;
        executor.shutdownNow();
    }

    // --- URL Builders ---

    public String getThumbnailUrl(String eventId) {
        return config.getFrigateUrl() + "/api/events/" + eventId + "/thumbnail.jpg";
    }

    public String getReviewThumbnailUrl(ReviewSegment rev) {
        if (rev == null) return null;
        if (rev.thumbPath != null && !rev.thumbPath.isEmpty()) {
            String path = rev.thumbPath.trim();
            if (path.startsWith("http://") || path.startsWith("https://")) {
                return path;
            }
            if (path.startsWith("/media/frigate/")) {
                path = path.substring("/media/frigate".length());
            } else if (path.startsWith("media/frigate/")) {
                path = path.substring("media/frigate".length());
            }
            if (!path.startsWith("/")) {
                path = "/" + path;
            }
            return config.getFrigateUrl() + path;
        }
        if (rev.detectionIds != null && !rev.detectionIds.isEmpty()) {
            return getThumbnailUrl(rev.detectionIds.get(0));
        }
        return null;
    }

    public String getSnapshotUrl(String eventId) {
        return config.getFrigateUrl() + "/api/events/" + eventId + "/snapshot.jpg";
    }

    public String getClipUrl(String eventId) {
        return config.getFrigateUrl() + "/api/events/" + eventId + "/clip.mp4";
    }

    public String getReviewPreviewUrl(String reviewId) {
        if (reviewId == null || reviewId.trim().isEmpty()) return null;
        return config.getFrigateUrl() + "/api/review/" + encodePath(reviewId.trim()) + "/preview?format=mp4";
    }

    public String getStaticPreviewUrl(String src) {
        if (src == null || src.trim().isEmpty()) return null;
        String clean = src.trim();
        if (clean.startsWith("http://") || clean.startsWith("https://")) {
            return clean;
        }
        return config.getFrigateUrl() + (clean.startsWith("/") ? clean : "/" + clean);
    }

    public String getPreviewFrameThumbnailUrl(String fileName) {
        if (fileName == null) return null;
        String clean = fileName.trim();
        if (clean.isEmpty() || !clean.startsWith("preview_")
                || clean.contains("/") || clean.contains("\\") || clean.contains("..")) {
            return null;
        }
        return config.getFrigateUrl() + "/api/preview/" + encodePath(clean) + "/thumbnail.webp";
    }

    public void fetchPreviewFrames(String camera, long afterSeconds, long beforeSeconds, Callback<List<String>> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.trim().isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String url = config.getFrigateUrl() + "/api/preview/" + encodePath(camera.trim())
                            + "/start/" + afterSeconds + "/end/" + beforeSeconds + "/frames";
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parsePreviewFrames(response));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    public void fetchPreviews(String camera, long afterSeconds, long beforeSeconds, Callback<List<PreviewSegment>> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.trim().isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String url = config.getFrigateUrl() + "/api/preview/" + encodePath(camera.trim())
                            + "/start/" + afterSeconds + "/end/" + beforeSeconds;
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parsePreviews(response));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    public void fetchPtzInfo(String camera, Callback<PtzInfo> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.trim().isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String url = config.getFrigateUrl() + "/api/" + encodePath(camera.trim()) + "/ptz/info";
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(PtzInfo.fromJson(response));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onSuccess(PtzInfo.UNSUPPORTED);
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    public void fetchTrackedObjects(Callback<List<String>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String response = getConfigJson(false);
                    if (isShutdown) return;
                    Set<String> included = (config != null) ? config.getIncludedCameras() : Collections.emptySet();
                    List<String> parsed = FrigateJsonParser.parseTrackedLabelsFromConfig(response, included);
                    java.util.Set<String> labels = new java.util.LinkedHashSet<>();
                    for (String lbl : parsed) {
                        String norm = lbl.trim().toLowerCase(Locale.ROOT);
                        if (!norm.isEmpty()) labels.add(norm);
                    }
                    callback.onSuccess(new java.util.ArrayList<>(labels));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    public String getCameraPreviewMp4Url(String camera, long startSeconds, long endSeconds) {
        if (camera == null || camera.trim().isEmpty()) return null;
        return config.getFrigateUrl() + "/api/" + encodePath(camera.trim())
                + "/start/" + startSeconds + "/end/" + endSeconds + "/preview.mp4";
    }

    public String getEventPreviewClipUrl(FrigateEvent event) {
        if (event == null) return null;
        String id = event.getId();
        if (id != null && id.startsWith("rev:")) {
            return getReviewPreviewUrl(id.substring(4));
        }
        String camera = event.getCamera();
        if (camera != null && !camera.trim().isEmpty() && event.getStartTime() > 0) {
            long start = (long) Math.floor(event.getStartTime());
            long end = (event.getEndTime() > event.getStartTime())
                    ? (long) Math.ceil(event.getEndTime())
                    : (start + 15);
            return getCameraPreviewMp4Url(camera, start, end);
        }
        if (id != null && !id.trim().isEmpty()) {
            return getClipUrl(id);
        }
        return null;
    }

    private static String encodePath(String segment) {
        if (segment == null) return "";
        try {
            return URLEncoder.encode(segment.trim(), "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return segment.trim();
        }
    }

    public String getLatestFrameUrl(String camera) {
        return config.getFrigateUrl() + "/api/" + encodePath(camera) + "/latest.jpg";
    }

    public String getLatestWebpUrl(String camera) {
        return config.getFrigateUrl() + "/api/" + encodePath(camera) + "/latest.webp";
    }

    public String getLiveMjpegUrl(String camera, int fps, int height) {
        return config.getFrigateUrl() + "/api/" + encodePath(camera) + "?fps=" + fps + "&height=" + height;
    }

    public String getEventVodHlsUrl(String eventId) {
        return config.getFrigateUrl() + "/vod/event/" + encodePath(eventId) + "/master.m3u8";
    }

    public String getVodHlsUrl(String camera, long startSeconds, long endSeconds) {
        return config.getFrigateUrl() + "/vod/" + encodePath(camera) + "/start/" + startSeconds + "/end/" + endSeconds + "/master.m3u8";
    }

    public String getTimelineClipUrl(String camera, long startSeconds, long endSeconds) {
        return config.getFrigateUrl() + "/api/" + encodePath(camera) + "/start/" + startSeconds + "/end/" + endSeconds + "/clip.mp4";
    }

    public String getRecordingSnapshotUrl(String camera, long frameTimeSeconds, int height) {
        return getRecordingSnapshotUrl(camera, (double) frameTimeSeconds, height);
    }

    public String getRecordingSnapshotUrl(String camera, double frameTimeSeconds, int height) {
        String tsStr = (frameTimeSeconds == Math.rint(frameTimeSeconds))
                ? String.valueOf((long) frameTimeSeconds)
                : String.format(Locale.US, "%.6f", frameTimeSeconds);
        String url = config.getFrigateUrl() + "/api/" + encodePath(camera) + "/recordings/" + tsStr + "/snapshot.jpg";
        if (height > 0) {
            url += "?height=" + height;
        }
        return url;
    }

    public void fetchRecordings(String camera, long afterSeconds, long beforeSeconds,
                                Callback<List<RecordingSegment>> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.trim().isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String url = config.getFrigateUrl() + "/api/"
                            + URLEncoder.encode(camera.trim(), "UTF-8").replace("+", "%20")
                            + "/recordings?after=" + afterSeconds + "&before=" + beforeSeconds;
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parseRecordings(response));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Fetches Frigate review segments (alerts / detections with objects) in [afterSeconds, beforeSeconds].
     */
    public void fetchReviewSegments(String camera, long afterSeconds, long beforeSeconds,
                                    Callback<List<ReviewSegment>> callback) {
        fetchReviewSegmentsFiltered(camera, null, null, afterSeconds, beforeSeconds, 2000, callback);
    }

    /**
     * Fetches Frigate review segments with optional camera, label, severity, and time-range filters.
     */
    public void fetchReviewSegmentsFiltered(String camera, String label, String severity,
                                            long afterSeconds, long beforeSeconds, int limit,
                                            Callback<List<ReviewSegment>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        final String effectiveCamera = resolveEffectiveCameraFilter(
                camera, config != null ? config.getIncludedCameras() : Collections.emptySet());
        if (effectiveCamera == null) {
            callback.onSuccess(Collections.emptyList());
            return;
        }
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    StringBuilder url = new StringBuilder(config.getFrigateUrl())
                            .append("/api/review?limit=").append(Math.max(1, limit));
                    String camCsv = joinEncodedCsv(effectiveCamera);
                    if (!camCsv.isEmpty()) {
                        url.append("&cameras=").append(camCsv);
                    }
                    String lblCsv = joinEncodedCsv(label);
                    if (!lblCsv.isEmpty()) {
                        url.append("&labels=").append(lblCsv);
                    }
                    if (severity != null && !severity.trim().isEmpty() && !"all".equalsIgnoreCase(severity.trim())) {
                        url.append("&severity=").append(URLEncoder.encode(severity.trim(), "UTF-8"));
                    }
                    if (afterSeconds > 0L) {
                        url.append("&after=").append(afterSeconds);
                    }
                    if (beforeSeconds > 0L) {
                        url.append("&before=").append(beforeSeconds);
                    }
                    String response = executeGet(url.toString());
                    if (isShutdown) return;
                    long fallbackEnd = (beforeSeconds > 0L) ? beforeSeconds : (System.currentTimeMillis() / 1000L);
                    callback.onSuccess(filterAllowedReviews(FrigateJsonParser.parseReviewSegments(response, fallbackEnd)));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Fetches tracked-object timeline milestones (including {@code data.box}) for an event.
     */
    public void fetchEventTimelineBoxes(String eventId, Callback<List<TimelineBoxEntry>> callback) {
        if (isShutdown || executor.isShutdown() || eventId == null || eventId.trim().isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String url = config.getFrigateUrl() + "/api/timeline?source_id="
                            + URLEncoder.encode(eventId.trim(), "UTF-8");
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parseEventTimelineBoxes(response, eventId));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    // --- API Calls ---

    /**
     * Fetches the most recent aggregated review items from Frigate 0.14+ /api/review
     * (matching Frigate's /review UI), falling back to /api/events on older servers.
     */
    public void fetchRecentEventsEnriched(int limit, String severity,
                                          Callback<List<FrigateEvent>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        // Frigate's review API takes the singular "alert"; the plugin setting value is "alerts"
        final boolean alertsOnly = "alerts".equals(severity);
        fetchReviewSegmentsFiltered(null, null, alertsOnly ? "alert" : null, 0L, 0L, limit,
                new Callback<List<ReviewSegment>>() {
            @Override
            public void onSuccess(List<ReviewSegment> reviews) {
                if (isShutdown) return;
                if (reviews != null && !reviews.isEmpty()) {
                    List<FrigateEvent> aggregated = new ArrayList<>(reviews.size());
                    for (ReviewSegment rev : reviews) {
                        if (rev.startTime <= 0.0) continue;
                        String thumbUrl = getReviewThumbnailUrl(rev);
                        aggregated.add(FrigateEvent.fromReviewSegment(
                                rev, thumbUrl, 0.0, null, rev.endTime > rev.startTime));
                    }
                    callback.onSuccess(aggregated);
                    return;
                }
                // /api/events has no severity, so falling back would bring detections back
                if (alertsOnly) {
                    callback.onSuccess(Collections.emptyList());
                    return;
                }
                fetchRecentEventsLegacyFallback(limit, callback);
            }

            @Override
            public void onError(Exception e) {
                if (isShutdown) return;
                if (alertsOnly) {
                    callback.onError(e);
                    return;
                }
                fetchRecentEventsLegacyFallback(limit, callback);
            }
        });
    }

    private void fetchRecentEventsLegacyFallback(int limit, Callback<List<FrigateEvent>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        fetchEvents(null, null, limit, new Callback<List<FrigateEvent>>() {
            @Override
            public void onSuccess(List<FrigateEvent> rawEvents) {
                if (isShutdown) return;
                callback.onSuccess((rawEvents != null) ? rawEvents : Collections.emptyList());
            }

            @Override
            public void onError(Exception error) {
                if (isShutdown) return;
                callback.onError(error);
            }
        });
    }

    /**
     * Asynchronously queries Frigate events.
     *
     * @param camera Optional camera filter, null or empty for all
     * @param label Optional detection label filter (e.g. "person", "car"), null or empty for all
     * @param limit Number of events to return
     * @param callback Callback delivering List<FrigateEvent>
     */
    public void fetchEvents(String camera, String label, int limit, Callback<List<FrigateEvent>> callback) {
        fetchEventsFiltered(camera, label, 0L, 0L, limit, callback);
    }

    /**
     * Asynchronously queries Frigate events with optional camera, label, and time-range filters.
     */
    public void fetchEventsFiltered(String camera, String label, long afterSeconds, long beforeSeconds,
                                    int limit, Callback<List<FrigateEvent>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        final String effectiveCamera = resolveEffectiveCameraFilter(
                camera, config != null ? config.getIncludedCameras() : Collections.emptySet());
        if (effectiveCamera == null) {
            callback.onSuccess(Collections.emptyList());
            return;
        }
        try {
            StringBuilder urlBuilder = new StringBuilder(config.getFrigateUrl());
            urlBuilder.append("/api/events?limit=").append(limit > 0 ? limit : config.getMaxEvents());
            String camCsv = joinEncodedCsv(effectiveCamera);
            if (!camCsv.isEmpty()) {
                urlBuilder.append("&cameras=").append(camCsv);
            }
            String lblCsv = joinEncodedCsv(label);
            if (!lblCsv.isEmpty()) {
                urlBuilder.append("&labels=").append(lblCsv);
            }
            if (afterSeconds > 0L) {
                urlBuilder.append("&after=").append(afterSeconds);
            }
            if (beforeSeconds > 0L) {
                urlBuilder.append("&before=").append(beforeSeconds);
            }
            fetchEventsInternal(urlBuilder.toString(), callback);
        } catch (Exception e) {
            if (!isShutdown) callback.onError(e);
        }
    }

    /**
     * Fetches events for a camera since afterSeconds.
     */
    public void fetchCameraEventsSince(String camera, long afterSeconds, int limit,
                                       Callback<List<FrigateEvent>> callback) {
        fetchCameraEventsRange(camera, afterSeconds, -1L, limit, callback);
    }

    /**
     * Fetches events for a camera within [afterSeconds, beforeSeconds] (or unbounded end if beforeSeconds <= 0).
     */
    public void fetchCameraEventsRange(String camera, long afterSeconds, long beforeSeconds, int limit,
                                       Callback<List<FrigateEvent>> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.trim().isEmpty()) return;
        try {
            StringBuilder url = new StringBuilder(config.getFrigateUrl())
                    .append("/api/events?camera=").append(URLEncoder.encode(camera.trim(), "UTF-8"))
                    .append("&after=").append(afterSeconds);
            if (beforeSeconds > 0L) {
                url.append("&before=").append(beforeSeconds);
            }
            url.append("&limit=").append(Math.max(1, limit));
            fetchEventsInternal(url.toString(), callback);
        } catch (Exception e) {
            if (!isShutdown) callback.onError(e);
        }
    }

    /**
     * Fetches currently active (in-progress) object detections on a specific camera,
     * or across all cameras if camera is null or empty.
     */
    public void fetchInProgressEvents(String camera, Callback<List<FrigateEvent>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        final String effectiveCamera = resolveEffectiveCameraFilter(
                camera, config != null ? config.getIncludedCameras() : Collections.emptySet());
        if (effectiveCamera == null) {
            callback.onSuccess(Collections.emptyList());
            return;
        }
        try {
            StringBuilder url = new StringBuilder(config.getFrigateUrl())
                    .append("/api/events?in_progress=1&limit=50");
            String camCsv = joinEncodedCsv(effectiveCamera);
            if (!camCsv.isEmpty()) {
                url.append("&cameras=").append(camCsv);
            }
            fetchEventsInternal(url.toString(), new Callback<List<FrigateEvent>>() {
                @Override
                public void onSuccess(List<FrigateEvent> events) {
                    if (isShutdown) return;
                    if (events == null || events.isEmpty()) {
                        callback.onSuccess(Collections.emptyList());
                        return;
                    }
                    fetchReviewSegmentsFiltered(effectiveCamera, null, null, 0L, 0L, 25, new Callback<List<ReviewSegment>>() {
                        @Override
                        public void onSuccess(List<ReviewSegment> reviews) {
                            if (isShutdown) return;
                            if (reviews == null || reviews.isEmpty()) {
                                callback.onSuccess(events);
                                return;
                            }
                            Map<String, String> detSeverityMap = new HashMap<>();
                            Map<String, String> ongoingCamSeverityMap = new HashMap<>();
                            double nowSec = System.currentTimeMillis() / 1000.0;
                            for (ReviewSegment rev : reviews) {
                                if (rev.detectionIds != null) {
                                    for (String detId : rev.detectionIds) {
                                        String existing = detSeverityMap.get(detId);
                                        if (!"alert".equals(existing)) {
                                            detSeverityMap.put(detId, rev.severity);
                                        }
                                    }
                                }
                                if (rev.camera != null && Math.abs(nowSec - rev.startTime) < 120.0) {
                                    String existing = ongoingCamSeverityMap.get(rev.camera);
                                    if (!"alert".equals(existing)) {
                                        ongoingCamSeverityMap.put(rev.camera, rev.severity);
                                    }
                                }
                            }
                            List<FrigateEvent> enriched = new ArrayList<>(events.size());
                            for (FrigateEvent ev : events) {
                                String sev = detSeverityMap.get(ev.getId());
                                if (sev == null && "alert".equalsIgnoreCase(ongoingCamSeverityMap.get(ev.getCamera()))) {
                                    sev = "alert";
                                }
                                if (sev == null) {
                                    sev = ev.getSeverity();
                                }
                                enriched.add(ev.withSeverity(sev != null ? sev : "detection"));
                            }
                            callback.onSuccess(enriched);
                        }

                        @Override
                        public void onError(Exception e) {
                            if (isShutdown) return;
                            callback.onSuccess(events);
                        }
                    });
                }

                @Override
                public void onError(Exception e) {
                    if (!isShutdown) callback.onError(e);
                }
            });
        } catch (Exception e) {
            if (!isShutdown) callback.onError(e);
        }
    }

    private void fetchEventsInternal(String url, Callback<List<FrigateEvent>> callback) {
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String response = executeGet(url);
                    if (isShutdown) return;
                    callback.onSuccess(filterAllowedEvents(FrigateJsonParser.parseEvents(response)));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Returns true for internal Frigate virtual cameras such as Debug Replay streams
     * ({@code _replay_<camera>}), which Frigate exposes in /api/stats without a boolean flag.
     */
    public static boolean isVirtualReplayCamera(String cameraName) {
        if (cameraName == null) return true;
        String normalized = cameraName.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() || normalized.startsWith("_replay_");
    }

    /**
     * Discovers all cameras configured in Frigate by querying /api/stats without applying
     * the global {@code includedCameras} filter (used for populating settings choices).
     */
    public void fetchAllCameras(Callback<List<FrigateCamera>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String response = executeGet(config.getFrigateUrl() + "/api/stats");
                    if (isShutdown) return;
                    Map<String, String> friendlyNames = cachedCameraFriendlyNames;
                    try {
                        getConfigJson(false);
                        friendlyNames = cachedCameraFriendlyNames;
                    } catch (Throwable ignored) {
                        // Fall back to previously cached friendly names or formatted raw names
                    }
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parseCamerasFromStats(response, friendlyNames));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Returns true once camera friendly names have been loaded from {@code /api/config}.
     */
    public boolean hasCachedCameraFriendlyNames() {
        return cameraFriendlyNamesLoaded;
    }

    /**
     * Resolves the friendly display name for a camera from cached {@code /api/config} metadata,
     * falling back to {@link FrigateCamera#formatName(String)}.
     */
    public String getCameraFriendlyName(String cameraName) {
        if (cameraName == null) return "";
        String trimmed = cameraName.trim();
        if (trimmed.isEmpty()) return "";
        Map<String, String> map = cachedCameraFriendlyNames;
        if (map != null && !map.isEmpty()) {
            String exact = map.get(trimmed);
            if (exact != null && !exact.isEmpty()) {
                return exact;
            }
            for (Map.Entry<String, String> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(trimmed)
                        && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    return entry.getValue();
                }
            }
        }
        return FrigateCamera.formatName(trimmed);
    }

    /**
     * Fetches camera friendly names from {@code /api/config} (reusing the short TTL cache).
     */
    public void fetchCameraFriendlyNames(Callback<Map<String, String>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    getConfigJson(false);
                    if (isShutdown) return;
                    if (callback != null) {
                        callback.onSuccess(cachedCameraFriendlyNames);
                    }
                } catch (Throwable e) {
                    if (!isShutdown && callback != null) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Invalidates the cached {@code /api/config} JSON lock-free so the next config read fetches fresh data.
     */
    public void invalidateConfigCache() {
        configCacheGeneration.incrementAndGet();
    }

    /**
     * Discovers cameras configured in Frigate, filtered by {@code includedCameras} when set.
     */
    public void fetchCameras(Callback<List<FrigateCamera>> callback) {
        fetchAllCameras(new Callback<List<FrigateCamera>>() {
            @Override
            public void onSuccess(List<FrigateCamera> cameras) {
                if (!isShutdown && callback != null) {
                    callback.onSuccess(filterAllowedCameras(cameras));
                }
            }

            @Override
            public void onError(Exception error) {
                if (!isShutdown && callback != null) {
                    callback.onError(error);
                }
            }
        });
    }

    /**
     * Fetches distinct tracked object labels configured across active Frigate cameras via /api/config.
     */
    public void fetchTrackedLabels(Callback<List<String>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String response = getConfigJson(false);
                    if (isShutdown) return;
                    Set<String> included = (config != null) ? config.getIncludedCameras() : Collections.emptySet();
                    callback.onSuccess(FrigateJsonParser.parseTrackedLabelsFromConfig(response, included));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Returns the last fetched Birdseye configuration, or {@link BirdseyeInfo#DISABLED} if unknown.
     */
    public BirdseyeInfo getCachedBirdseyeInfo() {
        BirdseyeInfo info = cachedBirdseyeInfo;
        return info != null ? info : BirdseyeInfo.DISABLED;
    }

    public boolean hasFetchedBirdseyeInfo() {
        return cachedBirdseyeInfo != null;
    }

    public void resetCachedBirdseyeInfo() {
        synchronized (configMetadataLock) {
            configCacheGeneration.incrementAndGet();
            cachedBirdseyeInfo = null;
            cachedCameraFriendlyNames = Collections.emptyMap();
            cameraFriendlyNamesLoaded = false;
        }
        synchronized (summaryCacheLock) {
            cachedEventsSummary = null;
            cachedEventsSummaryKey = null;
            cachedEventsSummaryAtMs = 0L;
            cachedReviewSummary = null;
            cachedReviewSummaryKey = null;
            cachedReviewSummaryAtMs = 0L;
        }
    }

    private String getConfigJson(boolean forceRefresh) throws Exception {
        final String baseUrl = config.getFrigateUrl();
        synchronized (configFetchLock) {
            long gen = configCacheGeneration.get();
            long nowMs = android.os.SystemClock.elapsedRealtime();
            if (!forceRefresh
                    && cachedConfigJson != null
                    && cachedConfigGen == gen
                    && baseUrl.equals(cachedConfigUrl)
                    && (nowMs - cachedConfigAtMs) < CONFIG_CACHE_TTL_MS) {
                return cachedConfigJson;
            }
            String response = executeGet(baseUrl + "/api/config");
            synchronized (configMetadataLock) {
                if (configCacheGeneration.get() == gen && baseUrl.equals(config.getFrigateUrl())) {
                    cachedConfigJson = response;
                    cachedConfigUrl = baseUrl;
                    cachedConfigAtMs = android.os.SystemClock.elapsedRealtime();
                    cachedConfigGen = gen;
                    cacheConfigMetadataQuietly(response);
                }
            }
            return response;
        }
    }

    void cacheConfigMetadataIfCurrent(long expectedGen, String expectedBaseUrl, String configJson) {
        synchronized (configMetadataLock) {
            if (configCacheGeneration.get() == expectedGen
                    && expectedBaseUrl != null
                    && expectedBaseUrl.equals(config.getFrigateUrl())) {
                cacheConfigMetadataQuietly(configJson);
            }
        }
    }

    long getConfigCacheGenerationForTesting() {
        return configCacheGeneration.get();
    }

    void cacheConfigMetadataQuietly(String configJson) {
        try {
            cachedBirdseyeInfo = FrigateJsonParser.parseBirdseyeFromConfig(configJson);
        } catch (Throwable ignored) {}
        try {
            Map<String, String> names = FrigateJsonParser.parseCameraFriendlyNamesFromConfig(configJson);
            cachedCameraFriendlyNames = Collections.unmodifiableMap(names);
            cameraFriendlyNamesLoaded = true;
        } catch (Throwable ignored) {}
    }

    /**
     * Fetches Frigate's {@code birdseye} configuration from {@code /api/config} (reusing a short TTL cache).
     */
    public void fetchBirdseyeInfo(Callback<BirdseyeInfo> callback) {
        fetchBirdseyeInfo(false, callback);
    }

    /**
     * Fetches Frigate's {@code birdseye} configuration from {@code /api/config}.
     */
    public void fetchBirdseyeInfo(boolean forceRefresh, Callback<BirdseyeInfo> callback) {
        if (isShutdown || executor.isShutdown()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String response = getConfigJson(forceRefresh);
                    if (isShutdown) return;
                    BirdseyeInfo info = FrigateJsonParser.parseBirdseyeFromConfig(response);
                    cachedBirdseyeInfo = info;
                    if (callback != null) {
                        callback.onSuccess(info);
                    }
                } catch (Throwable e) {
                    if (!isShutdown && callback != null) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Fetches daily event counts across all retained days via {@code /api/events/summary}
     * (cached in memory for 5 minutes to avoid repeated full-table SQLite scans on Frigate).
     */
    public void fetchEventsSummary(Callback<List<DaySummary>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        final String baseUrl = config.getFrigateUrl();
        final String tzId = TimeZone.getDefault().getID();
        final String cacheKey = baseUrl + "|" + tzId;
        synchronized (summaryCacheLock) {
            long nowMs = android.os.SystemClock.elapsedRealtime();
            if (cachedEventsSummary != null
                    && cacheKey.equals(cachedEventsSummaryKey)
                    && (nowMs - cachedEventsSummaryAtMs) < SUMMARY_CACHE_TTL_MS) {
                callback.onSuccess(filterAllowedDaySummaries(new ArrayList<>(cachedEventsSummary)));
                return;
            }
        }
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    List<DaySummary> parsed;
                    synchronized (summaryCacheLock) {
                        long nowMs = android.os.SystemClock.elapsedRealtime();
                        if (cachedEventsSummary != null
                                && cacheKey.equals(cachedEventsSummaryKey)
                                && (nowMs - cachedEventsSummaryAtMs) < SUMMARY_CACHE_TTL_MS) {
                            parsed = new ArrayList<>(cachedEventsSummary);
                        } else {
                            String url = baseUrl + "/api/events/summary?timezone="
                                    + URLEncoder.encode(tzId, "UTF-8");
                            String response = executeGet(url);
                            if (isShutdown) return;
                            parsed = FrigateJsonParser.parseEventsSummary(response);
                            cachedEventsSummary = new ArrayList<>(parsed);
                            cachedEventsSummaryKey = cacheKey;
                            cachedEventsSummaryAtMs = android.os.SystemClock.elapsedRealtime();
                        }
                    }
                    if (isShutdown) return;
                    callback.onSuccess(filterAllowedDaySummaries(parsed));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Fetches daily review counts (alerts + detections) via {@code /api/review/summary}
     * (cached in memory for 5 minutes to avoid repeated full-table SQLite scans on Frigate).
     */
    public void fetchReviewSummary(Callback<List<DaySummary>> callback) {
        if (isShutdown || executor.isShutdown()) return;
        final String baseUrl = config.getFrigateUrl();
        final String tzId = TimeZone.getDefault().getID();
        final String cacheKey = baseUrl + "|" + tzId;
        synchronized (summaryCacheLock) {
            long nowMs = android.os.SystemClock.elapsedRealtime();
            if (cachedReviewSummary != null
                    && cacheKey.equals(cachedReviewSummaryKey)
                    && (nowMs - cachedReviewSummaryAtMs) < SUMMARY_CACHE_TTL_MS) {
                callback.onSuccess(new ArrayList<>(cachedReviewSummary));
                return;
            }
        }
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    List<DaySummary> parsed;
                    synchronized (summaryCacheLock) {
                        long nowMs = android.os.SystemClock.elapsedRealtime();
                        if (cachedReviewSummary != null
                                && cacheKey.equals(cachedReviewSummaryKey)
                                && (nowMs - cachedReviewSummaryAtMs) < SUMMARY_CACHE_TTL_MS) {
                            parsed = new ArrayList<>(cachedReviewSummary);
                        } else {
                            String url = baseUrl + "/api/review/summary?timezone="
                                    + URLEncoder.encode(tzId, "UTF-8");
                            String response = executeGet(url);
                            if (isShutdown) return;
                            parsed = FrigateJsonParser.parseReviewSummary(response);
                            cachedReviewSummary = new ArrayList<>(parsed);
                            cachedReviewSummaryKey = cacheKey;
                            cachedReviewSummaryAtMs = android.os.SystemClock.elapsedRealtime();
                        }
                    }
                    if (isShutdown) return;
                    callback.onSuccess(parsed);
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Fetches retained recording days for a camera (including 24/7 continuous days with 0 events).
     */
    public void fetchRecordingsSummary(String camera, Callback<Set<String>> callback) {
        if (isShutdown || executor.isShutdown() || camera == null || camera.isEmpty()) return;
        try {
            executor.execute(() -> {
                if (isShutdown) return;
                try {
                    String tzId = TimeZone.getDefault().getID();
                    String encodedTz = URLEncoder.encode(tzId, "UTF-8");
                    String response;
                    try {
                        String url = config.getFrigateUrl() + "/api/" + encodePath(camera)
                                + "/recordings/summary?timezone=" + encodedTz;
                        response = executeGet(url);
                    } catch (Throwable primaryErr) {
                        String fallbackUrl = config.getFrigateUrl() + "/api/recordings/summary?cameras="
                                + URLEncoder.encode(camera, "UTF-8") + "&timezone=" + encodedTz;
                        response = executeGet(fallbackUrl);
                    }
                    if (isShutdown) return;
                    callback.onSuccess(FrigateJsonParser.parseRecordingsSummary(response));
                } catch (Throwable e) {
                    if (!isShutdown) {
                        callback.onError(e instanceof Exception ? (Exception) e : new Exception(e));
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Executes an HTTP GET request with timeouts, automatic /api/login authentication,
     * and 401 token refresh retry.
     */
    private String executeGet(String endpointUrl) throws Exception {
        if (config.getAuthToken().isEmpty() && config.hasCredentials()) {
            ensureSessionToken(false);
        }
        HttpURLConnection conn = openGetConnection(endpointUrl);
        int code = conn.getResponseCode();
        if (code == 401 && config.hasCredentials()) {
            conn.disconnect();
            if (ensureSessionToken(true)) {
                conn = openGetConnection(endpointUrl);
                code = conn.getResponseCode();
            }
        }
        if (code >= 200 && code < 300) {
            try (InputStream in = conn.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                String resp = sb.toString();
                long respBytes = resp.getBytes(StandardCharsets.UTF_8).length;
                FrigateHttpHelper.logApiDebug(host, config, "GET", endpointUrl, respBytes);
                return resp;
            } finally {
                conn.disconnect();
            }
        } else {
            String msg = conn.getResponseMessage();
            conn.disconnect();
            throw new Exception("HTTP " + code + " " + msg + " for " + endpointUrl);
        }
    }

    private HttpURLConnection openGetConnection(String endpointUrl) throws Exception {
        URL url = new URL(endpointUrl);
        HttpURLConnection conn = FrigateHttpHelper.openConnection(url, config);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept", "application/json");
        FrigateHttpHelper.applyAuthHeaders(conn, config.getAuthToken());
        return conn;
    }

    /**
     * Ensures a session token is obtained asynchronously (if credentials are configured),
     * then invokes onDone on the executor thread.
     */
    public void ensureAuthenticatedAsync(Runnable onDone) {
        if (isShutdown || executor.isShutdown()) return;
        if (!config.hasCredentials() || !config.getAuthToken().isEmpty()) {
            if (onDone != null) onDone.run();
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    if (isShutdown) return;
                    ensureSessionToken(false);
                    if (!isShutdown && onDone != null) {
                        onDone.run();
                    }
                } catch (Throwable ignored) {}
            });
        } catch (RejectedExecutionException ignored) {}
    }

    /**
     * Logs in to Frigate /api/login using configured username/password and caches the
     * returned frigate_token JWT in memory.
     */
    public boolean ensureSessionToken(boolean forceRefresh) {
        return performLogin(forceRefresh).ok;
    }

    private ConnectionTestResult performLogin(boolean forceRefresh) {
        if (!config.hasCredentials()) {
            return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_err_no_credentials"));
        }
        synchronized (loginLock) {
            if (!forceRefresh && !config.getAuthToken().isEmpty()) {
                return ConnectionTestResult.success(FrigateI18n.tr(null, config, "api_login_session_active"), 0);
            }
            HttpURLConnection conn = null;
            try {
                URL url = new URL(config.getFrigateUrl() + "/api/login");
                conn = FrigateHttpHelper.openConnection(url, config);
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "application/json");

                JSONObject body = new JSONObject();
                body.put("user", config.getUsername());
                body.put("password", config.getPassword());
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                try (java.io.OutputStream out = conn.getOutputStream()) {
                    out.write(payload);
                }

                int code = conn.getResponseCode();
                long respBytes = 0L;
                if (code >= 200 && code < 300) {
                    String token = extractFrigateTokenFromHeaders(conn.getHeaderFields());
                    if ((token == null || token.isEmpty())) {
                        try (InputStream in = conn.getInputStream();
                             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                            StringBuilder sb = new StringBuilder();
                            String line;
                            while ((line = r.readLine()) != null) sb.append(line);
                            String raw = sb.toString().trim();
                            respBytes = raw.getBytes(StandardCharsets.UTF_8).length;
                            if (raw.startsWith("{")) {
                                JSONObject json = new JSONObject(raw);
                                token = json.optString("token", json.optString("access_token", ""));
                            }
                        } catch (Exception ignored) {}
                    }
                    FrigateHttpHelper.logApiDebug(host, config, "POST", url.toString(), respBytes);
                    if (token != null && !token.isEmpty()) {
                        config.setSessionToken(token);
                        return ConnectionTestResult.success(FrigateI18n.tr(null, config, "api_login_succeeded"), 0);
                    }
                    config.clearSessionToken();
                    return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_login_no_token", code));
                }
                config.clearSessionToken();
                if (code == 401 || code == 403) {
                    return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_login_invalid_creds", code));
                }
                String reason = conn.getResponseMessage() != null ? conn.getResponseMessage() : "";
                return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_login_http_error", code, reason));
            } catch (Exception e) {
                config.clearSessionToken();
                FrigateHttpHelper.logConnectionFailureDebug(host, config, "POST /api/login",
                        config.getFrigateUrl() + "/api/login", e);
                return ConnectionTestResult.error(formatConnectionError(e, config));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
    }

    /**
     * Synchronously validates URL reachability, TLS/SSL acceptance, authentication
     * (username/password login or manual Bearer token), and Frigate /api/config access.
     */
    public ConnectionTestResult testConnection() {
        String baseUrl = config.getFrigateUrl();
        long configGen = configCacheGeneration.get();
        URL parsedBase;
        try {
            parsedBase = new URL(baseUrl);
            if (parsedBase.getHost() == null || parsedBase.getHost().trim().isEmpty()) {
                return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_err_invalid_url_host"));
            }
        } catch (Exception e) {
            return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_err_invalid_url", e.getMessage() != null ? e.getMessage() : ""));
        }

        boolean usingCredentials = !config.hasManualAuthToken() && config.hasCredentials();
        if (usingCredentials) {
            ConnectionTestResult loginRes = performLogin(true);
            if (!loginRes.ok) {
                return loginRes;
            }
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + "/api/config");
            conn = FrigateHttpHelper.openConnection(url, config);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Accept", "application/json");
            FrigateHttpHelper.applyAuthHeaders(conn, config.getAuthToken());

            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_err_auth_rejected", code));
            }
            if (code < 200 || code >= 300) {
                String reason = conn.getResponseMessage() != null ? conn.getResponseMessage() : "";
                return ConnectionTestResult.error(FrigateI18n.tr(null, config, "api_err_http_config", code, reason));
            }

            StringBuilder sb = new StringBuilder();
            try (InputStream in = conn.getInputStream();
                 BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line);
                }
            }
            long respBytes = sb.toString().getBytes(StandardCharsets.UTF_8).length;
            FrigateHttpHelper.logApiDebug(host, config, "GET", url.toString(), respBytes);

            String configBody = sb.toString();
            cacheConfigMetadataIfCurrent(configGen, baseUrl, configBody);
            JSONObject json = new JSONObject(configBody);
            JSONObject cameras = json.optJSONObject("cameras");
            int cameraCount = cameras != null ? cameras.length() : 0;

            String protocol = parsedBase.getProtocol().toLowerCase(Locale.US);
            String tlsLabel = "https".equals(protocol)
                    ? FrigateI18n.tr(null, config, config.isAllowInsecureSsl() ? "api_tls_https_untrusted" : "api_tls_https_verified")
                    : "HTTP";
            String authLabel = config.hasManualAuthToken()
                    ? FrigateI18n.tr(null, config, "api_auth_token")
                    : FrigateI18n.tr(null, config, usingCredentials ? "api_auth_login_ok" : "api_auth_open");

            String summary = FrigateI18n.tr(null, config,
                    cameraCount == 1 ? "api_conn_summary_singular" : "api_conn_summary_plural",
                    cameraCount, tlsLabel, authLabel);
            return ConnectionTestResult.success(summary, cameraCount);
        } catch (Exception e) {
            FrigateHttpHelper.logConnectionFailureDebug(host, config, "GET /api/config",
                    baseUrl + "/api/config", e);
            return ConnectionTestResult.error(formatConnectionError(e, config));
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String formatConnectionError(Throwable error, FrigateConfig config) {
        boolean allowInsecureSsl = config != null && config.isAllowInsecureSsl();
        Throwable cur = error;
        while (cur != null) {
            if (cur instanceof SSLException || cur instanceof CertificateException) {
                String detail = cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
                Throwable inner = cur.getCause();
                if (inner != null && inner.getMessage() != null && !inner.getMessage().trim().isEmpty()
                        && !detail.contains(inner.getMessage().trim())) {
                    detail = detail + " (" + inner.getMessage().trim() + ")";
                }
                String lowerDetail = detail.toLowerCase(Locale.ROOT);
                boolean looksLikeHandshake = (cur instanceof SSLHandshakeException)
                        || lowerDetail.contains("handshake")
                        || lowerDetail.contains("protocol");
                String hint;
                if (!FrigateHttpHelper.isTls13Supported() && (looksLikeHandshake || allowInsecureSsl)) {
                    hint = FrigateI18n.tr(null, config, "api_err_ssl_tls13_hint");
                } else if (!allowInsecureSsl) {
                    hint = FrigateI18n.tr(null, config, "api_err_ssl_hint");
                } else {
                    hint = "";
                }
                return truncateMessage(FrigateI18n.tr(null, config, "api_err_ssl", detail, hint));
            }
            if (cur instanceof SocketTimeoutException) {
                return truncateMessage(FrigateI18n.tr(null, config, "api_err_timeout",
                        cur.getMessage() != null ? cur.getMessage() : "timeout"));
            }
            if (cur instanceof UnknownHostException || cur instanceof ConnectException) {
                return truncateMessage(FrigateI18n.tr(null, config, "api_err_unreachable",
                        cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName()));
            }
            cur = cur.getCause();
        }
        String msg = error != null && error.getMessage() != null
                ? error.getMessage()
                : (error != null ? error.getClass().getSimpleName() : FrigateI18n.tr(null, config, "api_err_unknown"));
        return truncateMessage(FrigateI18n.tr(null, config, "api_err_conn_failed", msg));
    }

    private static String truncateMessage(String s) {
        if (s == null) return "";
        return s.length() > 400 ? s.substring(0, 397) + "..." : s;
    }

    private static String extractFrigateTokenFromHeaders(java.util.Map<String, List<String>> headers) {
        if (headers == null) return null;
        for (java.util.Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key != null && "Set-Cookie".equalsIgnoreCase(key) && entry.getValue() != null) {
                for (String cookie : entry.getValue()) {
                    if (cookie == null) continue;
                    int idx = cookie.indexOf("frigate_token=");
                    if (idx >= 0) {
                        int start = idx + "frigate_token=".length();
                        int end = cookie.indexOf(';', start);
                        String val = (end >= 0 ? cookie.substring(start, end) : cookie.substring(start)).trim();
                        if (!val.isEmpty()) return val;
                    }
                }
            }
        }
        return null;
    }
}
