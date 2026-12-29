/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.wearable.internal;

import org.microg.safeparcel.AutoSafeParcelable;
import org.microg.safeparcel.SafeParceled;

public class GetCompanionPackageForNodeResponse extends AutoSafeParcelable {
    @SafeParceled(1)
    private int versionCode = 1;
    @SafeParceled(2)
    public final int statusCode;
    @SafeParceled(3)
    public final String packageName;

    private GetCompanionPackageForNodeResponse() {
        statusCode = 0;
        packageName = null;
    }

    public GetCompanionPackageForNodeResponse(int statusCode, String packageName) {
        this.statusCode = statusCode;
        this.packageName = packageName;
    }

    public static final Creator<GetCompanionPackageForNodeResponse> CREATOR = new AutoCreator<GetCompanionPackageForNodeResponse>(GetCompanionPackageForNodeResponse.class);
}
