/*
 * Copyright (C) 2019 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.wearable;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.database.Cursor;
import android.util.Log;
import android.net.Uri;

import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.data.DataHolder;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.WearableStatusCodes;
import com.google.android.gms.wearable.internal.NodeParcelable;

import org.microg.gms.common.PackageUtils;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class CapabilityManager {
    private static final String TAG = "GmsWearCaps";
    private static final Uri ROOT = Uri.parse("wear:/capabilities/");
    private final Context context;
    private final WearableImpl wearable;
    private final String packageName;


    public CapabilityManager(Context context, WearableImpl wearable, String packageName) {
        this.context = context;
        this.wearable = wearable;
        this.packageName = packageName;
    }

    private Uri buildCapabilityUri(String capability, boolean withAuthority) {
        Uri.Builder builder = ROOT.buildUpon();
        if (withAuthority) builder.authority(wearable.getLocalNodeId());
        builder.appendPath(packageName);
        builder.appendPath(wearable.signatureDigest(packageName));
        builder.appendPath(Uri.encode(capability));
        return builder.build();
    }

    static boolean isLocalAdvertisement(DataItemRecord record, String localNodeId) {
        if (record.v1SeqId < 0 || !localNodeId.equals(record.source) || !localNodeId.equals(record.dataItem.host)
                || record.dataItem.path == null || !record.dataItem.path.startsWith("/capabilities/")
                || record.dataItem.data != null || !record.dataItem.getAssets().isEmpty()) return false;
        List<String> segments = record.dataItem.uri.getPathSegments();
        return segments.size() == 4 && record.packageName.equals(segments.get(1))
                && record.signatureDigest.equals(segments.get(2));
    }

    /** hosts advertising this capability, any app. real gms doesn't scope lookups to the caller's package */
    public Set<String> getNodesForCapability(String capability) {
        return getAllCapabilities().getOrDefault(capability, new HashSet<>());
    }

    /** capability -> hosts, built off the synced /capabilities/<pkg>/<sig>/<cap> data items */
    public Map<String, Set<String>> getAllCapabilities() {
        Map<String, Set<String>> result = new HashMap<>();
        Cursor cursor = wearable.getCapabilityItems();
        if (cursor == null) return result;
        try {
            while (cursor.moveToNext()) {
                String host = cursor.getString(0);
                List<String> segments = Uri.parse("wear://" + host + cursor.getString(1)).getPathSegments();
                if (segments.size() != 4) continue;
                String capability = Uri.decode(segments.get(3));
                Set<String> hosts = result.get(capability);
                if (hosts == null) result.put(capability, hosts = new HashSet<>());
                hosts.add(host);
            }
        } finally {
            cursor.close();
        }
        return result;
    }

    private boolean hasOwnItem(String capability) {
        DataItemRecord record = wearable.getDataItemByUri(buildCapabilityUri(capability, true), packageName);
        return record != null && !record.deleted;
    }

    public int add(String capability) {
        if (hasOwnItem(capability)) {
            return WearableStatusCodes.DUPLICATE_CAPABILITY;
        }
        DataItemInternal dataItem = new DataItemInternal(buildCapabilityUri(capability, true));
        DataItemRecord record = wearable.putDataItem(packageName, wearable.signatureDigest(packageName), wearable.getLocalNodeId(), dataItem);
        wearable.syncRecordToAll(record);
        return CommonStatusCodes.SUCCESS;
    }

    public int remove(String capability) {
        if (!hasOwnItem(capability)) {
            return WearableStatusCodes.UNKNOWN_CAPABILITY;
        }
        wearable.deleteDataItems(buildCapabilityUri(capability, true), packageName);
        return CommonStatusCodes.SUCCESS;
    }

    /**
     * Apps declare static caps in res/values/wear.xml (string-array android_wear_capabilities) and
     * expect them advertised without ever calling addLocalCapability. walk every app once and publish.
     */
    public static void publishDeclared(Context context, WearableImpl wearable) {
        List<ApplicationInfo> apps;
        try {
            apps = context.getPackageManager().getInstalledApplications(0);
        } catch (Exception e) {
            Log.w(TAG, "can't list apps for declared capabilities", e);
            return;
        }
        int count = 0;
        for (ApplicationInfo app : apps) {
            if (app.enabled) count += publishDeclared(context, wearable, app);
        }
        Log.d(TAG, "published " + count + " declared capabilities");
    }

    /** one app, for package add/replace */
    public static int publishDeclared(Context context, WearableImpl wearable, String packageName) {
        try {
            return publishDeclared(context, wearable, context.getPackageManager().getApplicationInfo(packageName, 0));
        } catch (Exception e) {
            return 0;
        }
    }

    private static int publishDeclared(Context context, WearableImpl wearable, ApplicationInfo app) {
        int count = 0;
        try {
            Resources res = context.getPackageManager().getResourcesForApplication(app);
            int id = res.getIdentifier("android_wear_capabilities", "array", app.packageName);
            if (id == 0) return 0;
            CapabilityManager manager = new CapabilityManager(context, wearable, wearable.canonicalPackage(app.packageName));
            for (String capability : res.getStringArray(id)) {
                if (capability != null && !capability.isEmpty() && manager.add(capability) == CommonStatusCodes.SUCCESS) {
                    count++;
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "skipping " + app.packageName + " capability scan: " + e);
        }
        return count;
    }

    /** app gone or updating: pull everything it advertised from this node */
    public static void retractAll(WearableImpl wearable, String packageName) {
        int n = wearable.deleteLocalCapabilities(packageName);
        if (n > 0) Log.d(TAG, "retracted " + n + " capabilities of " + packageName);
    }
}
