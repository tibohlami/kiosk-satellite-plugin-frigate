// SPDX-License-Identifier: Apache-2.0
package io.github.tibohlami.ksplugins.frigate.model;

import java.util.Locale;

/**
 * Snapshot of Frigate's top-level {@code birdseye} configuration from {@code /api/config}.
 */
public final class BirdseyeInfo {

    public static final String CAMERA_NAME = "birdseye";
    public static final BirdseyeInfo DISABLED = new BirdseyeInfo(false, false, 1280, 720, "objects");

    private final boolean enabled;
    private final boolean restream;
    private final int width;
    private final int height;
    private final String mode;

    public BirdseyeInfo(boolean enabled, boolean restream, int width, int height, String mode) {
        this.enabled = enabled;
        this.restream = restream;
        this.width = width > 0 ? width : 1280;
        this.height = height > 0 ? height : 720;
        String cleanMode = (mode != null) ? mode.trim().toLowerCase(Locale.ROOT) : "";
        this.mode = cleanMode.isEmpty() ? "objects" : cleanMode;
    }

    public static boolean isBirdseyeCamera(String cameraName) {
        return cameraName != null && CAMERA_NAME.equalsIgnoreCase(cameraName.trim());
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isRestream() {
        return restream;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public String getMode() {
        return mode;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof BirdseyeInfo)) return false;
        BirdseyeInfo that = (BirdseyeInfo) o;
        return enabled == that.enabled
                && restream == that.restream
                && width == that.width
                && height == that.height
                && mode.equals(that.mode);
    }

    @Override
    public int hashCode() {
        int result = (enabled ? 1 : 0);
        result = 31 * result + (restream ? 1 : 0);
        result = 31 * result + width;
        result = 31 * result + height;
        result = 31 * result + mode.hashCode();
        return result;
    }

    @Override
    public String toString() {
        return "BirdseyeInfo{enabled=" + enabled + ", restream=" + restream
                + ", size=" + width + "x" + height + ", mode='" + mode + "'}";
    }
}
