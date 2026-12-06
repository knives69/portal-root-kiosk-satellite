package dev.portal.heyportal.binder;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;

/**
 * PowerPerfHelper — Direct Binder interface to Android IPowerManager and Qualcomm
 * vendor.perfservice (com.qualcomm.qti.IPerfManager), avoiding shell forks.
 *
 * Verified profiles on Meta Portal+ (msm8998, Android 9):
 *   - Awake / Normal: KSM off, BIG core_ctl min=0, cpubw min_freq=1 (full 8 cores & max freqs).
 *   - Deep Sleep (screen OFF, idle): KSM off, BIG min=0 & max=0 (all 4 BIG cores isolated @ 806MHz),
 *     LITTLE capped @ 1036MHz (4 LITTLE cores free), cpubw min_freq=1.
 *   - Deep Sleep Assist (screen OFF, sustained high load / active presence):
 *     KSM off, BIG min=0 & max=1 (3 BIG isolated, 1 BIG available @ 1344MHz), LITTLE @ 1036MHz.
 */
public final class PowerPerfHelper {
    private static final String TAG = "HeyPortal_Power";

    private static final String POWER_SVC = "power";
    private static final String POWER_IFACE = "android.os.IPowerManager";
    private static final int TX_IS_INTERACTIVE = 12;

    private static final String PERF_SVC = "vendor.perfservice";
    private static final String PERF_IFACE = "com.qualcomm.qti.IPerfManager";
    private static final int TX_PERF_LOCK_RELEASE = 1;
    private static final int TX_PERF_LOCK_RELEASE_HANDLER = 2;
    private static final int TX_PERF_LOCK_ACQUIRE = 4;

    // Qualcomm PerfLock v3 opcodes verified on msm8998 (commonresourceconfigs.xml)
    private static final int OP_KSM_DISABLE = 0x42000000;
    private static final int OP_BIG_MIN_CORES = 0x41000000;
    private static final int OP_BIG_MAX_CORES = 0x41004000;
    private static final int OP_BIG_MAX_FREQ = 0x40804000;
    private static final int OP_LITTLE_MAX_FREQ = 0x40804100;
    private static final int OP_CPUBW_MIN_FREQ = 0x41800000;

    private static final int[] BUNDLE_NORMAL = new int[]{
            OP_KSM_DISABLE, 1,
            OP_BIG_MIN_CORES, 0,
            OP_CPUBW_MIN_FREQ, 1
    };

    // Deep sleep (absent / idle): all 4 BIG isolated @ 806MHz, 4 LITTLE capped @ 1036MHz.
    private static final int[] BUNDLE_DEEP_SLEEP = new int[]{
            OP_KSM_DISABLE, 1,
            OP_BIG_MIN_CORES, 0,
            OP_BIG_MAX_CORES, 0,
            OP_BIG_MAX_FREQ, 806,
            OP_LITTLE_MAX_FREQ, 1036,
            OP_CPUBW_MIN_FREQ, 1
    };

    // Adaptive assist during screen-off presence bursts: 1 BIG unlocked @ 1344MHz, 3 BIG isolated.
    private static final int[] BUNDLE_DEEP_SLEEP_ASSIST = new int[]{
            OP_KSM_DISABLE, 1,
            OP_BIG_MIN_CORES, 0,
            OP_BIG_MAX_CORES, 1,
            OP_BIG_MAX_FREQ, 1344,
            OP_LITTLE_MAX_FREQ, 1036,
            OP_CPUBW_MIN_FREQ, 1
    };

    private static final String SYS_BIG_MIN_CPUS = "/sys/devices/system/cpu/cpu4/core_ctl/min_cpus";
    private static final String SYS_BIG_MAX_CPUS = "/sys/devices/system/cpu/cpu4/core_ctl/max_cpus";
    private static final String SYS_BIG_MAX_FREQ = "/sys/devices/system/cpu/cpu4/cpufreq/scaling_max_freq";
    private static final String SYS_LITTLE_CUR_FREQ = "/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq";
    private static final String SYS_GLOBAL_STATE = "/sys/devices/system/cpu/cpu4/core_ctl/global_state";

    private static IBinder sPowerBinder;
    private static Object sPowerManager;
    private static Method sIsInteractiveMethod;
    private static IBinder sPerfBinder;
    private static int sLastHandle = -1;

    private static IBinder getService(String name) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getSvc = sm.getMethod("getService", String.class);
            return (IBinder) getSvc.invoke(null, name);
        } catch (Throwable t) {
            Log.w(TAG, "ServiceManager.getService(" + name + ") failed", t);
            return null;
        }
    }

    /**
     * Queries IPowerManager.isInteractive() directly via Binder.
     * Defaults to true on error so CPU caps are never stuck active if Binder fails.
     */
    public static synchronized boolean isInteractive() {
        try {
            if (sPowerBinder == null || !sPowerBinder.pingBinder()) {
                sPowerBinder = getService(POWER_SVC);
                sPowerManager = null;
                sIsInteractiveMethod = null;
            }
            if (sPowerBinder == null) return true;

            if (sPowerManager == null) {
                try {
                    Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
                    Method asIf = stub.getMethod("asInterface", IBinder.class);
                    sPowerManager = asIf.invoke(null, sPowerBinder);
                    if (sPowerManager != null) {
                        sIsInteractiveMethod = sPowerManager.getClass().getMethod("isInteractive");
                    }
                } catch (Throwable ignored) {}
            }
            if (sPowerManager != null && sIsInteractiveMethod != null) {
                Object res = sIsInteractiveMethod.invoke(sPowerManager);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            }

            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(POWER_IFACE);
                if (sPowerBinder.transact(TX_IS_INTERACTIVE, data, reply, 0)) {
                    reply.readException();
                    return reply.readInt() != 0;
                }
            } finally {
                data.recycle();
                reply.recycle();
            }
        } catch (Throwable t) {
            Log.w(TAG, "isInteractive() failed, assuming awake", t);
        }
        return true;
    }

    private static synchronized IBinder getPerfBinder() {
        if (sPerfBinder == null || !sPerfBinder.pingBinder()) {
            sPerfBinder = getService(PERF_SVC);
        }
        return sPerfBinder;
    }

    private static void releaseHandle(IBinder perf, int handle) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PERF_IFACE);
            if (handle > 0) {
                data.writeInt(handle);
                perf.transact(TX_PERF_LOCK_RELEASE_HANDLER, data, reply, 0);
            } else {
                perf.transact(TX_PERF_LOCK_RELEASE, data, reply, 0);
            }
            reply.readException();
        } catch (Throwable ignored) {
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * Releases the active perf lock immediately (<1ms, no sleep) so all 8 cores and
     * full frequencies begin unlocking instantly on wake-word or screen ON.
     */
    public static synchronized void releaseActiveLockNow() {
        IBinder perf = getPerfBinder();
        if (perf == null) return;
        if (sLastHandle > 0) {
            releaseHandle(perf, sLastHandle);
            sLastHandle = -1;
        }
        releaseHandle(perf, -1);
    }

    private static synchronized int acquireBundle(int durationMs, int[] list, boolean skipRelease) {
        IBinder perf = getPerfBinder();
        if (perf == null) return -1;

        if (!skipRelease) {
            if (sLastHandle > 0) {
                releaseHandle(perf, sLastHandle);
                sLastHandle = -1;
            }
            releaseHandle(perf, -1);
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignored) {}
        }

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(PERF_IFACE);
            data.writeInt(durationMs);
            data.writeIntArray(list);
            if (!perf.transact(TX_PERF_LOCK_ACQUIRE, data, reply, 0)) {
                return -1;
            }
            reply.readException();
            int handle = reply.readInt();
            if (handle > 0) {
                sLastHandle = handle;
            }
            return handle;
        } catch (Throwable t) {
            Log.w(TAG, "perfLockAcquire failed", t);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public static int applyNormalProfile() {
        return acquireBundle(0, BUNDLE_NORMAL, false);
    }

    public static int applyNormalProfileAfterRelease() {
        return acquireBundle(0, BUNDLE_NORMAL, true);
    }

    public static int applyDeepSleepProfile() {
        return acquireBundle(0, BUNDLE_DEEP_SLEEP, false);
    }

    public static int applyDeepSleepAssistProfile() {
        return acquireBundle(0, BUNDLE_DEEP_SLEEP_ASSIST, false);
    }

    public static int readIntFile(String path, int fallback) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            if (line != null) {
                return Integer.parseInt(line.trim());
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    public static int readBigMinCpus() {
        return readIntFile(SYS_BIG_MIN_CPUS, -1);
    }

    public static int readBigMaxCpus() {
        return readIntFile(SYS_BIG_MAX_CPUS, -1);
    }

    public static int readBigMaxFreq() {
        return readIntFile(SYS_BIG_MAX_FREQ, -1);
    }

    public static int readLittleCurFreq() {
        return readIntFile(SYS_LITTLE_CUR_FREQ, -1);
    }

    /**
     * Returns average Busy% across LITTLE cluster (CPU0..CPU3) from core_ctl/global_state,
     * or -1 if unavailable.
     */
    public static int readLittleAvgBusyPct() {
        int sum = 0;
        int count = 0;
        int curCpu = -1;
        try (BufferedReader br = new BufferedReader(new FileReader(SYS_GLOBAL_STATE))) {
            String line;
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (t.startsWith("CPU") && t.length() == 4) {
                    curCpu = t.charAt(3) - '0';
                } else if (curCpu >= 0 && curCpu <= 3 && t.startsWith("Busy%:")) {
                    String val = t.substring("Busy%:".length()).trim();
                    sum += Integer.parseInt(val);
                    count++;
                }
            }
        } catch (Throwable ignored) {}
        return count > 0 ? (sum / count) : -1;
    }

    public static String readbackSummary() {
        return "bigMin=" + readBigMinCpus()
                + " bigMax=" + readBigMaxCpus()
                + " bigMaxFreq=" + readBigMaxFreq()
                + " littleCur=" + readLittleCurFreq()
                + " littleBusy=" + readLittleAvgBusyPct() + "%";
    }

    /**
     * Standalone active self-test invocable via app_process from adb shell (uid 2000):
     *   CLASSPATH=<apk> app_process /system/bin dev.portal.heyportal.binder.PowerPerfHelper --test
     *
     * NOTE: Mutates active vendor.perfservice state (cycles SLEEP -> ASSIST -> NORMAL and
     * leaves NORMAL applied; NOT a passive read-only check).
     */
    public static void main(String[] args) {
        if (args == null || args.length == 0 || !"--test".equals(args[0])) {
            System.out.println("Usage: PowerPerfHelper --test  (active test: cycles SLEEP -> ASSIST -> NORMAL)");
            return;
        }
        System.out.println("NOTE: Active test — mutates perfservice state and ends in NORMAL.");
        System.out.println("BEFORE: isInteractive=" + isInteractive() + " " + readbackSummary());
        int hSleep = acquireBundle(8000, BUNDLE_DEEP_SLEEP, false);
        try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
        System.out.println("SLEEP(" + hSleep + "): " + readbackSummary());
        int hAssist = acquireBundle(8000, BUNDLE_DEEP_SLEEP_ASSIST, false);
        try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
        System.out.println("ASSIST(" + hAssist + "): " + readbackSummary());
        releaseActiveLockNow();
        try { Thread.sleep(200); } catch (InterruptedException ignored) {}
        int hNorm = applyNormalProfileAfterRelease();
        try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        System.out.println("NORMAL(" + hNorm + "): " + readbackSummary());
    }
}
