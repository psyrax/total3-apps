import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
import android.telephony.AccessNetworkConstants;
import android.telephony.CellIdentityLte;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.NetworkScan;
import android.telephony.NetworkScanRequest;
import android.telephony.RadioAccessSpecifier;
import android.telephony.TelephonyManager;
import android.telephony.TelephonyScanManager;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Measurement only: one LTE network scan run from `adb shell` with `app_process`, to learn what
 * the terminal's modem returns before deciding whether the app is worth installing as
 * privileged. The shell identity holds MODIFY_PHONE_STATE; an ordinary app does not.
 *
 * It prints, per cell, the operator code, the band, which fields came and the signal. It never
 * prints a TAC, cell id, PCI or channel: those say where the device is.
 *
 * Mobile data may stop while it runs. The scan is stopped on every way out.
 */
public class ScanProbe {
    private static final int UNAVAILABLE = Integer.MAX_VALUE;

    public static void main(String[] args) throws Exception {
        int seconds = args.length > 0 ? Integer.parseInt(args[0]) : 120;
        Looper.prepareMainLooper();
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        Constructor<?> constructor = threadClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object thread = constructor.newInstance();
        Field current = threadClass.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, thread);
        // A bare app_process has no route to the telephony service until the framework's module
        // initialisers have run; an app gets this from ActivityThread.main().
        threadClass.getMethod("initializeMainlineModules").invoke(null);
        Context system = (Context) threadClass.getMethod("getSystemContext").invoke(thread);
        // The telephony service checks that the calling package belongs to the calling uid.
        Context shell = new ContextWrapper(system) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public String getAttributionTag() { return null; }
            @Override public Context getApplicationContext() { return this; }
        };
        TelephonyManager telephony = TelephonyManager.class.getConstructor(Context.class).newInstance(shell);

        NetworkScanRequest request = new NetworkScanRequest(
                NetworkScanRequest.SCAN_TYPE_ONE_SHOT,
                new RadioAccessSpecifier[] {
                        new RadioAccessSpecifier(AccessNetworkConstants.AccessNetworkType.EUTRAN, null, null) },
                5, seconds, true, 3, null);

        final long started = System.nanoTime();
        final CountDownLatch done = new CountDownLatch(1);
        final Map<String, int[]> perOperator = new TreeMap<>();
        final java.util.Set<String> distinct = new java.util.HashSet<>();

        TelephonyScanManager.NetworkScanCallback callback = new TelephonyScanManager.NetworkScanCallback() {
            @Override public void onResults(List<CellInfo> results) {
                int lte = 0;
                for (CellInfo info : results) {
                    if (!(info instanceof CellInfoLte)) continue;
                    lte++;
                    CellInfoLte cell = (CellInfoLte) info;
                    CellIdentityLte id = cell.getCellIdentity();
                    String plmn = id.getMccString() == null ? "?" : id.getMccString() + "-" + id.getMncString();
                    int[] bands = id.getBands();
                    int rsrp = cell.getCellSignalStrength().getRsrp();
                    // Kept in memory only, to count distinct cells; never printed.
                    boolean fresh = distinct.add(plmn + ":" + id.getEarfcn() + ":" + id.getPci());
                    if (fresh) perOperator.computeIfAbsent(plmn, k -> new int[1])[0]++;
                    System.out.printf("  %s operator=%s band=%s pci=%s earfcn=%s tac=%s ci=%s bandwidth=%s rsrp=%s rsrq=%s rssnr=%s registered=%s%n",
                            fresh ? "new " : "again", plmn, (bands.length > 0 ? "B" + bands[0] : "-") + "/" + band(id.getEarfcn()),
                            has(id.getPci()), has(id.getEarfcn()), nonZero(id.getTac()), nonZero(id.getCi()), has(id.getBandwidth()),
                            rsrp == UNAVAILABLE ? "-" : rsrp + "dBm",
                            has(cell.getCellSignalStrength().getRsrq()), has(cell.getCellSignalStrength().getRssnr()),
                            cell.isRegistered());
                }
                System.out.printf("[%3ds] batch: %d cells, %d LTE%n", elapsed(started), results.size(), lte);
            }
            @Override public void onComplete() {
                System.out.printf("[%3ds] complete%n", elapsed(started));
                done.countDown();
            }
            @Override public void onError(int error) {
                System.out.printf("[%3ds] error %d%n", elapsed(started), error);
                done.countDown();
            }
        };

        final NetworkScan scan;
        try {
            scan = telephony.requestNetworkScan(request, Executors.newSingleThreadExecutor(), callback);
        } catch (Throwable t) {
            System.out.println("could not start: " + t);
            System.exit(2);
            return;
        }
        if (scan == null) {
            System.out.println("could not start: requestNetworkScan returned null");
            System.exit(2);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { scan.stopScan(); } catch (Throwable ignored) { }
        }));
        System.out.println("scan started, up to " + seconds + " s");
        boolean finished = done.await(seconds + 30L, TimeUnit.SECONDS);
        if (!finished) {
            System.out.printf("[%3ds] no end reported: stopping%n", elapsed(started));
            try { scan.stopScan(); } catch (Throwable t) { System.out.println("stop failed: " + t); }
        }
        System.out.println("distinct LTE cells per operator:");
        for (Map.Entry<String, int[]> e : perOperator.entrySet()) System.out.println("  " + e.getKey() + ": " + e.getValue()[0]);
        if (perOperator.isEmpty()) System.out.println("  none");
        System.exit(0);
    }

    /** The band a downlink channel falls in (3GPP TS 36.101), to tell a real channel from a filler value. */
    private static String band(int earfcn) {
        int[][] ranges = { {1, 0, 599}, {2, 600, 1199}, {3, 1200, 1949}, {4, 1950, 2399}, {5, 2400, 2649},
                {7, 2750, 3449}, {8, 3450, 3799}, {12, 5010, 5179}, {13, 5180, 5279}, {17, 5730, 5849},
                {20, 6150, 6449}, {25, 8040, 8689}, {26, 8690, 9039}, {28, 9210, 9659}, {38, 37750, 38249},
                {40, 38650, 39649}, {41, 39650, 41589}, {66, 66436, 67335}, {71, 68586, 68935} };
        if (earfcn == UNAVAILABLE) return "no-channel";
        for (int[] r : ranges) if (earfcn >= r[1] && earfcn <= r[2]) return "channel-in-B" + r[0];
        return earfcn == 0 ? "channel-zero" : "channel-outside-table";
    }

    private static String nonZero(int value) { return value == UNAVAILABLE ? "-" : value == 0 ? "zero" : "yes"; }

    private static String has(int value) { return value == UNAVAILABLE ? "-" : "yes"; }

    private static int elapsed(long started) { return (int) ((System.nanoTime() - started) / 1_000_000_000L); }
}
