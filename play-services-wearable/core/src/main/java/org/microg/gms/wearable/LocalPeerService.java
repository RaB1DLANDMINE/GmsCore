/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.wearable;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * Not exported on purpose: only our own app in another user of the profile group can bind it
 * (AMS lets same-appId callers into non-exported services across users).
 */
public class LocalPeerService extends Service {
    @Override
    public void onCreate() {
        super.onCreate();
        // getting bound from the other side = time to (re)connect
        WearableImpl.getInstance(this).ensureLocalLink();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return WearableImpl.getInstance(this).getLocalLink().createHub();
    }

    /** boot / profile start / unlock: bring the link up without waiting for some app to poke wearable */
    public static class Kicker extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            WearableImpl.getInstance(context).ensureLocalLink();
        }
    }
}
