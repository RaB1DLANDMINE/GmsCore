/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.wearable;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Same-process bridge to the existing phone Wearable connection for internal Wallet UI. */
public final class WalletWearableRpcService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return new WearableServiceImpl(this, WearableImpl.getInstance(this), "com.google.android.gms");
    }
}
