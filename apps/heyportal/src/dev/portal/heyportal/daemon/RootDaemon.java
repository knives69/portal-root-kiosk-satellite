package dev.portal.heyportal.daemon;

import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import dev.portal.heyportal.binder.AudioServiceHelper;
import dev.portal.heyportal.binder.PowerPerfHelper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * RootDaemon — Privileged background service executing as UID 0 (v1.5.0).
 * Controls Meta's audiomanager wake-word recognition 24/7 and manages
 * simulated deep sleep (5/8 cores isolated + 1036MHz cap) via vendor.perfservice
 * when display is OFF, with instant wake (<50ms) on screen ON or wake-word.
 */
public final class RootDaemon {
    private static final String TAG = "HeyPortal_Daemon";
    private static final String VERSION = "1.5.2";
    public static final int PORT = 45454;
    public static final String BANNER = "HEYPORTAL_DAEMON v2 AUTH_REQUIRED";

    private static final int MAX_MEM_LOG_LINES = 40;
    private static final int MAX_LINE_BYTES = 512;

    private static final long WAKE_COOLDOWN_MS = 2500L;
    private static final long TOKEN_PUSH_COOLDOWN_MS = 1000L;
    private static final int CLIENT_TIMEOUT_MS = 3000;
    private static final long WATCHDOG_INTERVAL_MS = 300_000L; // 5 minutes (linkToDeath is instant)
    private static final long POWER_POLL_INTERVAL_MS = 10_000L; // 10s Binder IPowerManager check (0 forks)
    private static final long SLEEP_GRACE_MS = 15_000L; // Wait 15s after screen OFF before deep sleep
    private static final long AUTH_FAIL_DELAY_MS = 250L;

    private static final String APP_PKG = "dev.portal.heyportal";
    private static final String GSA_PKG = "com.google.android.googlequicksearchbox";
    private static final String TOKEN_ACTION = "dev.portal.heyportal.ACTION_DAEMON_TOKEN";
    private static final String TOKEN_RECEIVER = "dev.portal.heyportal.TokenReceiver";
    private static final String WAKE_ACTION = "dev.portal.heyportal.ACTION_WAKE_DETECTED";
    private static final String WAKE_RECEIVER = "dev.portal.heyportal.WakeReceiver";
    private static final String TOKEN_PERM = "dev.portal.heyportal.permission.DAEMON_AUTH";
    private static final String ACTION_STOP_DREAMING = "com.facebook.alohaapps.superframe.STOP_DREAMING";

    private static final Set<String> ALLOWED_KEYWORDS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("HEY_PORTAL_FB", "HEY_FACEBOOK", "ALEXA"))
    );

    private static final String AUTH_TOKEN = generateTokenHex();
    private static final LinkedList<String> RECENT_LOGS = new LinkedList<>();
    private static final ExecutorService CLIENT_POOL = Executors.newFixedThreadPool(4);
    private static final ExecutorService WAKE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "heyportal-wake");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService POWER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "heyportal-power-ops");
        t.setDaemon(true);
        return t;
    });

    private static volatile boolean running = true;
    private static volatile boolean enrolled = false;
    private static volatile boolean userStopped = false;
    private static volatile boolean recovering = false;
    private static volatile int activeEnrollId = -1;
    private static volatile String targetKeyword = "HEY_PORTAL_FB";
    private static volatile boolean autoLaunch = true;
    private static volatile boolean chimeEnabled = true;
    private static volatile boolean sleepMgmtEnabled = true;
    private static volatile boolean inDeepSleep = false;
    private static volatile boolean deepSleepAssist = false;
    private static volatile int lowLoadTicks = 0;
    private static volatile int lastPerfHandle = -1;
    private static volatile long screenOffSinceMs = 0L;

    private static final int ASSIST_UP_BUSY_PCT = 85;
    private static final int ASSIST_DOWN_BUSY_PCT = 55;

    private static final AtomicInteger detectionCount = new AtomicInteger(0);
    private static volatile String lastKeyword = "";
    private static volatile float lastConfidence = 0.0f;
    private static volatile long lastDetectedMs = 0;
    private static volatile long lastTriggeredMs = 0;
    private static volatile String lastError = "";
    private static volatile long lastTokenPushMs = 0;

    private static final Object WAKE_LOCK_OBJ = new Object();
    private static final Object POWER_LOCK_OBJ = new Object();

    private static IBinder audioMgrBinder;
    private static IBinder audioServiceBinder;
    private static Object cachedIam;
    private static Method cachedBroadcastMethod;
    private static Method cachedStartActivityAsUserMethod;

    private static final IBinder.DeathRecipient AUDIO_DEATH_RECIPIENT = () -> {
        Log.w(TAG, "audiomanager binder died! Scheduling automatic re-enrollment.");
        appendLog("AUDIO_SERVICE_DIED: scheduling recovery");
        synchronized (RootDaemon.class) {
            enrolled = false;
            activeEnrollId = -1;
            audioServiceBinder = null;
            audioMgrBinder = null;
            lastError = "audiomanager binderDied";
        }
        if (!userStopped) {
            triggerRecoveryAsync();
        }
    };

    public static void main(String[] args) {
        System.setProperty("java.net.preferIPv4Stack", "true");

        int uid = Process.myUid();
        int pid = Process.myPid();
        System.out.println("[RootDaemon] v" + VERSION + " starting. PID=" + pid + " UID=" + uid);
        Log.i(TAG, "RootDaemon v" + VERSION + " starting. PID=" + pid + " UID=" + uid);

        // Restore normal CPU profile on unexpected daemon shutdown.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (inDeepSleep) {
                PowerPerfHelper.applyNormalProfile();
            }
        }));

        // 1. Open authenticated TCP server immediately.
        Thread serverThread = new Thread(RootDaemon::startControlServer, "heyportal-tcp");
        serverThread.setDaemon(false);
        serverThread.start();

        // 2. Push ephemeral token to dev.portal.heyportal via Binder.
        deliverTokenViaBinder();

        // 3. Enroll single keyword with fallback, plus DSP watchdog and IPowerManager sleep manager.
        enrollWithFallback();
        startWatchdogThread();
        startPowerManagerThread();

        try {
            serverThread.join();
        } catch (InterruptedException ignored) {}
    }

    private static void startPowerManagerThread() {
        Thread pm = new Thread(() -> {
            int normalVerifyTicks = 0;
            while (running) {
                try {
                    Thread.sleep(POWER_POLL_INTERVAL_MS);
                    normalVerifyTicks++;
                    evaluatePowerState(normalVerifyTicks % 6 == 0); // Check min_cpus drift every ~60s
                } catch (InterruptedException ignored) {
                } catch (Throwable t) {
                    Log.w(TAG, "Power manager tick error", t);
                }
            }
        }, "heyportal-power");
        pm.setDaemon(true);
        pm.start();
    }

    private static void evaluatePowerState(boolean verifyNormalFloor) {
        synchronized (POWER_LOCK_OBJ) {
            boolean interactive = PowerPerfHelper.isInteractive();
            if (!sleepMgmtEnabled) {
                screenOffSinceMs = 0L;
                if (inDeepSleep) {
                    applyNormalLocked("sleep_disabled");
                } else if (verifyNormalFloor && PowerPerfHelper.readBigMinCpus() > 0) {
                    applyNormalLocked("restore_min0");
                }
                return;
            }

            if (interactive) {
                screenOffSinceMs = 0L;
                lowLoadTicks = 0;
                if (inDeepSleep) {
                    applyNormalLocked("interactive_poll");
                } else if (verifyNormalFloor && PowerPerfHelper.readBigMinCpus() > 0) {
                    applyNormalLocked("restore_min0");
                }
            } else {
                long now = System.currentTimeMillis();
                if (screenOffSinceMs == 0L) {
                    screenOffSinceMs = now;
                    return;
                }
                if (!inDeepSleep) {
                    if (now - screenOffSinceMs >= SLEEP_GRACE_MS) {
                        applyDeepSleepLocked("screen_off_grace", false);
                    }
                    return;
                }

                // Asymmetric hysteresis while in deep sleep:
                // fast scale-up (1 tick <=10s @ >=85%) to unlock 1 BIG @ 1344MHz,
                // conservative scale-down (2 ticks = 20s @ <=55%) back to 0 BIG.
                int avgBusy = PowerPerfHelper.readLittleAvgBusyPct();
                if (!deepSleepAssist) {
                    if (avgBusy >= ASSIST_UP_BUSY_PCT) {
                        lowLoadTicks = 0;
                        applyDeepSleepLocked("presence_load_" + avgBusy + "pct", true);
                        return;
                    }
                } else {
                    if (avgBusy >= 0 && avgBusy <= ASSIST_DOWN_BUSY_PCT) {
                        lowLoadTicks++;
                        if (lowLoadTicks >= 2) {
                            lowLoadTicks = 0;
                            applyDeepSleepLocked("idle_return_" + avgBusy + "pct", false);
                            return;
                        }
                    } else {
                        lowLoadTicks = 0;
                    }
                }

                int expectedBigMax = deepSleepAssist ? 1 : 0;
                if (verifyNormalFloor && PowerPerfHelper.readBigMaxCpus() != expectedBigMax) {
                    applyDeepSleepLocked("reassert_sleep", deepSleepAssist);
                }
            }
        }
    }

    private static void onScreenStateHint(boolean screenOn) {
        if (screenOn) {
            ensureAwakeImmediately("screen_on_event");
            return;
        }
        synchronized (POWER_LOCK_OBJ) {
            if (sleepMgmtEnabled && screenOffSinceMs == 0L) {
                screenOffSinceMs = System.currentTimeMillis();
            }
        }
    }

    /**
     * Unlocks all 8 cores and max frequencies immediately (<1ms), then applies and verifies
     * the normal KSM/BIG-min=0 floor after perfd's reset (plus a 2.5s post-boost check so
     * Android's 2s launch boost never leaves min_cpus stuck at 2).
     *
     * @return true if the daemon was in deep sleep and just released the sleep cap.
     */
    private static boolean ensureAwakeImmediately(String reason) {
        final boolean neededWake;
        synchronized (POWER_LOCK_OBJ) {
            screenOffSinceMs = 0L;
            lowLoadTicks = 0;
            neededWake = inDeepSleep;
            if (neededWake) {
                PowerPerfHelper.releaseActiveLockNow();
                inDeepSleep = false;
                deepSleepAssist = false;
            }
        }
        if (neededWake) {
            Log.i(TAG, "Unlocked all 8 cores immediately (" + reason + ")");
            appendLog("POWER: AWAKE_NORMAL (" + reason + ")");
            POWER_EXECUTOR.execute(() -> restoreNormalAndVerify(reason));
        }
        return neededWake;
    }

    private static void restoreNormalAndVerify(String reason) {
        try {
            Thread.sleep(200L);
        } catch (InterruptedException ignored) {}
        synchronized (POWER_LOCK_OBJ) {
            if (inDeepSleep) return;
            int h = PowerPerfHelper.applyNormalProfileAfterRelease();
            if (h >= 0) {
                lastPerfHandle = h;
            }
        }
        // Re-verify after 2.5s (past Qualcomm's 2s App Launch / Screen-On boost window).
        try {
            Thread.sleep(2500L);
        } catch (InterruptedException ignored) {}
        synchronized (POWER_LOCK_OBJ) {
            if (inDeepSleep) return;
            int minNow = PowerPerfHelper.readBigMinCpus();
            if (minNow > 0) {
                int h = PowerPerfHelper.applyNormalProfile();
                if (h >= 0) {
                    lastPerfHandle = h;
                }
                Log.i(TAG, "Post-wake min_cpus check (" + reason + "): was=" + minNow
                        + " -> reapplied handle=" + h + " [" + PowerPerfHelper.readbackSummary() + "]");
            } else {
                Log.i(TAG, "Post-wake verify OK (" + reason + "): [" + PowerPerfHelper.readbackSummary() + "]");
            }
        }
    }

    private static void applyDeepSleepLocked(String reason, boolean assistOneBig) {
        int h = assistOneBig
                ? PowerPerfHelper.applyDeepSleepAssistProfile()
                : PowerPerfHelper.applyDeepSleepProfile();
        if (h >= 0) {
            inDeepSleep = true;
            deepSleepAssist = assistOneBig;
            lastPerfHandle = h;
            try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
            String rb = PowerPerfHelper.readbackSummary();
            String mode = assistOneBig ? "DEEP_SLEEP_ASSIST (1B@1344/4L@1036)" : "DEEP_SLEEP (0B/4L@1036)";
            Log.i(TAG, "Entered " + mode + " (" + reason + ", handle=" + h + ") [" + rb + "]");
            appendLog("POWER: " + mode + " (" + reason + ")");
        }
    }

    private static void applyNormalLocked(String reason) {
        int h = PowerPerfHelper.applyNormalProfile();
        if (h >= 0) {
            boolean wasSleep = inDeepSleep;
            inDeepSleep = false;
            deepSleepAssist = false;
            lastPerfHandle = h;
            try { Thread.sleep(150L); } catch (InterruptedException ignored) {}
            String rb = PowerPerfHelper.readbackSummary();
            if (wasSleep) {
                Log.i(TAG, "Restored AWAKE normal profile (" + reason + ", handle=" + h + ") [" + rb + "]");
                appendLog("POWER: AWAKE_NORMAL (" + reason + ")");
            } else {
                Log.i(TAG, "Re-applied normal perf floor (" + reason + ", handle=" + h + ") [" + rb + "]");
            }
        }
    }

    private static String generateTokenHex() {
        byte[] buf = new byte[32];
        new SecureRandom().nextBytes(buf);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : buf) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static synchronized void ensureActivityManager() throws Exception {
        if (cachedIam != null) return;
        Class<?> amClass = Class.forName("android.app.ActivityManager");
        cachedIam = amClass.getMethod("getService").invoke(null);
        for (Method m : cachedIam.getClass().getMethods()) {
            if (cachedBroadcastMethod == null && "broadcastIntent".equals(m.getName())) {
                cachedBroadcastMethod = m;
            } else if (cachedStartActivityAsUserMethod == null && "startActivityAsUser".equals(m.getName())) {
                cachedStartActivityAsUserMethod = m;
            }
        }
    }

    private static synchronized boolean sendProtectedBroadcast(Intent intent) {
        try {
            ensureActivityManager();
            if (cachedBroadcastMethod == null) return false;
            cachedBroadcastMethod.invoke(
                    cachedIam,
                    null,
                    intent,
                    null,
                    null,
                    0,
                    null,
                    null,
                    new String[]{TOKEN_PERM},
                    -1,
                    null,
                    false,
                    false,
                    0
            );
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "sendProtectedBroadcast failed for " + intent.getAction(), t);
            return false;
        }
    }

    private static synchronized boolean sendSystemBroadcast(String action) {
        try {
            ensureActivityManager();
            if (cachedBroadcastMethod == null) return false;
            Intent intent = new Intent(action);
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            cachedBroadcastMethod.invoke(
                    cachedIam,
                    null,
                    intent,
                    null,
                    null,
                    0,
                    null,
                    null,
                    null,
                    -1,
                    null,
                    false,
                    false,
                    0
            );
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static synchronized boolean deliverTokenViaBinder() {
        long now = System.currentTimeMillis();
        if (now - lastTokenPushMs < TOKEN_PUSH_COOLDOWN_MS) {
            return true;
        }
        lastTokenPushMs = now;
        Intent intent = new Intent(TOKEN_ACTION);
        intent.setComponent(new ComponentName(APP_PKG, TOKEN_RECEIVER));
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        intent.putExtra("token", AUTH_TOKEN);
        boolean ok = sendProtectedBroadcast(intent);
        if (ok) {
            Log.i(TAG, "Dispatched daemon auth token via Binder to " + APP_PKG);
        }
        return ok;
    }

    private static void triggerRecoveryAsync() {
        synchronized (RootDaemon.class) {
            if (recovering) return;
            recovering = true;
        }
        new Thread(() -> {
            long[] delaysMs = new long[]{2000L, 4000L, 8000L, 15000L};
            try {
                for (long delay : delaysMs) {
                    if (userStopped || enrolled) return;
                    Thread.sleep(delay);
                    if (userStopped || enrolled) return;
                    if (enrollDsp(targetKeyword)) {
                        appendLog("RECOVERED kw=" + targetKeyword + " enrollId=" + activeEnrollId);
                        return;
                    }
                }
            } catch (InterruptedException ignored) {
            } finally {
                recovering = false;
            }
        }, "heyportal-recover").start();
    }

    private static void startWatchdogThread() {
        Thread wd = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS);
                    if (!userStopped) {
                        boolean alive = enrolled && audioServiceBinder != null && audioServiceBinder.pingBinder();
                        if (!alive) {
                            Log.w(TAG, "Watchdog detected un-enrolled/dead audio binder, recovering");
                            enrollWithFallback();
                        }
                    }
                } catch (InterruptedException ignored) {
                } catch (Throwable t) {
                    Log.w(TAG, "Watchdog tick error", t);
                }
            }
        }, "heyportal-watchdog");
        wd.setDaemon(true);
        wd.start();
    }

    private static void enrollWithFallback() {
        if (enrollDsp(targetKeyword)) {
            return;
        }
        if ("HEY_PORTAL_FB".equals(targetKeyword)) {
            Log.w(TAG, "HEY_PORTAL_FB enroll failed (" + lastError + "), trying HEY_FACEBOOK fallback");
            enrollDsp("HEY_FACEBOOK");
        }
    }

    public static synchronized boolean enrollDsp(String keyword) {
        if (!ALLOWED_KEYWORDS.contains(keyword)) {
            lastError = "invalid_keyword:" + keyword;
            return false;
        }
        userStopped = false;
        targetKeyword = keyword;
        try {
            lastError = "";
            if (audioServiceBinder == null || !audioServiceBinder.pingBinder()) {
                AudioServiceHelper.unlinkToDeath(audioServiceBinder, AUDIO_DEATH_RECIPIENT);
                AudioServiceHelper.unlinkToDeath(audioMgrBinder, AUDIO_DEATH_RECIPIENT);

                audioMgrBinder = AudioServiceHelper.getManagerService();
                if (audioMgrBinder == null) {
                    lastError = "AudioServiceManager is not available in ServiceManager";
                    Log.e(TAG, lastError);
                    appendLog("ENROLL_ERROR: " + lastError);
                    return false;
                }
                AudioServiceHelper.linkToDeath(audioMgrBinder, AUDIO_DEATH_RECIPIENT);

                audioServiceBinder = AudioServiceHelper.getAudioService(audioMgrBinder);
                if (audioServiceBinder == null) {
                    lastError = "getAudioService() returned null binder";
                    Log.e(TAG, lastError);
                    appendLog("ENROLL_ERROR: " + lastError);
                    return false;
                }
                AudioServiceHelper.linkToDeath(audioServiceBinder, AUDIO_DEATH_RECIPIENT);
            }

            if (activeEnrollId >= 0) {
                try {
                    AudioServiceHelper.stopRecognition(audioServiceBinder, activeEnrollId);
                } catch (Throwable ignored) {}
                activeEnrollId = -1;
                enrolled = false;
            }

            activeEnrollId = AudioServiceHelper.startRecognitionWithMetadata(
                    audioServiceBinder,
                    keyword,
                    (enrollId, kw, beginTime, endTime, confidence, metadata) ->
                            onDspDetected(enrollId, kw, confidence)
            );

            enrolled = (activeEnrollId >= 0);
            if (enrolled) {
                Log.i(TAG, "DSP Enrollment SUCCESS! keyword=" + keyword + " enrollId=" + activeEnrollId);
                appendLog("ENROLLED kw=" + keyword + " enrollId=" + activeEnrollId);
            } else {
                lastError = "startRecognition returned invalid enrollId=" + activeEnrollId;
                appendLog("ENROLL_ERROR: " + lastError);
            }
            return enrolled;
        } catch (Throwable t) {
            enrolled = false;
            activeEnrollId = -1;
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.e(TAG, "Enrollment exception for " + keyword + ": " + lastError, t);
            appendLog("ENROLL_ERROR (" + keyword + "): " + t.getMessage());
            return false;
        }
    }

    public static synchronized void stopDsp() {
        userStopped = true;
        if (audioServiceBinder != null && activeEnrollId >= 0) {
            try {
                AudioServiceHelper.stopRecognition(audioServiceBinder, activeEnrollId);
                Log.i(TAG, "DSP recognition stopped for enrollId=" + activeEnrollId);
                appendLog("STOPPED enrollId=" + activeEnrollId);
            } catch (Throwable t) {
                Log.e(TAG, "Error stopping recognition", t);
            }
        }
        enrolled = false;
        activeEnrollId = -1;
    }

    /**
     * Called on the audiomanager Binder callback thread. Never performs blocking I/O or IPC here.
     */
    private static void onDspDetected(int id, String keyword, float conf) {
        final long now = System.currentTimeMillis();
        final String resolvedKw = (keyword != null && !keyword.isEmpty()) ? keyword : targetKeyword;
        final boolean shouldTrigger;
        final int count;

        synchronized (WAKE_LOCK_OBJ) {
            shouldTrigger = (now - lastTriggeredMs) >= WAKE_COOLDOWN_MS;
            if (shouldTrigger) {
                lastTriggeredMs = now;
            }
            count = detectionCount.incrementAndGet();
            lastKeyword = resolvedKw;
            lastConfidence = conf;
            lastDetectedMs = now;
        }

        WAKE_EXECUTOR.execute(() -> handleWakeEventAsync(id, resolvedKw, conf, now, count, shouldTrigger));
    }

    private static void handleWakeEventAsync(int id, String kw, float conf, long now, int count, boolean shouldTrigger) {
        String logLine = String.format(Locale.US, "WAKE DETECTED: id=%d kw='%s' conf=%.3f (count=%d%s)",
                id, kw, conf, count, shouldTrigger ? "" : ", cooldown");
        System.out.println("[RootDaemon] " + logLine);
        Log.i(TAG, logLine);
        appendLog(logLine);

        if (shouldTrigger) {
            // 1. Release sleep cap immediately (<1ms) and fire chime/STOP_DREAMING with zero delay.
            boolean wasSleeping = ensureAwakeImmediately("wakeword");
            sendSystemBroadcast(ACTION_STOP_DREAMING);
            broadcastWakeEvent(kw, conf, now, chimeEnabled, true);
            if (autoLaunch) {
                // 2. If waking from deep sleep, poll until perfd unlocks all 4 BIG cores and
                //    full frequency (typically 20-60ms; capped at 400ms max).
                if (wasSleeping) {
                    long t0 = System.currentTimeMillis();
                    while (System.currentTimeMillis() - t0 < 400L) {
                        int maxCpus = PowerPerfHelper.readBigMaxCpus();
                        int maxFreq = PowerPerfHelper.readBigMaxFreq();
                        if ((maxCpus < 0 || maxCpus >= 4) && (maxFreq < 0 || maxFreq >= 2000000)) {
                            break;
                        }
                        try { Thread.sleep(20L); } catch (InterruptedException ignored) { break; }
                    }
                }
                launchAssistant();
            }
        }
    }

    private static boolean startVoiceCommandBinder(String targetPackage) {
        try {
            ensureActivityManager();
            if (cachedStartActivityAsUserMethod == null) return false;
            Intent intent = new Intent(Intent.ACTION_VOICE_COMMAND);
            if (targetPackage != null) {
                intent.setPackage(targetPackage);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            Object rc = cachedStartActivityAsUserMethod.invoke(
                    cachedIam, null, "com.android.shell", intent, null, null, null, 0, 0, null, null, 0
            );
            int code = (rc instanceof Integer) ? (Integer) rc : 0;
            if (code >= 0) {
                Log.i(TAG, "Dispatched VOICE_COMMAND via Binder (pkg=" + targetPackage + " rc=" + code + ")");
                return true;
            }
            Log.w(TAG, "startActivityAsUser returned error code=" + code + " for pkg=" + targetPackage);
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "Binder startActivityAsUser failed (pkg=" + targetPackage + ")", t);
            return false;
        }
    }

    private static void launchAssistant() {
        if (startVoiceCommandBinder(GSA_PKG)) return;
        if (startVoiceCommandBinder(null)) return;
        try {
            Runtime.getRuntime().exec(new String[]{
                    "/system/bin/am", "start", "-a", "android.intent.action.VOICE_COMMAND", "-p", GSA_PKG
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to launch VOICE_COMMAND intent", t);
        }
    }

    private static void broadcastWakeEvent(String keyword, float conf, long timeMs, boolean playChime, boolean wakeScreen) {
        Intent intent = new Intent(WAKE_ACTION);
        intent.setComponent(new ComponentName(APP_PKG, WAKE_RECEIVER));
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        intent.putExtra("keyword", keyword);
        intent.putExtra("confidence", conf);
        intent.putExtra("timestamp", timeMs);
        intent.putExtra("chime", playChime);
        intent.putExtra("wakeScreen", wakeScreen);
        sendProtectedBroadcast(intent);
    }

    private static void appendLog(String line) {
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String full = "[" + time + "] " + line;
        synchronized (RECENT_LOGS) {
            RECENT_LOGS.addLast(full);
            while (RECENT_LOGS.size() > MAX_MEM_LOG_LINES) {
                RECENT_LOGS.removeFirst();
            }
        }
    }

    private static String getRecentLogsJoined() {
        StringBuilder sb = new StringBuilder();
        synchronized (RECENT_LOGS) {
            for (String l : RECENT_LOGS) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(l);
            }
        }
        return sb.toString();
    }

    private static void startControlServer() {
        try (ServerSocket server = new ServerSocket(PORT, 8, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            Log.i(TAG, "TCP Control Server listening on 127.0.0.1:" + PORT + " (banner + bounded token auth)");
            while (running) {
                try {
                    Socket client = server.accept();
                    CLIENT_POOL.execute(() -> handleClient(client));
                } catch (Throwable t) {
                    Log.e(TAG, "Client socket error", t);
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to bind TCP server on port " + PORT, t);
        }
    }

    private static boolean verifyToken(String candidate) {
        if (candidate == null || candidate.length() != AUTH_TOKEN.length()) return false;
        byte[] a = AUTH_TOKEN.getBytes(StandardCharsets.US_ASCII);
        byte[] b = candidate.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(a, b);
    }

    private static String readLineBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b == '\r') continue;
            if (baos.size() >= maxBytes) return null;
            baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
    }

    private static String buildStatusJson(boolean includeLogs) {
        String base = String.format(Locale.US,
                "{\"ok\":true,\"version\":\"%s\",\"pid\":%d,\"uid\":%d,\"enrolled\":%b,\"enrollId\":%d,\"keyword\":\"%s\",\"count\":%d,\"lastKw\":\"%s\",\"lastConf\":%.3f,\"lastTs\":%d,\"autoLaunch\":%b,\"chime\":%b,\"sleepMgmt\":%b,\"deepSleep\":%b,\"perfHandle\":%d,\"error\":\"%s\"",
                escape(VERSION), Process.myPid(), Process.myUid(), enrolled, activeEnrollId, escape(targetKeyword),
                detectionCount.get(), escape(lastKeyword), lastConfidence, lastDetectedMs,
                autoLaunch, chimeEnabled, sleepMgmtEnabled, inDeepSleep, lastPerfHandle, escape(lastError));
        if (includeLogs) {
            return base + ",\"logs\":\"" + escape(getRecentLogsJoined()) + "\"}";
        }
        return base + "}";
    }

    private static void handleClient(Socket socket) {
        try (
            Socket s = socket;
            InputStream in = new BufferedInputStream(s.getInputStream(), 512);
            PrintWriter writer = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true)
        ) {
            s.setSoTimeout(CLIENT_TIMEOUT_MS);
            writer.println(BANNER);

            String firstLine = readLineBounded(in, MAX_LINE_BYTES);
            if (firstLine == null) return;

            if ("REQUEST_TOKEN".equalsIgnoreCase(firstLine)) {
                boolean pushed = deliverTokenViaBinder();
                writer.println("{\"ok\":false,\"error\":\"" +
                        (pushed ? "token_dispatched_via_binder" : "token_dispatch_failed") + "\"}");
                return;
            }

            if (!firstLine.startsWith("AUTH ")) {
                try { Thread.sleep(AUTH_FAIL_DELAY_MS); } catch (InterruptedException ignored) {}
                writer.println("{\"ok\":false,\"error\":\"unauthorized\"}");
                return;
            }

            String providedToken = firstLine.substring(5).trim();
            if (!verifyToken(providedToken)) {
                try { Thread.sleep(AUTH_FAIL_DELAY_MS); } catch (InterruptedException ignored) {}
                writer.println("{\"ok\":false,\"error\":\"unauthorized\"}");
                return;
            }

            writer.println("{\"ok\":true,\"auth\":true}");

            String cmd = readLineBounded(in, MAX_LINE_BYTES);
            if (cmd == null) return;

            if ("STATUS_FULL".equalsIgnoreCase(cmd)) {
                writer.println(buildStatusJson(true));
            } else if ("STATUS".equalsIgnoreCase(cmd)) {
                writer.println(buildStatusJson(false));
            } else if ("LOGS".equalsIgnoreCase(cmd)) {
                writer.println("{\"ok\":true,\"logs\":\"" + escape(getRecentLogsJoined()) + "\"}");
            } else if ("RE_ENROLL".equalsIgnoreCase(cmd)) {
                stopDsp();
                boolean ok = enrollDsp(targetKeyword);
                writer.println("{\"ok\":" + ok + ",\"enrollId\":" + activeEnrollId + ",\"keyword\":\"" + escape(targetKeyword) + "\"}");
            } else if (cmd.startsWith("SET_KEYWORD:")) {
                String kw = cmd.substring("SET_KEYWORD:".length()).trim();
                if (ALLOWED_KEYWORDS.contains(kw)) {
                    stopDsp();
                    boolean ok = enrollDsp(kw);
                    writer.println("{\"ok\":" + ok + ",\"enrollId\":" + activeEnrollId + ",\"keyword\":\"" + escape(targetKeyword) + "\"}");
                } else {
                    writer.println("{\"ok\":false,\"error\":\"invalid_keyword\"}");
                }
            } else if ("STOP".equalsIgnoreCase(cmd)) {
                stopDsp();
                writer.println("{\"ok\":true}");
            } else if ("TRIGGER".equalsIgnoreCase(cmd)) {
                WAKE_EXECUTOR.execute(() -> {
                    ensureAwakeImmediately("trigger_cmd");
                    launchAssistant();
                });
                writer.println("{\"ok\":true}");
            } else if (cmd.startsWith("SET_AUTO_LAUNCH:")) {
                autoLaunch = Boolean.parseBoolean(cmd.substring("SET_AUTO_LAUNCH:".length()).trim());
                writer.println("{\"ok\":true,\"autoLaunch\":" + autoLaunch + "}");
            } else if (cmd.startsWith("SET_CHIME:")) {
                chimeEnabled = Boolean.parseBoolean(cmd.substring("SET_CHIME:".length()).trim());
                writer.println("{\"ok\":true,\"chime\":" + chimeEnabled + "}");
            } else if (cmd.startsWith("SET_SLEEP_MGMT:")) {
                sleepMgmtEnabled = Boolean.parseBoolean(cmd.substring("SET_SLEEP_MGMT:".length()).trim());
                if (!sleepMgmtEnabled) {
                    ensureAwakeImmediately("sleep_disabled_cmd");
                }
                writer.println("{\"ok\":true,\"sleepMgmt\":" + sleepMgmtEnabled + ",\"deepSleep\":" + inDeepSleep + "}");
            } else if ("POWER_STATE:ON".equalsIgnoreCase(cmd)) {
                onScreenStateHint(true);
                writer.println("{\"ok\":true,\"deepSleep\":" + inDeepSleep + "}");
            } else if ("POWER_STATE:OFF".equalsIgnoreCase(cmd)) {
                onScreenStateHint(false);
                writer.println("{\"ok\":true,\"deepSleep\":" + inDeepSleep + "}");
            } else if ("PING".equalsIgnoreCase(cmd)) {
                writer.println("PONG");
            } else {
                writer.println("{\"ok\":false,\"error\":\"unknown_command\"}");
            }
        } catch (Throwable ignored) {}
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
