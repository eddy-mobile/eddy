package app.eddy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.Set;
import java.util.TreeSet;

/** The apps this installer has installed (package names), with their current state. */
public final class ManagedApps {
    private static final String PREFS = "managed_apps";
    private static final String KEY = "packages";

    private ManagedApps() {}

    public static synchronized void add(Context ctx, String pkg) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> s = new TreeSet<>(p.getStringSet(KEY, new TreeSet<>()));
        s.add(pkg);
        p.edit().putStringSet(KEY, s).apply();
    }

    public static synchronized Set<String> all(Context ctx) {
        return new TreeSet<>(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY, new TreeSet<>()));
    }

    public static String describe(Context ctx, UserKey key) {
        StringBuilder sb = new StringBuilder();
        PackageManager pm = ctx.getPackageManager();
        for (String pkg : all(ctx)) {
            sb.append("• ").append(pkg);
            try {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                sb.append("  v").append(pi.versionName).append(" (").append(pi.getLongVersionCode()).append(')');
                if (key != null) {
                    boolean ours = pm.hasSigningCertificate(pkg, key.certificate.getEncoded(),
                            PackageManager.CERT_INPUT_RAW_X509);
                    sb.append(ours ? "  signed with the user key" : "  OTHER KEY");
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    InstallSourceInfo src = pm.getInstallSourceInfo(pkg);
                    sb.append("\n    installer=").append(src.getInstallingPackageName());
                    if (Build.VERSION.SDK_INT >= 34) {
                        sb.append(" updateOwner=").append(src.getUpdateOwnerPackageName());
                    }
                }
            } catch (Exception e) {
                sb.append("  (not installed)");
            }
            sb.append('\n');
        }
        return sb.length() == 0 ? "(nessuna)" : sb.toString();
    }
}
