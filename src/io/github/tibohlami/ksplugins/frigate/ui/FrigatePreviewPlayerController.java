package io.github.tibohlami.ksplugins.frigate.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.TextureView;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ClippingMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import io.github.tibohlami.ksplugins.frigate.api.FrigateApiClient;
import io.github.tibohlami.ksplugins.frigate.api.FrigateHttpHelper;
import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import io.github.tibohlami.ksplugins.frigate.model.FrigateEvent;
import io.github.tibohlami.ksplugins.frigate.model.PreviewSegment;
import me.jxl.kiosk.plugins.PluginHost;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages zero-transcode looping event card previews matching Frigate's Web UI:
 * 1. Completed hours: streams Frigate's pre-generated static hourly preview MP4 via HTTP Range
 *    wrapped in ExoPlayer {@link ClippingMediaSource} at 8x speed (0% server CPU).
 * 2. Current hour (or missing hourly MP4): fetches cached preview frame filenames via
 *    {@code /api/preview/<cam>/start/<s>/end/<e>/frames} and animates the raw static WebP frames
 *    at ~8 fps (0% ffmpeg/OpenCV CPU on Frigate).
 * 3. Fallback when previews are unavailable: plays {@code clip.mp4} (ffmpeg -c copy remux) at 4x.
 */
public class FrigatePreviewPlayerController {

    private static final String TAG = "FrigatePlugin";
    private static final float STATIC_PREVIEW_SPEED = 8.0f;
    private static final float CLIP_FALLBACK_PREVIEW_SPEED = 4.0f;
    private static final long MAX_PREVIEW_WINDOW_SEC = 60L;
    private static final int MAX_SLIDESHOW_FRAMES = 24;
    private static final long SLIDESHOW_FRAME_INTERVAL_MS = 125L; // ~8 fps
    private static final int SLIDESHOW_REQ_WIDTH = 360;
    private static final int SLIDESHOW_REQ_HEIGHT = 220;
    private static final int MAX_FRAME_BYTES = 2 * 1024 * 1024;

    private final Context context;
    private final FrigateConfig config;
    private final FrigateApiClient apiClient;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ExoPlayer player;
    private TextureView textureView;
    private ImageView framePreviewView;
    private ExecutorService frameLoaderExecutor;

    private FrameLayout currentCard;
    private FrigateEvent currentEvent;
    private boolean triedFramesFallback = false;
    private boolean triedClipFallback = false;
    private long activeStartSec = 0L;
    private long activeEndSec = 0L;
    private volatile int activeSessionId = 0;

    private final List<Bitmap> slideshowFrames = new ArrayList<>();
    private int slideshowIndex = 0;
    private boolean slideshowRunning = false;

    private final Runnable slideshowTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!slideshowRunning || framePreviewView == null || slideshowFrames.isEmpty()) {
                return;
            }
            if (slideshowIndex >= slideshowFrames.size()) {
                slideshowIndex = 0;
            }
            Bitmap bmp = slideshowFrames.get(slideshowIndex);
            if (bmp != null && !bmp.isRecycled()) {
                framePreviewView.setImageBitmap(bmp);
            }
            slideshowIndex = (slideshowIndex + 1) % slideshowFrames.size();
            mainHandler.postDelayed(this, SLIDESHOW_FRAME_INTERVAL_MS);
        }
    };

    public FrigatePreviewPlayerController(Context context, FrigateConfig config, FrigateApiClient apiClient) {
        this.context = context;
        this.config = config;
        this.apiClient = apiClient;
    }

    private PluginHost getHost() {
        return (config != null) ? config.getHost() : null;
    }

    private void log(String message) {
        if (config != null && config.isDebugLogging()) {
            PluginHost host = getHost();
            if (host != null) {
                host.log("Frigate: [PREVIEW] " + message);
            }
            Log.d(TAG, "[PREVIEW] " + message);
        }
    }

    private void logError(String message, Throwable t) {
        if (config != null && config.isDebugLogging()) {
            PluginHost host = getHost();
            if (host != null) {
                host.log("Frigate: [PREVIEW] [ERROR] " + message + (t != null ? " (" + t.getMessage() + ")" : ""));
            }
            if (t != null) {
                Log.w(TAG, "[PREVIEW] " + message, t);
            } else {
                Log.w(TAG, "[PREVIEW] " + message);
            }
        }
    }

    private void ensurePlayer() {
        if (player != null) return;

        try {
            textureView = new TextureView(context);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            lp.gravity = Gravity.CENTER;
            textureView.setLayoutParams(lp);
            // Must be VISIBLE so Android creates the hardware SurfaceTexture, but alpha=0 until first frame
            textureView.setAlpha(0f);

            DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(context);
            renderersFactory.setEnableDecoderFallback(true);

            DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(1500, 10000, 500, 1000)
                    .build();

            player = new ExoPlayer.Builder(context, renderersFactory)
                    .setLoadControl(loadControl)
                    .build();

            player.setVideoTextureView(textureView);
            player.setRepeatMode(Player.REPEAT_MODE_ALL);
            player.setVolume(0f);
            player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters()
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                            .build());

            player.addListener(new Player.Listener() {
                @Override
                public void onRenderedFirstFrame() {
                    if (textureView != null) {
                        textureView.setAlpha(1f);
                    }
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    logError("Preview player error: " + error.getMessage() + " (code=" + error.errorCode + ")", error);
                    final int sessionId = activeSessionId;
                    final FrameLayout card = currentCard;
                    final FrigateEvent ev = currentEvent;
                    if (card == null || ev == null) {
                        stopMediaPlaybackOnly();
                        return;
                    }
                    // If static hourly preview MP4 failed, try static preview frames before clip fallback
                    if (!triedFramesFallback && ev.getCamera() != null && activeEndSec > activeStartSec) {
                        triedFramesFallback = true;
                        stopExoOnly();
                        tryPreviewFramesSlideshow(sessionId, card, ev, ev.getCamera(), activeStartSec, activeEndSec);
                        return;
                    }
                    // Legacy fallback: event clip.mp4 (remux copy, no server libx264 transcode)
                    if (!triedClipFallback && canUseClipFallback(ev)) {
                        triedClipFallback = true;
                        playClipFallback(sessionId, card, ev);
                        return;
                    }
                    // Keep currentCard attached so a second tap still opens the fullscreen player
                    stopMediaPlaybackOnly();
                }

                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    if (playbackState == Player.STATE_READY) {
                        log("Preview player STATE_READY");
                    } else if (playbackState == Player.STATE_BUFFERING) {
                        log("Preview player STATE_BUFFERING");
                    } else if (playbackState == Player.STATE_ENDED) {
                        log("Preview player STATE_ENDED");
                    }
                }
            });
        } catch (Throwable t) {
            logError("Failed to initialize preview ExoPlayer", t);
            player = null;
            textureView = null;
        }
    }

    private void ensureFramePreviewView() {
        if (framePreviewView != null) return;
        framePreviewView = new ImageView(context);
        framePreviewView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.CENTER;
        framePreviewView.setLayoutParams(lp);
    }

    private synchronized ExecutorService ensureFrameExecutor() {
        if (frameLoaderExecutor == null || frameLoaderExecutor.isShutdown()) {
            frameLoaderExecutor = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "Frigate-PreviewFrames");
                t.setDaemon(true);
                return t;
            });
        }
        return frameLoaderExecutor;
    }

    private static boolean sameEvent(FrigateEvent a, FrigateEvent b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        String idA = a.getId();
        String idB = b.getId();
        if (idA != null && idB != null) {
            return idA.equals(idB);
        }
        return String.valueOf(a.getCamera()).equals(String.valueOf(b.getCamera()))
                && Math.abs(a.getStartTime() - b.getStartTime()) < 0.01;
    }

    public synchronized void attachTo(FrameLayout cardContainer, FrigateEvent event, String fallbackVideoUrl) {
        if (cardContainer == null || event == null) {
            detach();
            return;
        }

        if (currentCard == cardContainer && sameEvent(currentEvent, event)) {
            return;
        }

        detach();

        final int sessionId = ++activeSessionId;
        currentCard = cardContainer;
        currentEvent = event;
        triedFramesFallback = false;
        triedClipFallback = false;

        String camera = event.getCamera();
        if (apiClient != null && camera != null && !camera.trim().isEmpty() && event.getStartTime() > 0.0) {
            long startSec = Math.max(0L, (long) Math.floor(event.getStartTime()) - 4L);
            long endSec = (event.getEndTime() > event.getStartTime())
                    ? (long) Math.ceil(event.getEndTime()) + 4L
                    : (startSec + 20L);
            if (endSec - startSec > MAX_PREVIEW_WINDOW_SEC) {
                endSec = startSec + MAX_PREVIEW_WINDOW_SEC;
            }
            activeStartSec = startSec;
            activeEndSec = endSec;

            long currentHourStartSec = getCurrentHourStartEpochSeconds();
            if (startSec < currentHourStartSec) {
                tryStaticPreviewMp4(sessionId, cardContainer, event, camera.trim(), startSec, endSec);
            } else {
                triedFramesFallback = true;
                tryPreviewFramesSlideshow(sessionId, cardContainer, event, camera.trim(), startSec, endSec);
            }
            return;
        }

        if (canUseClipFallback(event)) {
            triedFramesFallback = true;
            triedClipFallback = true;
            playClipFallback(sessionId, cardContainer, event);
        }
    }

    private static long getCurrentHourStartEpochSeconds() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis() / 1000L;
    }

    private void tryStaticPreviewMp4(final int sessionId,
                                     final FrameLayout cardContainer,
                                     final FrigateEvent event,
                                     final String camera,
                                     final long startSec,
                                     final long endSec) {
        long queryAfter = Math.max(0L, startSec - 3600L);
        long queryBefore = endSec + 3600L;
        apiClient.fetchPreviews(camera, queryAfter, queryBefore, new FrigateApiClient.Callback<List<PreviewSegment>>() {
            @Override
            public void onSuccess(List<PreviewSegment> previews) {
                mainHandler.post(() -> {
                    if (sessionId != activeSessionId || currentCard != cardContainer) return;
                    PreviewSegment best = selectBestPreviewSegment(previews, startSec, endSec);
                    if (best != null) {
                        String staticUrl = apiClient.getStaticPreviewUrl(best.src);
                        if (staticUrl != null && !staticUrl.isEmpty()) {
                            long clipStartMs = Math.max(0L, Math.round((startSec - best.start) * 1000.0));
                            long maxPreviewMs = Math.max(1000L, Math.round((best.end - best.start) * 1000.0));
                            long clipEndMs = Math.min(maxPreviewMs,
                                    Math.max(clipStartMs + 2000L, Math.round((endSec - best.start) * 1000.0)));
                            log("Playing static hourly preview MP4: " + FrigateHttpHelper.getUrlPath(staticUrl)
                                    + " [" + clipStartMs + "ms.." + clipEndMs + "ms]");
                            playExoMedia(cardContainer, staticUrl, clipStartMs, clipEndMs, STATIC_PREVIEW_SPEED);
                            return;
                        }
                    }
                    if (best == null && config != null && config.isDebugLogging()) {
                        StringBuilder sb = new StringBuilder();
                        if (previews != null) {
                            for (PreviewSegment p : previews) {
                                if (sb.length() > 0) sb.append(", ");
                                sb.append("[").append((long) p.start).append("..").append((long) p.end).append("]");
                            }
                        }
                        log("No static preview MP4 overlapping [" + startSec + ".." + endSec
                                + "] (got " + (previews != null ? previews.size() : 0) + ": " + sb + ")");
                    }
                    // No hourly MP4 covering this range -> fall back to static preview frames (0% server CPU)
                    triedFramesFallback = true;
                    tryPreviewFramesSlideshow(sessionId, cardContainer, event, camera, startSec, endSec);
                });
            }

            @Override
            public void onError(Exception error) {
                mainHandler.post(() -> {
                    if (sessionId != activeSessionId || currentCard != cardContainer) return;
                    triedFramesFallback = true;
                    tryPreviewFramesSlideshow(sessionId, cardContainer, event, camera, startSec, endSec);
                });
            }
        });
    }

    private void tryPreviewFramesSlideshow(final int sessionId,
                                           final FrameLayout cardContainer,
                                           final FrigateEvent event,
                                           final String camera,
                                           final long startSec,
                                           final long endSec) {
        if (apiClient == null) return;
        apiClient.fetchPreviewFrames(camera, startSec, endSec, new FrigateApiClient.Callback<List<String>>() {
            @Override
            public void onSuccess(List<String> frames) {
                if (frames == null || frames.isEmpty()) {
                    mainHandler.post(() -> {
                        if (sessionId != activeSessionId || currentCard != cardContainer) return;
                        if (!triedClipFallback && canUseClipFallback(event)) {
                            triedClipFallback = true;
                            playClipFallback(sessionId, cardContainer, event);
                        }
                    });
                    return;
                }
                final List<String> sampled = sampleFrameNames(frames, MAX_SLIDESHOW_FRAMES);
                log("Animating " + sampled.size() + " static preview frames (out of " + frames.size() + ")");
                loadAndAnimateFrames(sessionId, cardContainer, event, sampled);
            }

            @Override
            public void onError(Exception error) {
                mainHandler.post(() -> {
                    if (sessionId != activeSessionId || currentCard != cardContainer) return;
                    if (!triedClipFallback && canUseClipFallback(event)) {
                        triedClipFallback = true;
                        playClipFallback(sessionId, cardContainer, event);
                    }
                });
            }
        });
    }

    private static List<String> sampleFrameNames(List<String> allFrames, int maxCount) {
        int n = allFrames.size();
        if (n <= maxCount) {
            return new ArrayList<>(allFrames);
        }
        List<String> sampled = new ArrayList<>(maxCount);
        double step = (double) (n - 1) / (double) (maxCount - 1);
        for (int i = 0; i < maxCount; i++) {
            int idx = Math.min(n - 1, (int) Math.round(i * step));
            sampled.add(allFrames.get(idx));
        }
        return sampled;
    }

    private void loadAndAnimateFrames(final int sessionId,
                                      final FrameLayout cardContainer,
                                      final FrigateEvent event,
                                      final List<String> frameNames) {
        ExecutorService exec = ensureFrameExecutor();
        final List<String> urls = new ArrayList<>(frameNames.size());
        for (String name : frameNames) {
            String frameUrl = apiClient.getPreviewFrameThumbnailUrl(name);
            if (frameUrl != null) {
                urls.add(frameUrl);
            }
        }
        if (urls.isEmpty()) {
            mainHandler.post(() -> {
                if (sessionId != activeSessionId || currentCard != cardContainer) return;
                if (!triedClipFallback && canUseClipFallback(event)) {
                    triedClipFallback = true;
                    playClipFallback(sessionId, cardContainer, event);
                }
            });
            return;
        }
        final Bitmap[] orderedSlots = new Bitmap[urls.size()];
        final AtomicInteger remaining = new AtomicInteger(urls.size());
        for (int i = 0; i < urls.size(); i++) {
            final int slotIndex = i;
            final String frameUrl = urls.get(i);
            try {
                exec.execute(() -> {
                    Bitmap bmp = null;
                    try {
                        if (sessionId == activeSessionId) {
                            bmp = downloadPreviewFrameBitmap(frameUrl, sessionId);
                        }
                    } finally {
                        final Bitmap decoded = bmp;
                        final boolean isLast = remaining.decrementAndGet() == 0;
                        mainHandler.post(() -> {
                            if (sessionId != activeSessionId || currentCard != cardContainer) {
                                return;
                            }
                            if (decoded != null) {
                                orderedSlots[slotIndex] = decoded;
                                rebuildSlideshowFrames(orderedSlots, cardContainer);
                            }
                            if (isLast && slideshowFrames.isEmpty() && !triedClipFallback && canUseClipFallback(event)) {
                                triedClipFallback = true;
                                playClipFallback(sessionId, cardContainer, event);
                            }
                        });
                    }
                });
            } catch (Throwable ignored) {
                if (remaining.decrementAndGet() == 0) {
                    mainHandler.post(() -> {
                        if (sessionId != activeSessionId || currentCard != cardContainer) return;
                        if (slideshowFrames.isEmpty() && !triedClipFallback && canUseClipFallback(event)) {
                            triedClipFallback = true;
                            playClipFallback(sessionId, cardContainer, event);
                        }
                    });
                }
            }
        }
    }

    private void rebuildSlideshowFrames(Bitmap[] orderedSlots, FrameLayout cardContainer) {
        slideshowFrames.clear();
        for (Bitmap bmp : orderedSlots) {
            if (bmp != null && !bmp.isRecycled()) {
                slideshowFrames.add(bmp);
            }
        }
        if (slideshowFrames.isEmpty()) return;

        ensureFramePreviewView();
        if (framePreviewView.getParent() != cardContainer) {
            attachChildToCard(cardContainer, framePreviewView);
        }
        if (!slideshowRunning) {
            slideshowRunning = true;
            slideshowIndex = 0;
            mainHandler.removeCallbacks(slideshowTickRunnable);
            mainHandler.post(slideshowTickRunnable);
        }
    }

    private Bitmap downloadPreviewFrameBitmap(String urlString, int sessionId) {
        HttpURLConnection conn = null;
        try {
            if (sessionId != activeSessionId) return null;
            URL url = new URL(urlString);
            conn = FrigateHttpHelper.openConnection(url, config);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(6000);
            if (FrigateHttpHelper.isConfiguredFrigateHost(url, config)) {
                String token = (config != null) ? config.getAuthToken() : "";
                FrigateHttpHelper.applyAuthHeaders(conn, token);
            }
            if (conn.getResponseCode() == 200) {
                byte[] data;
                try (InputStream in = conn.getInputStream();
                     ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int read;
                    int total = 0;
                    while ((read = in.read(buffer)) != -1) {
                        if (sessionId != activeSessionId) return null;
                        total += read;
                        if (total > MAX_FRAME_BYTES) return null;
                        out.write(buffer, 0, read);
                    }
                    data = out.toByteArray();
                }
                if (sessionId != activeSessionId) return null;
                return AsyncImageLoader.decodeSampledBitmap(data, SLIDESHOW_REQ_WIDTH, SLIDESHOW_REQ_HEIGHT);
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private boolean canUseClipFallback(FrigateEvent event) {
        if (event == null || apiClient == null) return false;
        if (event.getCamera() != null && !event.getCamera().trim().isEmpty() && activeEndSec > activeStartSec) {
            return true;
        }
        return event.hasClip()
                && event.getId() != null
                && !event.getId().trim().isEmpty()
                && !event.getId().startsWith("rev:");
    }

    private void playClipFallback(int sessionId, FrameLayout cardContainer, FrigateEvent event) {
        if (sessionId != activeSessionId || currentCard != cardContainer) return;
        String clipUrl;
        if (event.getCamera() != null && !event.getCamera().trim().isEmpty() && activeEndSec > activeStartSec) {
            // /api/<cam>/start/<s>/end/<e>/clip.mp4 uses ffmpeg -c copy (zero x264 transcoding)
            // and works for both review items (rev:...) and regular events.
            long clipStart = Math.max(0L, activeStartSec);
            long clipEnd = Math.min(activeEndSec, clipStart + 25L);
            clipUrl = apiClient.getTimelineClipUrl(event.getCamera().trim(), clipStart, clipEnd);
        } else {
            clipUrl = apiClient.getClipUrl(event.getId());
        }
        log("Fallback preview to remux clip.mp4: " + FrigateHttpHelper.getUrlPath(clipUrl));
        playExoMedia(cardContainer, clipUrl, 0L, C.TIME_END_OF_SOURCE, CLIP_FALLBACK_PREVIEW_SPEED);
    }

    private void playExoMedia(FrameLayout cardContainer,
                              String url,
                              long clipStartMs,
                              long clipEndMs,
                              float playbackSpeed) {
        if (url == null || url.trim().isEmpty()) return;
        stopSlideshowOnly();
        ensurePlayer();
        if (player == null || textureView == null) {
            logError("Cannot attach preview: player or textureView is null", null);
            return;
        }
        textureView.setAlpha(0f);
        attachChildToCard(cardContainer, textureView);

        try {
            Map<String, String> authHeaders = FrigateHttpHelper.buildAuthHeaders(config);
            HttpDataSource.Factory httpFactory = new FrigateExoHttpDataSourceFactory(config)
                    .setConnectTimeoutMs(8000)
                    .setReadTimeoutMs(15000)
                    .setDefaultRequestProperties(authHeaders);

            MediaItem mediaItem = new MediaItem.Builder().setUri(url.trim()).build();
            MediaSource mediaSource = new ProgressiveMediaSource.Factory(httpFactory)
                    .createMediaSource(mediaItem);
            if (clipStartMs > 0L || clipEndMs != C.TIME_END_OF_SOURCE) {
                long startUs = Math.max(0L, clipStartMs) * 1000L;
                long endUs = (clipEndMs == C.TIME_END_OF_SOURCE) ? C.TIME_END_OF_SOURCE : (clipEndMs * 1000L);
                mediaSource = new ClippingMediaSource(mediaSource, startUs, endUs);
            }

            player.setPlaybackSpeed(playbackSpeed > 0f ? playbackSpeed : 1.0f);
            player.setMediaSource(mediaSource);
            player.prepare();
            player.setPlayWhenReady(true);
            log("Preview player prepared for: " + FrigateHttpHelper.getUrlPath(url));
        } catch (Throwable t) {
            logError("Failed to prepare preview MediaSource for: " + FrigateHttpHelper.getUrlPath(url), t);
            stopExoOnly();
        }
    }

    private static void attachChildToCard(FrameLayout cardContainer, android.view.View child) {
        if (cardContainer == null || child == null) return;
        ViewParent existingParent = child.getParent();
        if (existingParent instanceof ViewGroup) {
            ((ViewGroup) existingParent).removeView(child);
        }
        int insertIndex = Math.min(1, cardContainer.getChildCount());
        cardContainer.addView(child, insertIndex);
    }

    private static PreviewSegment selectBestPreviewSegment(List<PreviewSegment> previews,
                                                           long startEpoch,
                                                           long endEpoch) {
        if (previews == null || previews.isEmpty()) return null;
        PreviewSegment best = null;
        double bestOverlap = -1.0;
        for (PreviewSegment p : previews) {
            if (p == null || p.src == null || p.src.isEmpty()) continue;
            double overlap = Math.min(p.end, (double) endEpoch) - Math.max(p.start, (double) startEpoch);
            if (overlap > bestOverlap) {
                bestOverlap = overlap;
                best = p;
            }
        }
        return bestOverlap > 0.0 ? best : null;
    }

    private void stopExoOnly() {
        if (player != null) {
            try {
                player.stop();
                player.clearMediaItems();
                player.setPlaybackSpeed(1.0f);
            } catch (Throwable ignored) {}
        }
        if (textureView != null) {
            textureView.setAlpha(0f);
            ViewParent parent = textureView.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(textureView);
            }
        }
    }

    private void stopSlideshowOnly() {
        slideshowRunning = false;
        mainHandler.removeCallbacks(slideshowTickRunnable);
        slideshowFrames.clear();
        slideshowIndex = 0;
        if (framePreviewView != null) {
            framePreviewView.setImageDrawable(null);
            ViewParent parent = framePreviewView.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(framePreviewView);
            }
        }
    }

    private void stopMediaPlaybackOnly() {
        stopExoOnly();
        stopSlideshowOnly();
    }

    public synchronized void detach() {
        activeSessionId++;
        stopMediaPlaybackOnly();
        currentCard = null;
        currentEvent = null;
        triedFramesFallback = false;
        triedClipFallback = false;
        activeStartSec = 0L;
        activeEndSec = 0L;
    }

    public synchronized boolean isAttachedTo(FrameLayout cardContainer) {
        return currentCard != null && currentCard == cardContainer;
    }

    public synchronized String getActiveEventId() {
        return (currentEvent != null) ? currentEvent.getId() : null;
    }

    public synchronized void release() {
        detach();
        mainHandler.removeCallbacksAndMessages(null);
        if (player != null) {
            try {
                player.release();
            } catch (Throwable ignored) {}
            player = null;
        }
        textureView = null;
        framePreviewView = null;
        if (frameLoaderExecutor != null) {
            try {
                frameLoaderExecutor.shutdownNow();
            } catch (Throwable ignored) {}
            frameLoaderExecutor = null;
        }
    }
}
