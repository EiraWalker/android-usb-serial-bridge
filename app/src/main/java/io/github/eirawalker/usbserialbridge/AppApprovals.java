package io.github.eirawalker.usbserialbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.UserHandle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Package names approved for this installation/profile; the owner serializes access. */
final class AppApprovals {
    enum Status { NOT_APPROVED, APPROVED, STALE, REVOCATION_PENDING }

    private final PackageManager packages;
    private final SharedPreferences preferences;
    private final Map<String, String> approved = new HashMap<>();
    private final Set<String> pendingRevocations = new HashSet<>();

    AppApprovals(Context context) {
        packages = context.getPackageManager();
        preferences = context.getSharedPreferences("approved_clients", Context.MODE_PRIVATE);
        preferences.getAll().forEach((name, value) -> {
            if (value instanceof String) approved.put(name, (String) value);
        });
    }

    static boolean allApproved(String[] names, Predicate<String> matches) {
        if (names == null || names.length == 0) return false;
        for (String name : names) if (name == null || !matches.test(name)) return false;
        return true;
    }

    boolean permits(int uid) {
        if (uid <= 0 || approved.isEmpty()
                || !Process.myUserHandle().equals(UserHandle.getUserHandleForUid(uid))) return false;
        return allApproved(packages.getPackagesForUid(uid), name -> {
            if (!approved.containsKey(name) || pendingRevocations.contains(name)) return false;
            PackageInfo current = installed(name);
            return matches(name, current) && current.applicationInfo.uid == uid;
        });
    }

    Status status(String name) {
        if (pendingRevocations.contains(name)) return Status.REVOCATION_PENDING;
        if (!approved.containsKey(name)) return Status.NOT_APPROVED;
        return matches(name, installed(name)) ? Status.APPROVED : Status.STALE;
    }

    private boolean matches(String name, PackageInfo current) {
        return current != null && installation(current).equals(approved.get(name));
    }

    List<String> names() {
        ArrayList<String> names = new ArrayList<>(approved.keySet());
        Collections.sort(names);
        return names;
    }

    boolean approve(String name) {
        if (name == null || name.isEmpty() || name.length() > 255 || Wire.PACKAGE.equals(name)) return false;
        if (pendingRevocations.contains(name)) return false;
        PackageInfo info = installed(name);
        if (info == null) return false;
        String installation = installation(info);
        if (!preferences.edit().putString(name, installation).commit()) {
            // A failed commit can still change SharedPreferences in memory. Restore the last
            // acknowledged value (null removes the key) so a later write cannot save this attempt.
            preferences.edit().putString(name, approved.get(name)).commit();
            return false;
        }
        approved.put(name, installation);
        return true;
    }

    boolean revoke(String name) {
        // Keep the row, but deny access immediately even if persisting removal fails.
        if (!approved.containsKey(name)) return true;
        pendingRevocations.add(name);
        if (!preferences.edit().remove(name).commit()) return false;
        approved.remove(name);
        pendingRevocations.remove(name);
        return true;
    }

    @SuppressWarnings("deprecation") // Android 12 only has the int-flags overload.
    private PackageInfo installed(String name) {
        try {
            PackageInfo info = packages.getPackageInfo(name, 0);
            if (name.equals(info.packageName) && info.applicationInfo != null && info.firstInstallTime > 0) {
                return info;
            }
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) { }
        return null;
    }

    private static String installation(PackageInfo info) {
        // Updates preserve firstInstallTime. Uninstall/reinstall or UID reassignment needs approval again.
        return info.applicationInfo.uid + ":" + info.firstInstallTime;
    }
}
