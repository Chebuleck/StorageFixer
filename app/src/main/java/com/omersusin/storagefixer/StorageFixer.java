package com.omersusin.storagefixer;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import com.topjohnwu.superuser.Shell;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class StorageFixer {

    private static final String LOWER = "/data/media/0/Android";
    private static final String FUSE = "/storage/emulated/0/Android";
    private static final String[] DIR_TYPES = { "data", "obb", "media" };
    private static final String[] LEGACY_OPS = { "LEGACY_STORAGE", "NO_ISOLATED_STORAGE" };

    public static boolean isRootAvailable() {
        return Shell.getShell().isRoot();
    }

    public static boolean isFuseReady() {
        return Shell.cmd("ls " + FUSE + "/data/")
            .exec()
            .isSuccess();
    }

    public static boolean waitForFuse(int maxSeconds) {
        for (int i = 0; i < maxSeconds; i++) {
            if (isFuseReady()) {
                FixerLog.i("FUSE ready after " + i + "s");
                return true;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {}
        }
        FixerLog.e("FUSE not ready after " + maxSeconds + "s");
        return false;
    }

    // ========== GET APP UID ==========

    private static int getAppUid(Context ctx, String pkg) {
        try {
            ApplicationInfo info = ctx
                .getPackageManager()
                .getApplicationInfo(
                    pkg,
                    PackageManager.ApplicationInfoFlags.of(0)
                );
            return info.uid;
        } catch (PackageManager.NameNotFoundException e) {
            FixerLog.e("Package not found: " + pkg);
            return -1;
        }
    }

    private static boolean isLegacyStorageApp(Context ctx, String pkg) {
        try {
            ApplicationInfo info = ctx
                .getPackageManager()
                .getApplicationInfo(
                    pkg,
                    PackageManager.ApplicationInfoFlags.of(0)
                );
            // Android ignores requestLegacyExternalStorage from targetSdk 30 up
            return info.targetSdkVersion < 30;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    // ========== CHECK IF NEEDS FIX ==========

    private static String firstLine(String cmd) {
        Shell.Result r = Shell.cmd(cmd).exec();
        return r.getOut().isEmpty() ? null : r.getOut().get(0).trim();
    }

    private static int parentGid(String type) {
        String g = firstLine("stat -c %g '" + LOWER + "/" + type + "' 2>/dev/null");
        try {
            return g == null ? -1 : Integer.parseInt(g);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static DirPolicy.State dirState(String type, String pkg, int uid, int gid) {
        String path = LOWER + "/" + type + "/" + pkg;
        String out = firstLine(
            "if [ -d '" + path + "' ]; then stat -c '%u %g %a' '" + path +
            "'; else echo MISSING; fi"
        );
        if (out == null) return DirPolicy.State.UNKNOWN;
        return DirPolicy.evaluate(type, "MISSING".equals(out) ? null : out, uid, gid);
    }

    public static boolean needsFix(Context ctx, String pkg) {
        if (!DirPolicy.isValidPackage(pkg)) return false;
        int uid = getAppUid(ctx, pkg);
        if (uid < 0) return false;
        for (String type : DIR_TYPES) {
            int gid = parentGid(type);
            if (gid < 0) continue;
            DirPolicy.State st = dirState(type, pkg, uid, gid);
            if (st == DirPolicy.State.MISSING || st == DirPolicy.State.BROKEN) {
                return true;
            }
        }
        return false;
    }

    // ========== FIX APPOPS (legacy storage apps only) ==========

    private static boolean needsAppopsFix(Context ctx, String pkg) {
        if (!DirPolicy.isValidPackage(pkg) || !isLegacyStorageApp(ctx, pkg)) {
            return false;
        }
        for (String op : LEGACY_OPS) {
            String out = firstLine(
                "appops get --uid " + pkg + " " + op + " 2>/dev/null"
            );
            if (out == null || !out.contains("allow")) return true;
        }
        return false;
    }

    public static void fixAppops(Context ctx, String pkg) {
        if (!needsAppopsFix(ctx, pkg)) return;
        for (String op : LEGACY_OPS) {
            Shell.cmd("appops set --uid " + pkg + " " + op + " allow").exec();
        }
        FixerLog.i("Legacy storage appops fixed for " + pkg);
    }

    // ========== FIX PACKAGE ==========

    public static FixResult fixPackage(Context ctx, String pkg) {
        return fixPackage(ctx, pkg, false);
    }

    public static synchronized FixResult fixPackage(
        Context ctx,
        String pkg,
        boolean diagnose
    ) {
        FixResult r = new FixResult(pkg);

        if (!DirPolicy.isValidPackage(pkg)) {
            FixerLog.e("Invalid package name, skipping");
            return r;
        }

        int uid = getAppUid(ctx, pkg);
        if (uid < 0) {
            FixerLog.e("Cannot fix " + pkg + ": UID not found");
            return r;
        }

        if (diagnose) {
            FixerLog.divider();
            FixerLog.i("DIAGNOSING: " + pkg);
            FixerLog.i("App UID: " + uid);
            logPackageInfo(pkg);
        }

        r.dataOk = fixDir("data", pkg, uid, r, diagnose);
        r.obbOk = fixDir("obb", pkg, uid, r, diagnose);
        r.mediaOk = fixDir("media", pkg, uid, r, diagnose);

        fixAppops(ctx, pkg);

        if (diagnose) {
            FixerLog.i("=== FUSE VERIFICATION ===");
            for (String type : DIR_TYPES) {
                logDirState("FUSE", FUSE + "/" + type + "/" + pkg);
            }

            FixerLog.i("=== WRITE TESTS ===");
            for (String type : DIR_TYPES) {
                boolean lower = testWrite(LOWER + "/" + type + "/" + pkg);
                boolean fuse = testWrite(FUSE + "/" + type + "/" + pkg);
                FixerLog.i(
                    "  " +
                        type +
                        ": lower=" +
                        (lower ? "PASS" : "FAIL") +
                        " fuse=" +
                        (fuse ? "PASS" : "FAIL")
                );
            }
            r.writeTestOk = testWrite(FUSE + "/data/" + pkg);

            // Log appops state
            FixerLog.i("=== APPOPS STATE ===");
            Shell.Result appops = Shell.cmd(
                "appops get " +
                    pkg +
                    " LEGACY_STORAGE;" +
                    " appops get " +
                    pkg +
                    " NO_ISOLATED_STORAGE;" +
                    " appops get " +
                    pkg +
                    " MANAGE_EXTERNAL_STORAGE;" +
                    " appops get " +
                    pkg +
                    " READ_EXTERNAL_STORAGE;" +
                    " appops get " +
                    pkg +
                    " WRITE_EXTERNAL_STORAGE"
            ).exec();
            for (String line : appops.getOut()) {
                FixerLog.i("  " + line.trim());
            }
        }

        r.success = r.dataOk && r.obbOk;

        FixerLog.i(
            (r.success ? "OK" : "FAIL") +
                " " +
                pkg +
                " [data:" +
                (r.dataOk ? "ok" : "fail") +
                " obb:" +
                (r.obbOk ? "ok" : "fail") +
                " media:" +
                (r.mediaOk ? "ok" : "fail") +
                " uid:" +
                uid +
                "]"
        );

        if (diagnose) FixerLog.divider();
        return r;
    }

    private static boolean fixDir(
        String type,
        String pkg,
        int uid,
        FixResult r,
        boolean diagnose
    ) {
        String path = LOWER + "/" + type + "/" + pkg;
        if (diagnose) logDirState("BEFORE", path);

        // The parent's group is what Android itself would give the new folder
        int gid = parentGid(type);
        if (gid < 0) {
            FixerLog.e("Cannot read " + LOWER + "/" + type);
            return false;
        }

        DirPolicy.State state = dirState(type, pkg, uid, gid);
        if (state == DirPolicy.State.OK) return true;
        if (state == DirPolicy.State.UNKNOWN) return false;

        String owner = uid + ":" + gid;
        String mode = DirPolicy.modeFor(type);
        boolean ok;
        if (state == DirPolicy.State.MISSING) {
            ok = Shell.cmd(
                "mkdir '" + path + "' && chown " + owner + " '" + path +
                "' && chmod " + mode + " '" + path + "'"
            ).exec().isSuccess();
            if (ok) r.created = true;
        } else {
            String others = "media".equals(type) ? "o=rX" : "o=";
            ok = Shell.cmd(
                "chown -R " + owner + " '" + path + "' && chmod -R u+rwX,g+rwX," +
                others + " '" + path + "' && find '" + path +
                "' -type d -exec chmod g+s {} +"
            ).exec().isSuccess();
            if (ok) r.repaired = true;
        }

        // New folders inherit the label; restore it only if it differs from the parent
        String parentLabel = firstLine(
            "ls -Zd '" + LOWER + "/" + type + "' | awk '{print $1}'"
        );
        String label = firstLine("ls -Zd '" + path + "' | awk '{print $1}'");
        if (parentLabel != null && parentLabel.startsWith("u:object_r:")
                && !parentLabel.equals(label)) {
            Shell.cmd("chcon -R '" + parentLabel + "' '" + path + "'").exec();
        }

        if (diagnose) logDirState("AFTER", path);
        return ok;
    }

    // ========== FORCE STOP ==========

    /**
     * Kills background processes only. Unlike force-stop, the app keeps
     * receiving notifications and alarms.
     */
    public static void killBackground(String pkg) {
        if (!DirPolicy.isValidPackage(pkg)) return;
        Shell.cmd("am kill " + pkg).exec();
    }

    public static void forceStopPackage(String pkg) {
        Shell.cmd("am force-stop '" + pkg + "'").exec();
        FixerLog.i("Force stopped: " + pkg);
    }

    // ========== MEDIA RESCAN ==========

    public static void triggerMediaRescan() {
        Shell.cmd(
            "content call --uri content://media/" +
                " --method scan_volume --arg external_primary"
        ).exec();
    }

    // ========== FIX ALL ==========

    public static List<FixResult> fixAll(Context ctx) {
        List<FixResult> results = new ArrayList<>();
        PackageManager pm = ctx.getPackageManager();
        List<ApplicationInfo> apps = pm.getInstalledApplications(
            PackageManager.ApplicationInfoFlags.of(0)
        );

        int created = 0;
        int repaired = 0;
        int skipped = 0;
        int ignored = 0;
        boolean whitelistMode = IgnoredAppsManager.isWhitelistMode(ctx);
        Set<String> ignoredApps = IgnoredAppsManager.getIgnoredApps(ctx);

        for (ApplicationInfo app : apps) {
            if ((app.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
            String pkg = app.packageName;
            if (pkg.equals(ctx.getPackageName())) continue;

            boolean isSelected = ignoredApps.contains(pkg);
            boolean isIgnored = whitelistMode ? !isSelected : isSelected;
            if (isIgnored) {
                ignored++;
                continue;
            }

            if (!needsFix(ctx, pkg)) {
                fixAppops(ctx, pkg);
                skipped++;
                continue;
            }

            FixResult r = fixPackage(ctx, pkg);
            results.add(r);
            if (r.repaired) {
                repaired++;
                killBackground(pkg);
            } else if (r.created) {
                created++;
            }
        }

        if (created + repaired > 0) {
            triggerMediaRescan();
        }

        FixerLog.i(
            "Done: " + created + " created, " + repaired + " repaired, " +
            skipped + " already OK, " + ignored + " ignored"
        );
        return results;
    }

    // ========== DIAGNOSE ==========

    public static void diagnosePackage(Context ctx, String pkg) {
        if (!DirPolicy.isValidPackage(pkg)) {
            FixerLog.e("Invalid package name: only letters, digits, _ and dots");
            return;
        }

        FixerLog.divider();
        FixerLog.i("=== FULL DIAGNOSIS: " + pkg + " ===");

        Shell.Result sdkRes = Shell.cmd("getprop ro.build.version.sdk").exec();
        Shell.Result romRes = Shell.cmd("getprop ro.build.display.id").exec();
        FixerLog.i("SDK: " + join(sdkRes.getOut()));
        FixerLog.i("ROM: " + join(romRes.getOut()));

        Shell.Result seRes = Shell.cmd("getenforce").exec();
        FixerLog.i("SELinux: " + join(seRes.getOut()));

        Shell.Result ksuRes = Shell.cmd(
            "ksud --version 2>/dev/null; magisk -v 2>/dev/null"
        ).exec();
        FixerLog.i("Root: " + join(ksuRes.getOut()));

        Shell.Result fsRes = Shell.cmd(
            "mount | grep emulated | head -5"
        ).exec();
        FixerLog.i("Mounts:");
        for (String line : fsRes.getOut()) FixerLog.i("  " + line.trim());

        Shell.Result avcRes = Shell.cmd(
            "dmesg 2>/dev/null | grep 'avc.*denied' | grep -iE 'vold|media|fuse|" +
                pkg.replace(".", "\\.") +
                "' | tail -15" +
                " || echo 'Cannot read dmesg'"
        ).exec();
        FixerLog.i("AVC denials:");
        for (String line : avcRes.getOut()) FixerLog.i("  " + line.trim());

        int uid = getAppUid(ctx, pkg);
        FixerLog.i("App UID: " + uid);
        FixerLog.i("Needs dir fix: " + (needsFix(ctx, pkg) ? "YES" : "NO"));
        FixerLog.i(
            "Needs appops fix: " + (needsAppopsFix(ctx, pkg) ? "YES" : "NO")
        );

        boolean isIgnored = IgnoredAppsManager.isIgnored(ctx, pkg);
        if (isIgnored) {
            FixerLog.w(
                "WARNING: " +
                    pkg +
                    " is in the Ignored Apps list — skipping fix"
            );
        }

        FixerLog.i("=== CURRENT STATE ===");
        for (String type : DIR_TYPES) {
            logDirState("LOWER", LOWER + "/" + type + "/" + pkg);
            logDirState("FUSE", FUSE + "/" + type + "/" + pkg);
        }

        if (isIgnored) {
            FixerLog.i("=== FIX SKIPPED (app is ignored) ===");
        } else {
            FixerLog.i("=== APPLYING FIX ===");
            fixPackage(ctx, pkg, true);

            forceStopPackage(pkg);

            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                /* ignored */
            }

            FixerLog.i("=== POST-FIX (3s after force-stop) ===");
            for (String type : DIR_TYPES) {
                logDirState("LOWER-FINAL", LOWER + "/" + type + "/" + pkg);
                logDirState("FUSE-FINAL", FUSE + "/" + type + "/" + pkg);
            }

            FixerLog.i("=== FINAL WRITE TESTS ===");
            for (String type : DIR_TYPES) {
                boolean lower = testWrite(LOWER + "/" + type + "/" + pkg);
                boolean fuse = testWrite(FUSE + "/" + type + "/" + pkg);
                FixerLog.i(
                    "  " +
                        type +
                        ": lower=" +
                        (lower ? "PASS" : "FAIL") +
                        " fuse=" +
                        (fuse ? "PASS" : "FAIL")
                );
            }
        }

        FixerLog.divider();
    }

    // ========== HELPERS ==========

    private static boolean testWrite(String path) {
        String testFile = path + "/.sf_test_" + System.currentTimeMillis();
        Shell.Result w = Shell.cmd(
            "echo t > '" +
                testFile +
                "' && rm '" +
                testFile +
                "' && echo Y || echo N"
        ).exec();
        return (
            !w.getOut().isEmpty() &&
            w
                .getOut()
                .get(w.getOut().size() - 1)
                .equals("Y")
        );
    }

    private static void logPackageInfo(String pkg) {
        Shell.Result permRes = Shell.cmd(
            "dumpsys package " +
                pkg +
                " | grep -E 'storage|STORAGE|READ_MEDIA|MANAGE|EXTERNAL|granted=true'" +
                " | head -20"
        ).exec();
        if (!permRes.getOut().isEmpty()) {
            FixerLog.d("  Permissions:");
            for (String line : permRes.getOut())
                FixerLog.d("    " + line.trim());
        }
    }

    private static void logDirState(String label, String path) {
        Shell.Result exists = Shell.cmd(
            "[ -d '" + path + "' ] && echo EXISTS || echo MISSING"
        ).exec();
        String status = exists.getOut().isEmpty()
            ? "UNKNOWN"
            : exists.getOut().get(0);
        if ("MISSING".equals(status)) {
            FixerLog.d("  [" + label + "] " + path + " -> MISSING");
            return;
        }
        Shell.Result ls = Shell.cmd("ls -laZd '" + path + "'").exec();
        String info = ls.getOut().isEmpty() ? "?" : ls.getOut().get(0).trim();
        FixerLog.d("  [" + label + "] " + info);
    }

    private static String join(List<String> list) {
        if (list == null || list.isEmpty()) return "(empty)";
        StringBuilder sb = new StringBuilder();
        for (String s : list) sb.append(s).append(" ");
        return sb.toString().trim();
    }

    public static class FixResult {

        public String packageName;
        public boolean dataOk, obbOk, mediaOk, writeTestOk, success;
        public boolean created, repaired;

        FixResult(String pkg) {
            this.packageName = pkg;
        }

        @Override
        public String toString() {
            return (
                (success ? "OK " : "FAIL ") +
                packageName +
                " [data:" +
                (dataOk ? "ok" : "fail") +
                " obb:" +
                (obbOk ? "ok" : "fail") +
                " media:" +
                (mediaOk ? "ok" : "fail") +
                "]"
            );
        }
    }
}
