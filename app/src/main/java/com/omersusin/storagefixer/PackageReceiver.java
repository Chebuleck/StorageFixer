package com.omersusin.storagefixer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class PackageReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;

        String action = intent.getAction();
        if ("android.intent.action.DOWNLOAD_COMPLETE".equals(action)) {
            long downloadId = intent.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1);
            FixerLog.i("Download complete event received for ID: " + downloadId);
            if (downloadId == -1) return;

            PendingResult pending = goAsync();
            new Thread(() -> {
                try {
                    // Wait a moment for file to be flushed and finalized
                    Thread.sleep(1000);

                    // Query the database via root content command to find the initiating package
                    com.topjohnwu.superuser.Shell.Result res = com.topjohnwu.superuser.Shell.cmd(
                        "content query --uri content://downloads/all_downloads --projection notificationpackage --where \"_id=" + downloadId + "\""
                    ).exec();

                    String pkg = null;
                    if (res.isSuccess() && !res.getOut().isEmpty()) {
                        for (String line : res.getOut()) {
                            if (line.contains("notificationpackage=")) {
                                int start = line.indexOf("notificationpackage=") + "notificationpackage=".length();
                                int end = line.indexOf(",", start);
                                if (end == -1) end = line.length();
                                pkg = line.substring(start, end).trim();
                                break;
                            }
                        }
                    }

                    if (pkg != null && !pkg.isEmpty()) {
                        FixerLog.i("Found download initiator package: " + pkg);
                        if (!IgnoredAppsManager.isIgnored(context, pkg)) {
                            StorageFixer.fixPackage(context, pkg);
                            FixerLog.i("Auto-fix complete after download completion for: " + pkg);
                        } else {
                            FixerLog.i("Skipping ignored download initiator: " + pkg);
                        }
                    } else {
                        FixerLog.w("Could not resolve initiator package, nothing to fix");
                    }
                } catch (Exception e) {
                    FixerLog.e("Download complete handling failed: " + e.getMessage());
                } finally {
                    pending.finish();
                }
            }).start();
            return;
        }

        if (intent.getData() == null) return;

        String pkg = intent.getData().getSchemeSpecificPart();
        if (pkg == null) return;
        if (pkg.equals(context.getPackageName())) return;
        if (Intent.ACTION_PACKAGE_ADDED.equals(action)
                && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
            return;
        }
        try {
            // Static shared libraries (e.g. trichromelibrary_123) have no app to fix
            context.getPackageManager().getApplicationInfo(pkg,
                    android.content.pm.PackageManager.ApplicationInfoFlags.of(0));
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return;
        }

        if (IgnoredAppsManager.isIgnored(context, pkg)) {
            FixerLog.i("Skipping ignored app: " + pkg);
            return;
        }

        FixerLog.i("Package event: " + intent.getAction() + " -> " + pkg);

        PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                // Wait 10s for vold to try and fail
                FixerLog.i("Waiting 10s for vold...");
                Thread.sleep(10000);

                if (StorageFixer.needsFix(context, pkg)) {
                    StorageFixer.FixResult r = StorageFixer.fixPackage(context, pkg);
                    if (r.repaired) StorageFixer.killBackground(pkg);
                    StorageFixer.triggerMediaRescan();
                } else {
                    StorageFixer.fixAppops(context, pkg);
                }

                FixerLog.i("Auto-fix complete for " + pkg);

            } catch (InterruptedException ignored) {
            } finally {
                pending.finish();
            }
        }).start();
    }
}
