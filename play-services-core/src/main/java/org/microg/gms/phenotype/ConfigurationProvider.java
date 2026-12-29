/*
 * Copyright (C) 2018 microG Project Team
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

package org.microg.gms.phenotype;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.phenotype.Flag;

import org.microg.gms.common.PetalWearAlias;

public class ConfigurationProvider extends ContentProvider {
    private static final String TAG = "GmsPhenotypeCfgProvider";
    private static final String WATCH_CONFIG = "wear_tapandpay";
    private static final String WALLET = "com.google.android.apps.walletnfcrel";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Nullable
    @Override
    public Cursor query(@NonNull Uri uri, @Nullable String[] projection, @Nullable String selection, @Nullable String[] selectionArgs, @Nullable String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[]{"key", "value"});
        String caller = getCallingPackage();
        if (!WALLET.equals(caller) && !(WALLET + PetalWearAlias.SUFFIX).equals(caller)) return cursor;
        if (getContext() == null || !"watch".equals(Settings.Secure.getString(
                getContext().getContentResolver(), "petal_wear_role"))) return cursor;
        if (!WALLET.equals(PetalWearAlias.canonical(getContext().getPackageManager(), caller))) return cursor;

        // getPathSegments() already decodes the escaped '#' in a Phenotype namespace.
        if (uri.getPathSegments().size() != 1) return cursor;
        String namespace = uri.getLastPathSegment();
        if (!WATCH_CONFIG.equals(namespace) && !(WATCH_CONFIG + "#" + WALLET).equals(namespace)
                && !(WATCH_CONFIG + "#" + caller).equals(namespace)) return cursor;

        Flag[] flags = PhenotypeServiceKt.getCONFIGURATION_OPTIONS().get(WATCH_CONFIG + "#" + caller);
        if (flags != null) {
            for (Flag flag : flags) {
                if (flag.dataType == Flag.DATA_TYPE_BOOL) {
                    cursor.addRow(new Object[]{flag.name, Boolean.toString(flag.getBool())});
                }
            }
        }
        Log.d(TAG, "Served " + cursor.getCount() + " legacy watch Wallet flags");
        return cursor;
    }

    @Nullable
    @Override
    public String getType(@NonNull Uri uri) {
        return null;
    }

    @Nullable
    @Override
    public Uri insert(@NonNull Uri uri, @Nullable ContentValues contentValues) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(@NonNull Uri uri, @Nullable String s, @Nullable String[] strings) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(@NonNull Uri uri, @Nullable ContentValues contentValues, @Nullable String s, @Nullable String[] strings) {
        throw new UnsupportedOperationException();
    }
}
