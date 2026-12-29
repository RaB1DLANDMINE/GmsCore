/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.wearable.internal;

import org.microg.safeparcel.AutoSafeParcelable;
import org.microg.safeparcel.SafeParceled;

// sendRequest answer. heads up: field 1 is the status here, no versionCode slot
public class RpcResponse extends AutoSafeParcelable {
    @SafeParceled(1)
    public final int statusCode;
    @SafeParceled(2)
    public final int requestId;
    @SafeParceled(3)
    public final byte[] data;

    private RpcResponse() {
        statusCode = 0;
        requestId = -1;
        data = null;
    }

    public RpcResponse(int statusCode, int requestId, byte[] data) {
        this.statusCode = statusCode;
        this.requestId = requestId;
        this.data = data;
    }

    public static final Creator<RpcResponse> CREATOR = new AutoCreator<RpcResponse>(RpcResponse.class);
}
