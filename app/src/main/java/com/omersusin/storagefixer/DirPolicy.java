package com.omersusin.storagefixer;

import java.util.regex.Pattern;

/** Pure decisions about app directories. No Android dependencies, so it is unit testable. */
final class DirPolicy {

    enum State { OK, MISSING, BROKEN, UNKNOWN }

    private static final Pattern PACKAGE =
        Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");

    private DirPolicy() {}

    /** Package names go into a root shell, so anything else is rejected. */
    static boolean isValidPackage(String pkg) {
        return pkg != null && PACKAGE.matcher(pkg).matches();
    }

    /** Android uses 2775 for Android/media and 2770 for Android/data and Android/obb. */
    static String modeFor(String type) {
        return "media".equals(type) ? "2775" : "2770";
    }

    /**
     * @param stat output of {@code stat -c '%u %g %a'} for the directory, null if it does not exist
     * @param uid  uid of the app
     * @param gid  group of the parent directory (ext_data_rw, ext_obb_rw or media_rw)
     */
    static State evaluate(String type, String stat, int uid, int gid) {
        if (stat == null) return State.MISSING;
        String[] f = stat.trim().split(" ");
        if (f.length != 3) return State.UNKNOWN;
        try {
            int owner = Integer.parseInt(f[0]);
            int group = Integer.parseInt(f[1]);
            int mode = Integer.parseInt(f[2], 8);
            if (owner != uid || group != gid) return State.BROKEN;
            if ((mode & 0770) != 0770) return State.BROKEN;
            if ((mode & 0002) != 0) return State.BROKEN; // world writable
            return State.OK;
        } catch (NumberFormatException e) {
            return State.UNKNOWN;
        }
    }
}
