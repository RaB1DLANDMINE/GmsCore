/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.common;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * petal 2-in-1: a Wear apk repacked by the Watch app as {@code <pkg>.petalwear} is the same app as {@code <pkg>},
 * just renamed so it can sit next to its phone twin. Trusted only when our installer put it there (it checks the
 * original signature before repacking and stashes the original signer inside the re-signed apk).
 */
public final class PetalWearAlias {
    private static final String TAG = "PetalWearAlias";
    public static final String SUFFIX = ".petalwear";
    private static final String INSTALLER = "org.petalos.wearcompat.launcher";
    private static final String SIGNER_PREFIX = "petalwear/original-signer-";

    private static final class Entry {
        final long stamp;
        final boolean trusted;
        final List<byte[]> signers;

        Entry(long stamp, boolean trusted, List<byte[]> signers) {
            this.stamp = stamp;
            this.trusted = trusted;
            this.signers = signers;
        }
    }

    private static final Map<String, Entry> CACHE = new ConcurrentHashMap<>();

    private PetalWearAlias() {
    }

    public static boolean looksLikeAlias(String packageName) {
        return packageName != null && packageName.endsWith(SUFFIX) && packageName.length() > SUFFIX.length();
    }

    /** {@code <pkg>} for a trusted alias, otherwise the name unchanged */
    public static String canonical(PackageManager pm, String packageName) {
        if (!looksLikeAlias(packageName) || !resolve(pm, packageName).trusted) return packageName;
        return packageName.substring(0, packageName.length() - SUFFIX.length());
    }

    public static boolean isTrusted(PackageManager pm, String packageName) {
        return looksLikeAlias(packageName) && resolve(pm, packageName).trusted;
    }

    /** original signer certs (DER) of a trusted alias; empty for everything else */
    public static List<byte[]> originalSigners(PackageManager pm, String packageName) {
        if (!looksLikeAlias(packageName)) return Collections.emptyList();
        Entry entry = resolve(pm, packageName);
        return entry.trusted ? entry.signers : Collections.<byte[]>emptyList();
    }

    private static Entry resolve(PackageManager pm, String packageName) {
        ApplicationInfo info;
        long stamp;
        try {
            info = pm.getApplicationInfo(packageName, 0);
            stamp = pm.getPackageInfo(packageName, 0).lastUpdateTime;
        } catch (Exception e) {
            CACHE.remove(packageName);
            return new Entry(0, false, Collections.<byte[]>emptyList());
        }
        Entry cached = CACHE.get(packageName);
        if (cached != null && cached.stamp == stamp) return cached;
        boolean trusted = installedByUs(pm, packageName);
        List<byte[]> signers = trusted ? readSigners(info.sourceDir) : Collections.<byte[]>emptyList();
        Entry entry = new Entry(stamp, trusted, signers);
        CACHE.put(packageName, entry);
        return entry;
    }

    // any app can call itself com.bank.petalwear; the installer of record is what can't be faked
    private static boolean installedByUs(PackageManager pm, String packageName) {
        try {
            String installer = Build.VERSION.SDK_INT >= 30
                    ? pm.getInstallSourceInfo(packageName).getInstallingPackageName()
                    : pm.getInstallerPackageName(packageName);
            if (INSTALLER.equals(installer)) return true;
            // adb on test builds only
            return !"user".equals(Build.TYPE) && (installer == null || "com.android.shell".equals(installer));
        } catch (Exception e) {
            return false;
        }
    }

    private static List<byte[]> readSigners(String apk) {
        List<byte[]> out = new ArrayList<>();
        if (apk == null) return out;
        try (ZipFile zip = new ZipFile(apk)) {
            for (int i = 0; ; i++) {
                ZipEntry entry = zip.getEntry(SIGNER_PREFIX + i + ".der");
                if (entry == null) break;
                try (InputStream in = zip.getInputStream(entry)) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    out.add(bos.toByteArray());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "can't read original signer from " + apk, e);
        }
        return out;
    }
}
