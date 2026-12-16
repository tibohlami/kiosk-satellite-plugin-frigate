package io.github.tibohlami.ksplugins.frigate.api;

import io.github.tibohlami.ksplugins.frigate.config.FrigateConfig;
import me.jxl.kiosk.plugins.PluginHost;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

/**
 * Shared HTTP/TLS connection helper applying optional untrusted-certificate
 * acceptance strictly to connections opened by this plugin when enabled in config.
 */
public final class FrigateHttpHelper {

    private static volatile SSLSocketFactory trustAllSocketFactory;

    private static final HostnameVerifier TRUST_ALL_HOSTNAMES = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    private FrigateHttpHelper() {}

    public static HttpURLConnection openConnection(URL url, FrigateConfig config) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        applyTls(conn, config);
        return conn;
    }

    public static void applyTls(HttpURLConnection conn, FrigateConfig config) {
        if (conn instanceof HttpsURLConnection && config != null && config.isAllowInsecureSsl()) {
            if (isConfiguredFrigateHost(conn.getURL(), config)) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                SSLSocketFactory sf = getTrustAllSocketFactory();
                if (sf != null) {
                    https.setSSLSocketFactory(sf);
                }
                https.setHostnameVerifier(TRUST_ALL_HOSTNAMES);
            }
        }
    }

    public static boolean isConfiguredFrigateHost(URL targetUrl, FrigateConfig config) {
        if (targetUrl == null || config == null || config.getFrigateUrl() == null) return false;
        try {
            String targetHost = targetUrl.getHost();
            String frigateHost = new URL(config.getFrigateUrl()).getHost();
            return targetHost != null && targetHost.equalsIgnoreCase(frigateHost);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Socket openSocket(String host, int port, boolean useTls, boolean allowInsecure, String frigateHost, int timeoutMs) throws IOException {
        if (!useTls) {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            return plain;
        }
        boolean trustThisHost = allowInsecure && frigateHost != null && frigateHost.equalsIgnoreCase(host);
        SSLSocketFactory sf = trustThisHost
                ? getTrustAllSocketFactory()
                : (SSLSocketFactory) SSLSocketFactory.getDefault();
        if (sf == null) {
            throw new IOException("TLS socket factory unavailable");
        }
        SSLSocket sslSocket = (SSLSocket) sf.createSocket();
        sslSocket.connect(new InetSocketAddress(host, port), timeoutMs);
        sslSocket.startHandshake();
        if (!trustThisHost) {
            HostnameVerifier defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
            if (defaultVerifier != null && !defaultVerifier.verify(host, sslSocket.getSession())) {
                try { sslSocket.close(); } catch (IOException ignored) {}
                throw new IOException("Hostname verification failed for " + host);
            }
        }
        return sslSocket;
    }

    public static Socket openSocket(String host, int port, boolean useTls, boolean allowInsecure, int timeoutMs) throws IOException {
        return openSocket(host, port, useTls, allowInsecure, null, timeoutMs);
    }

    public static Map<String, String> buildAuthHeaders(FrigateConfig config) {
        return buildAuthHeaders(config != null ? config.getAuthToken() : null);
    }

    public static Map<String, String> buildAuthHeaders(String token) {
        Map<String, String> headers = new HashMap<>();
        if (token == null) return headers;
        String trimmed = token.trim();
        if (trimmed.isEmpty()) return headers;
        if (trimmed.startsWith("Bearer ") || trimmed.startsWith("Basic ")) {
            headers.put("Authorization", trimmed);
        } else {
            headers.put("Authorization", "Bearer " + trimmed);
            headers.put("Cookie", "frigate_token=" + trimmed);
        }
        return headers;
    }

    public static void applyAuthHeaders(HttpURLConnection conn, FrigateConfig config) {
        applyAuthHeaders(conn, config != null ? config.getAuthToken() : null);
    }

    public static void applyAuthHeaders(HttpURLConnection conn, String token) {
        if (conn == null) return;
        for (Map.Entry<String, String> entry : buildAuthHeaders(token).entrySet()) {
            conn.setRequestProperty(entry.getKey(), entry.getValue());
        }
    }

    public static SSLSocketFactory getTrustAllSocketFactory() {
        SSLSocketFactory existing = trustAllSocketFactory;
        if (existing != null) {
            return existing;
        }
        synchronized (FrigateHttpHelper.class) {
            if (trustAllSocketFactory != null) {
                return trustAllSocketFactory;
            }
            try {
                TrustManager[] trustAll = new TrustManager[]{
                        new X509TrustManager() {
                            @Override
                            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                            @Override
                            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                            @Override
                            public X509Certificate[] getAcceptedIssuers() {
                                return new X509Certificate[0];
                            }
                        }
                };
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, trustAll, new SecureRandom());
                trustAllSocketFactory = sc.getSocketFactory();
                return trustAllSocketFactory;
            } catch (Exception e) {
                return null;
            }
        }
    }

    public static String getUrlPath(String urlString) {
        if (urlString == null) return "";
        try {
            URL url = new URL(urlString);
            String file = url.getFile();
            return (file != null && !file.isEmpty()) ? file : url.getPath();
        } catch (Throwable t) {
            return urlString;
        }
    }

    public static String[] getSupportedTlsProtocols() {
        try {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, null, null);
            String[] protocols = sc.getSupportedSSLParameters().getProtocols();
            return protocols != null ? protocols : new String[0];
        } catch (Throwable ignored) {
            return new String[0];
        }
    }

    public static boolean isTls13Supported() {
        for (String protocol : getSupportedTlsProtocols()) {
            if ("TLSv1.3".equalsIgnoreCase(protocol)) {
                return true;
            }
        }
        return false;
    }

    public static String formatThrowableChain(Throwable error) {
        if (error == null) return "null";
        StringBuilder sb = new StringBuilder();
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (depth > 0) sb.append(" -> ");
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.trim().isEmpty()) {
                sb.append(": ").append(msg.trim());
            }
            cur = cur.getCause();
            depth++;
        }
        return sb.toString();
    }

    public static void logConnectionFailureDebug(PluginHost host, FrigateConfig config,
                                                 String operation, String urlString, Throwable error) {
        if (config == null || !config.isDebugLogging()) return;
        String path = getUrlPath(urlString);
        String scheme = "";
        try {
            URL u = new URL(urlString);
            scheme = u.getProtocol();
        } catch (Throwable ignored) {}
        boolean isHttps = "https".equalsIgnoreCase(scheme);
        StringBuilder sb = new StringBuilder();
        sb.append("Frigate: [CONN] ").append(operation).append(" ").append(path)
                .append(" failed: ").append(formatThrowableChain(error));
        if (isHttps) {
            String[] protocols = getSupportedTlsProtocols();
            sb.append(" | androidSdk=").append(android.os.Build.VERSION.SDK_INT)
                    .append(" (").append(android.os.Build.VERSION.RELEASE).append(")")
                    .append(" allowInsecureSsl=").append(config.isAllowInsecureSsl())
                    .append(" tls13Supported=").append(isTls13Supported())
                    .append(" supportedTls=").append(Arrays.toString(protocols));
        }
        logDebug(host, config, sb.toString());
    }

    public static void logDebug(PluginHost host, FrigateConfig config, String message) {
        if (config != null && config.isDebugLogging()) {
            if (host != null) {
                host.log(message);
            }
            android.util.Log.d("FrigatePlugin", message);
        }
    }

    public static void logApiDebug(PluginHost host, FrigateConfig config, String method, String urlString, long responseSize) {
        String path = getUrlPath(urlString);
        logDebug(host, config, "Frigate: [API] " + method + " " + path + " (" + responseSize + " bytes)");
    }

    public static void logImageDebug(PluginHost host, FrigateConfig config, String method, String urlString, long responseSize) {
        String path = getUrlPath(urlString);
        logDebug(host, config, "Frigate: [IMAGE] " + method + " " + path + " (" + responseSize + " bytes)");
    }

    public static void logClipDebug(PluginHost host, FrigateConfig config, String method, String urlString, long responseSize) {
        String path = getUrlPath(urlString);
        logDebug(host, config, "Frigate: [CLIP] " + method + " " + path + " (" + responseSize + " bytes)");
    }
}
