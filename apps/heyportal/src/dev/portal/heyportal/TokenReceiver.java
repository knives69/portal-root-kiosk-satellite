package dev.portal.heyportal;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Receives the ephemeral per-boot daemon auth token delivered directly
 * over Binder by RootDaemon. Protected by signature permission
 * dev.portal.heyportal.permission.DAEMON_AUTH so no other app can invoke it.
 *
 * Also syncs any user-saved non-default preferences (keyword, autoLaunch, chime)
 * to the daemon upon token receipt so configuration persists across reboots
 * inside standard app SharedPreferences without daemon filesystem I/O.
 */
public class TokenReceiver extends BroadcastReceiver {
    private static final String TAG = "HeyPortal_Auth";
    public static final String ACTION_DAEMON_TOKEN = "dev.portal.heyportal.ACTION_DAEMON_TOKEN";
    public static final String EXTRA_TOKEN = "token";
    private static final String PREFS_NAME = "daemon_auth";
    private static final String KEY_TOKEN = "auth_token";

    public static final String PREF_KEYWORD = "daemon_keyword";
    public static final String PREF_AUTO_LAUNCH = "daemon_auto_launch";
    public static final String PREF_CHIME = "daemon_chime";
    public static final String PREF_SLEEP_MGMT = "daemon_sleep_mgmt";
    public static final String DEFAULT_KEYWORD = "HEY_PORTAL_FB";

    private static volatile String sCachedToken = "";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_DAEMON_TOKEN.equals(intent.getAction())) {
            return;
        }
        String token = intent.getStringExtra(EXTRA_TOKEN);
        if (token != null && token.length() >= 32) {
            boolean isNewToken = !token.equals(getToken(context));
            saveToken(context, token);
            Log.i(TAG, "Received daemon auth token via Binder (" + token.length() + " chars)");
            if (isNewToken) {
                syncSavedPrefsIfNeeded(context);
            }
        }
    }

    private void syncSavedPrefsIfNeeded(Context context) {
        SharedPreferences sp = context.getSharedPreferences(FgTracker.PREFS_NAME, Context.MODE_PRIVATE);
        final String savedKw = sp.getString(PREF_KEYWORD, DEFAULT_KEYWORD);
        final boolean savedAutoLaunch = sp.getBoolean(PREF_AUTO_LAUNCH, true);
        final boolean savedChime = sp.getBoolean(PREF_CHIME, true);
        final boolean savedSleepMgmt = sp.getBoolean(PREF_SLEEP_MGMT, true);

        boolean needsSync = !DEFAULT_KEYWORD.equals(savedKw) || !savedAutoLaunch || !savedChime || !savedSleepMgmt;
        if (!needsSync) {
            return;
        }

        final Context appCtx = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                // Allow initial daemon enrollment to complete before applying overrides.
                Thread.sleep(1000L);
                if (!savedAutoLaunch) {
                    DaemonClient.sendCommand(appCtx, "SET_AUTO_LAUNCH:false");
                }
                if (!savedChime) {
                    DaemonClient.sendCommand(appCtx, "SET_CHIME:false");
                }
                if (!savedSleepMgmt) {
                    DaemonClient.sendCommand(appCtx, "SET_SLEEP_MGMT:false");
                }
                if (!DEFAULT_KEYWORD.equals(savedKw)) {
                    DaemonClient.sendCommand(appCtx, "SET_KEYWORD:" + savedKw);
                }
                Log.i(TAG, "Synced saved preferences to daemon (kw=" + savedKw
                        + " autoLaunch=" + savedAutoLaunch + " chime=" + savedChime
                        + " sleepMgmt=" + savedSleepMgmt + ")");
            } catch (Throwable t) {
                Log.w(TAG, "Failed to sync saved preferences to daemon", t);
            } finally {
                pr.finish();
            }
        }, "heyportal-pref-sync").start();
    }

    public static void saveToken(Context context, String token) {
        sCachedToken = token;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TOKEN, token)
                .commit();
    }

    public static String getToken(Context context) {
        String cached = sCachedToken;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        String stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_TOKEN, "");
        sCachedToken = stored;
        return stored;
    }
}
