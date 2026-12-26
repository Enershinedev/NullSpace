package com.mirage.vpn.adaptive;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

/**
 * Independent protected-UID probe client running in the test APK (`com.mirage.vpn.isolated.test`).
 *
 * Written in pure Java with zero Kotlin stdlib or target-app class dependencies so it executes
 * cleanly in its own `com.mirage.vpn.isolated.test` process under the test APK UID
 * (`Process.myUid() != targetAppUid && != SHELL_UID`).
 */
public final class ProtectedUidProbeService extends Service {

    public static final String ISOLATED_TARGET_PACKAGE = "com.mirage.vpn.isolated";

    public static final int MSG_WHOAMI = 1;
    public static final int MSG_PROBE_DIRECT = 2;
    public static final int MSG_PROBE_VPN = 3;

    public static final String EXTRA_URL = "probe_url";
    public static final String EXTRA_EXPECTED_STATUS = "probe_expected_status";
    public static final String EXTRA_EXPECTED_TOKEN = "probe_expected_token";
    public static final String EXTRA_TIMEOUT_MS = "probe_timeout_ms";

    public static final String EXTRA_CLIENT_UID = "client_uid";
    public static final String EXTRA_PACKAGE_NAME = "package_name";
    public static final String EXTRA_AUTHORIZED = "authorized";
    public static final String EXTRA_NETWORK_FOUND = "network_found";
    public static final String EXTRA_VIA_VPN = "via_vpn";
    public static final String EXTRA_SUCCEEDED = "succeeded";
    public static final String EXTRA_STATUS_CODE = "status_code";
    public static final String EXTRA_ELAPSED_MS = "elapsed_ms";
    public static final String EXTRA_ERROR_CODE = "error_code";

    private final ExecutorService probeExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "protected-uid-probe");
        t.setDaemon(true);
        return t;
    });

    private final Messenger messenger = new Messenger(new Handler(Looper.getMainLooper()) {
        @Override
        public void handleMessage(Message msg) {
            final Messenger replyTo = msg.replyTo;
            if (replyTo == null) return;
            final int callingUid = msg.sendingUid;
            final int isolatedTargetUid = resolveIsolatedTargetUid();
            if (isolatedTargetUid <= 0 || callingUid != isolatedTargetUid) {
                Bundle denied = new Bundle();
                denied.putInt(EXTRA_CLIENT_UID, Process.myUid());
                denied.putBoolean(EXTRA_AUTHORIZED, false);
                denied.putBoolean(EXTRA_SUCCEEDED, false);
                denied.putString(EXTRA_ERROR_CODE, "UNAUTHORIZED_CALLER");
                sendReply(replyTo, msg.what, denied);
                return;
            }
            final int what = msg.what;
            final Bundle reqData = msg.getData() != null ? new Bundle(msg.getData()) : new Bundle();
            probeExecutor.execute(() -> {
                Bundle result;
                if (what == MSG_WHOAMI) {
                    result = new Bundle();
                    result.putInt(EXTRA_CLIENT_UID, Process.myUid());
                    result.putString(EXTRA_PACKAGE_NAME, getPackageName());
                    result.putBoolean(EXTRA_AUTHORIZED, true);
                    result.putBoolean(EXTRA_SUCCEEDED, true);
                } else if (what == MSG_PROBE_DIRECT) {
                    result = executeDirectProbe(reqData);
                } else if (what == MSG_PROBE_VPN) {
                    result = executeVpnProbe(reqData);
                } else {
                    result = new Bundle();
                    result.putInt(EXTRA_CLIENT_UID, Process.myUid());
                    result.putBoolean(EXTRA_AUTHORIZED, true);
                    result.putBoolean(EXTRA_SUCCEEDED, false);
                    result.putString(EXTRA_ERROR_CODE, "UNKNOWN_MSG");
                }
                sendReply(replyTo, what, result);
            });
        }
    });

    @Override
    public IBinder onBind(Intent intent) {
        return messenger.getBinder();
    }

    @Override
    public void onDestroy() {
        probeExecutor.shutdownNow();
        super.onDestroy();
    }

    private int resolveIsolatedTargetUid() {
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(ISOLATED_TARGET_PACKAGE, 0);
            return info.uid;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void sendReply(Messenger replyTo, int what, Bundle data) {
        try {
            Message reply = Message.obtain(null, what);
            reply.setData(data);
            replyTo.send(reply);
        } catch (Throwable ignored) {
        }
    }

    private static URL parseHttpsUrl(String rawUrl) {
        if (rawUrl == null) return null;
        try {
            URI uri = new URI(rawUrl.trim());
            if (!"https".equals(uri.getScheme())) return null;
            if (uri.getHost() == null || uri.getHost().isEmpty()) return null;
            if (uri.getUserInfo() != null || uri.getFragment() != null) return null;
            return uri.toURL();
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    private static Network findNonVpnInternetNetwork(ConnectivityManager cm) {
        Network active = cm.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                return active;
            }
        }
        Network[] all = cm.getAllNetworks();
        if (all != null) {
            for (Network net : all) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                if (caps != null
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    return net;
                }
            }
        }
        return null;
    }

    private Bundle executeDirectProbe(Bundle args) {
        URL url = parseHttpsUrl(args.getString(EXTRA_URL));
        int expectedStatus = args.getInt(EXTRA_EXPECTED_STATUS, 204);
        String expectedToken = args.getString(EXTRA_EXPECTED_TOKEN, "");
        int timeoutMs = Math.max(500, Math.min(10_000, args.getInt(EXTRA_TIMEOUT_MS, 2_500)));

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network physicalNet = cm != null ? findNonVpnInternetNetwork(cm) : null;
        if (url == null) {
            return errorBundle(physicalNet != null, false, "INVALID_URL");
        }
        if (physicalNet == null) {
            return errorBundle(false, false, "NO_PHYSICAL_NETWORK");
        }
        return executeHttpsOnNetwork(physicalNet, url, expectedStatus, expectedToken, timeoutMs, false);
    }

    private Bundle executeVpnProbe(Bundle args) {
        URL url = parseHttpsUrl(args.getString(EXTRA_URL));
        int expectedStatus = args.getInt(EXTRA_EXPECTED_STATUS, 204);
        String expectedToken = args.getString(EXTRA_EXPECTED_TOKEN, "");
        int timeoutMs = Math.max(500, Math.min(10_000, args.getInt(EXTRA_TIMEOUT_MS, 3_500)));

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network activeNet = cm != null ? cm.getActiveNetwork() : null;
        NetworkCapabilities caps = (cm != null && activeNet != null) ? cm.getNetworkCapabilities(activeNet) : null;
        boolean activeIsVpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        if (url == null) {
            return errorBundle(activeIsVpn, activeIsVpn, "INVALID_URL");
        }
        if (activeNet == null || !activeIsVpn) {
            return errorBundle(false, false, "NO_ACTIVE_VPN_NETWORK");
        }
        return executeHttpsOnNetwork(activeNet, url, expectedStatus, expectedToken, timeoutMs, true);
    }

    private static Bundle errorBundle(boolean networkFound, boolean viaVpn, String errorCode) {
        Bundle b = new Bundle();
        b.putInt(EXTRA_CLIENT_UID, Process.myUid());
        b.putBoolean(EXTRA_AUTHORIZED, true);
        b.putBoolean(EXTRA_NETWORK_FOUND, networkFound);
        b.putBoolean(EXTRA_VIA_VPN, viaVpn);
        b.putBoolean(EXTRA_SUCCEEDED, false);
        b.putInt(EXTRA_STATUS_CODE, -1);
        b.putLong(EXTRA_ELAPSED_MS, 0L);
        b.putString(EXTRA_ERROR_CODE, errorCode);
        return b;
    }

    private static Bundle executeHttpsOnNetwork(
        Network network,
        URL url,
        int expectedStatus,
        String expectedToken,
        int timeoutMs,
        boolean viaVpn
    ) {
        long startMs = SystemClock.elapsedRealtime();
        int statusCode = -1;
        boolean bodyMatched = expectedToken == null || expectedToken.isEmpty();
        String errorCode = "";
        boolean succeeded = false;
        HttpsURLConnection conn = null;
        try {
            conn = (HttpsURLConnection) network.openConnection(url);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Connection", "close");
            statusCode = conn.getResponseCode();
            if (expectedToken != null && !expectedToken.isEmpty()) {
                InputStream stream = (statusCode >= 200 && statusCode <= 399)
                    ? conn.getInputStream()
                    : conn.getErrorStream();
                String body = "";
                if (stream != null) {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                        char[] buf = new char[4096];
                        int read = reader.read(buf);
                        if (read > 0) body = new String(buf, 0, read);
                    }
                }
                bodyMatched = body.contains(expectedToken);
            }
            succeeded = (statusCode == expectedStatus) && bodyMatched;
            if (!succeeded) {
                errorCode = (statusCode != expectedStatus) ? ("STATUS_" + statusCode) : "TOKEN_MISMATCH";
            }
        } catch (Throwable err) {
            errorCode = err.getClass().getSimpleName();
            succeeded = false;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
        long elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - startMs);
        Bundle b = new Bundle();
        b.putInt(EXTRA_CLIENT_UID, Process.myUid());
        b.putBoolean(EXTRA_AUTHORIZED, true);
        b.putBoolean(EXTRA_NETWORK_FOUND, true);
        b.putBoolean(EXTRA_VIA_VPN, viaVpn);
        b.putBoolean(EXTRA_SUCCEEDED, succeeded);
        b.putInt(EXTRA_STATUS_CODE, statusCode);
        b.putLong(EXTRA_ELAPSED_MS, elapsedMs);
        b.putString(EXTRA_ERROR_CODE, errorCode);
        return b;
    }
}
