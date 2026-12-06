package dev.portal.heyportal;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * FgTracker — Tracks Google Assistant overlay state and auto-dismisses it after 15s idle
 * (Nest Hub style), with minimal IPC overhead when other apps are in foreground.
 *
 * Optimizations in v1.4.0:
 *   - Recycles every AccessibilityNodeInfo to prevent IPC/pool leaks in 24/7 operation.
 *   - Fast-path ignores clicks and skips getRootInActiveWindow() when Assistant is not active.
 *   - Uses public AudioAttributes (USAGE_ASSISTANT / USAGE_ASSISTANCE_ACCESSIBILITY) in
 *     isAssistantSpeaking() so background media (SmartTube/Spotify) never delays auto-dismiss.
 */
public class FgTracker extends AccessibilityService {
    private static final String TAG = "HeyPortal_Fg";
    private static final String GSA = "com.google.android.googlequicksearchbox";
    public static final String PREFS_NAME = "heyportal_prefs";
    public static final String PREF_AUTO_DISMISS = "auto_dismiss";
    private static final long AUTO_DISMISS_DELAY_MS = 15000L;
    private static final long SPEECH_POSTPONE_MS = 5000L;
    private static final int MAX_SPEECH_POSTPONES = 4;

    static volatile FgTracker instance;
    static volatile String foregroundPackage = "";
    static volatile String foregroundClass = "";
    static volatile boolean voiceInputActive = false;
    private static volatile boolean autoDismissScheduled = false;
    private static volatile boolean dismissedForCurrentSession = false;
    private static volatile int speechPostponeCount = 0;
    private static volatile boolean wasSpeaking = false;

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final Runnable autoDismissRunnable = FgTracker::triggerAutoDismiss;
    private static final ExecutorService powerHintExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "heyportal-screen-hint");
        t.setDaemon(true);
        return t;
    });

    private BroadcastReceiver screenReceiver;

    public static boolean isConnected() {
        return instance != null;
    }

    public static void setEnabled(boolean enabled) {
        if (!enabled) {
            cancelAutoDismiss();
        }
    }

    public static void ensureAccessibilityEnabled(Context ctx) {
        try {
            String serviceName = ctx.getPackageName() + "/" + FgTracker.class.getName();
            String enabledServices = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabledServices == null || !enabledServices.contains(serviceName)) {
                String updated = (enabledServices == null || enabledServices.isEmpty())
                        ? serviceName : enabledServices + ":" + serviceName;
                Settings.Secure.putString(ctx.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
                Settings.Secure.putInt(ctx.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED, 1);
                Log.i(TAG, "Auto-enabled accessibility service: " + serviceName);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not write secure settings from context: " + t.getMessage());
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        registerScreenReceiver();
        Log.i(TAG, "FgTracker accessibility service connected");
    }

    @Override
    public void onDestroy() {
        cancelAutoDismiss();
        unregisterScreenReceiver();
        instance = null;
        super.onDestroy();
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) return;
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                final String cmd;
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    cmd = "POWER_STATE:ON";
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    cmd = "POWER_STATE:OFF";
                } else {
                    return;
                }
                final Context appCtx = context.getApplicationContext();
                powerHintExecutor.execute(() -> DaemonClient.sendCommand(appCtx, cmd));
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        try {
            registerReceiver(screenReceiver, filter);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register screen state receiver", t);
        }
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver == null) return;
        try {
            unregisterReceiver(screenReceiver);
        } catch (Throwable ignored) {}
        screenReceiver = null;
    }

    @Override
    public void onInterrupt() { }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            // Fast-path: ignore clicks in all non-Assistant apps.
            if (GSA.equalsIgnoreCase(foregroundPackage) && autoDismissScheduled) {
                resetAutoDismissTimer();
            }
            return;
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            return;
        }

        CharSequence pkgCs = event.getPackageName();
        CharSequence clsCs = event.getClassName();
        String eventPkg = pkgCs != null ? pkgCs.toString() : null;
        String eventCls = clsCs != null ? clsCs.toString() : null;

        boolean wasTrackingGsa = GSA.equalsIgnoreCase(foregroundPackage)
                || autoDismissScheduled
                || voiceInputActive;

        if (eventPkg != null) {
            if (!eventPkg.equals(foregroundPackage) && eventCls == null) {
                foregroundClass = "";
            }
            foregroundPackage = eventPkg;
        }
        if (eventCls != null) {
            foregroundClass = eventCls;
        }

        // Fast-path: if neither previous nor current window involves GSA and pkg is known,
        // skip the expensive getRootInActiveWindow() IPC call.
        boolean involvesGsa = GSA.equalsIgnoreCase(foregroundPackage) || wasTrackingGsa || eventPkg == null;
        if (!involvesGsa) {
            return;
        }

        updateState();
    }

    private static void refreshForegroundPackageFromRoot() {
        FgTracker svc = instance;
        if (svc == null) return;
        AccessibilityNodeInfo root = null;
        try {
            root = svc.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                String rootPkg = root.getPackageName().toString();
                if (!rootPkg.equals(foregroundPackage)) {
                    foregroundPackage = rootPkg;
                    foregroundClass = "";
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (root != null) {
                try { root.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void updateState() {
        refreshForegroundPackageFromRoot();

        boolean isVoice = checkIsVoice(foregroundPackage, foregroundClass);
        if (isVoice != voiceInputActive) {
            voiceInputActive = isVoice;
            Log.i(TAG, "voiceInputActive=" + voiceInputActive + " (pkg=" + foregroundPackage + " cls=" + foregroundClass + ")");
            if (!voiceInputActive && GSA.equalsIgnoreCase(foregroundPackage)) {
                resetAutoDismissTimer();
            }
        }

        checkAssistantOverlayState();
    }

    public static void onNewVoiceInvocation() {
        dismissedForCurrentSession = false;
        autoDismissScheduled = false;
        speechPostponeCount = 0;
        wasSpeaking = false;
    }

    private static void checkAssistantOverlayState() {
        if (instance == null) return;
        if (GSA.equalsIgnoreCase(foregroundPackage)) {
            scheduleAutoDismiss();
        } else {
            dismissedForCurrentSession = false;
            speechPostponeCount = 0;
            wasSpeaking = false;
            cancelAutoDismiss();
        }
    }

    public static void resetAutoDismissTimer() {
        if (instance == null) return;
        if (!GSA.equalsIgnoreCase(foregroundPackage)) return;
        if (dismissedForCurrentSession) return;
        autoDismissScheduled = false;
        speechPostponeCount = 0;
        wasSpeaking = false;
        mainHandler.removeCallbacks(autoDismissRunnable);
        scheduleAutoDismiss();
    }

    public static void scheduleAutoDismiss() {
        FgTracker svc = instance;
        if (svc == null || dismissedForCurrentSession || autoDismissScheduled) return;

        SharedPreferences sp = svc.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!sp.getBoolean(PREF_AUTO_DISMISS, true)) return;

        autoDismissScheduled = true;
        Log.i(TAG, "scheduleAutoDismiss: armed for " + AUTO_DISMISS_DELAY_MS + "ms");
        mainHandler.removeCallbacks(autoDismissRunnable);
        mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_DELAY_MS);
    }

    public static void cancelAutoDismiss() {
        if (autoDismissScheduled) {
            autoDismissScheduled = false;
            mainHandler.removeCallbacks(autoDismissRunnable);
            Log.i(TAG, "cancelAutoDismiss: disarmed");
        }
    }

    /**
     * Checks whether Google Assistant is actively speaking a TTS reply,
     * without being fooled by background media (SmartTube / Spotify).
     */
    private static boolean isAssistantSpeaking() {
        FgTracker svc = instance;
        if (svc == null) return false;
        AudioManager am = (AudioManager) svc.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                List<AudioPlaybackConfiguration> configs = am.getActivePlaybackConfigurations();
                if (configs == null || configs.isEmpty()) {
                    return false;
                }

                int gsaUid = -1;
                try {
                    gsaUid = svc.getPackageManager().getPackageUid(GSA, 0);
                } catch (Throwable ignored) {}

                for (AudioPlaybackConfiguration cfg : configs) {
                    // 1. Public API check: assistant / accessibility speech usage.
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    boolean isAssistantUsage = attrs != null && (
                            attrs.getUsage() == AudioAttributes.USAGE_ASSISTANT
                                    || attrs.getUsage() == AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                    );

                    // 2. Optional hidden-API check for exact GSA UID + PLAYING state (2).
                    int state = -1;
                    boolean isGsaUid = false;
                    try {
                        Method getPlayerState = cfg.getClass().getDeclaredMethod("getPlayerState");
                        getPlayerState.setAccessible(true);
                        Object stObj = getPlayerState.invoke(cfg);
                        if (stObj instanceof Integer) {
                            state = (Integer) stObj;
                        }
                        if (gsaUid != -1) {
                            Method getClientUid = cfg.getClass().getDeclaredMethod("getClientUid");
                            getClientUid.setAccessible(true);
                            Object uidObj = getClientUid.invoke(cfg);
                            isGsaUid = (uidObj instanceof Integer && ((Integer) uidObj) == gsaUid);
                        }
                    } catch (Throwable ignored) {}

                    if (isGsaUid && state == 2) {
                        return true;
                    }
                    if (isAssistantUsage && (state == -1 || state == 2)) {
                        return true;
                    }
                }
                return false;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static void triggerAutoDismiss() {
        autoDismissScheduled = false;
        FgTracker svc = instance;
        if (svc == null) return;

        refreshForegroundPackageFromRoot();

        boolean stillAssistant = GSA.equalsIgnoreCase(foregroundPackage);
        Log.i(TAG, "triggerAutoDismiss fired! pkg=" + foregroundPackage + " stillAssistant=" + stillAssistant);

        if (!stillAssistant) {
            dismissedForCurrentSession = true;
            Log.i(TAG, "triggerAutoDismiss skipped: foreground is not Assistant (" + foregroundPackage + ")");
            return;
        }

        if (voiceInputActive) {
            Log.i(TAG, "triggerAutoDismiss: voiceInputActive=true, postponing 5s");
            autoDismissScheduled = true;
            mainHandler.postDelayed(autoDismissRunnable, SPEECH_POSTPONE_MS);
            return;
        }

        if (isAssistantSpeaking() && speechPostponeCount < MAX_SPEECH_POSTPONES) {
            speechPostponeCount++;
            wasSpeaking = true;
            Log.i(TAG, "triggerAutoDismiss: assistant speaking (TTS active), postponing 5s ("
                    + speechPostponeCount + "/" + MAX_SPEECH_POSTPONES + ")");
            autoDismissScheduled = true;
            mainHandler.postDelayed(autoDismissRunnable, SPEECH_POSTPONE_MS);
            return;
        }

        if (wasSpeaking) {
            wasSpeaking = false;
            Log.i(TAG, "triggerAutoDismiss: assistant finished speaking, granting 15s reading window");
            autoDismissScheduled = true;
            mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_DELAY_MS);
            return;
        }

        dismissedForCurrentSession = true;
        Log.i(TAG, "Assistant card idle timeout (15s) reached: auto-dismissing via BACK");
        svc.performGlobalAction(GLOBAL_ACTION_BACK);

        mainHandler.postDelayed(() -> {
            FgTracker cur = instance;
            if (cur == null) return;
            refreshForegroundPackageFromRoot();
            if (GSA.equalsIgnoreCase(foregroundPackage)) {
                Log.i(TAG, "Assistant still visible after 1st BACK, sending secondary BACK");
                cur.performGlobalAction(GLOBAL_ACTION_BACK);
            }
        }, 500L);
    }

    private static boolean checkIsVoice(String pkg, String cls) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase();
        String c = cls != null ? cls.toLowerCase() : "";

        if (c.contains("voicesearch")
                || c.contains("speechrecognizer")
                || c.contains("recognizerintent")
                || c.contains("transcription")
                || c.contains("voiceinteraction")) {
            return true;
        }

        if (p.equals(GSA)) {
            return c.contains("intentapi") || c.contains("handsfreeactivity");
        }

        return false;
    }
}
