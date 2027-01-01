package io.github.tibohlami.ksplugins.frigate.model;

/**
 * Model representing a Frigate camera discovered via /api/config or /api/stats.
 */
public class FrigateCamera {

    private final String name;
    private final String friendlyName;
    private final double cameraFps;
    private final double detectionFps;
    private final boolean enabled;

    public FrigateCamera(String name, String friendlyName, double cameraFps, double detectionFps, boolean enabled) {
        this.name = name;
        String trimmedFriendly = friendlyName != null ? friendlyName.trim() : "";
        this.friendlyName = !trimmedFriendly.isEmpty() ? trimmedFriendly : formatName(name);
        this.cameraFps = cameraFps;
        this.detectionFps = detectionFps;
        this.enabled = enabled;
    }

    public static String formatName(String rawName) {
        if (rawName == null) return "";
        String spaced = rawName.replace('_', ' ')
                .replace('-', ' ')
                .trim();
        if (spaced.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(spaced.length());
        boolean capitalizeNext = true;
        for (int i = 0; i < spaced.length(); i++) {
            char c = spaced.charAt(i);
            if (Character.isWhitespace(c)) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') {
                    sb.append(' ');
                }
                capitalizeNext = true;
            } else if (capitalizeNext) {
                sb.append(Character.toUpperCase(c));
                capitalizeNext = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    public String getName() { return name; }
    public String getFriendlyName() { return friendlyName; }
    public double getCameraFps() { return cameraFps; }
    public double getDetectionFps() { return detectionFps; }
    public boolean isEnabled() { return enabled; }

    @Override
    public String toString() {
        return friendlyName;
    }
}
