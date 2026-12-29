/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.wearable;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import com.google.android.gms.wearable.internal.IWearableListener;

/**
 * Binds an app's WearableListenerService and keeps it bound until the work is actually done.
 * RemoteListenerProxy drops the binding right after the call goes out; the app is cached again a
 * moment later and the A14+ freezer ices it mid-onRequest, so the reply never comes. Real gms holds on.
 */
class ListenerBinding implements ServiceConnection {
    private static final String TAG = "GmsWearBind";
    private static final String BIND_ACTION = "com.google.android.gms.wearable.BIND_LISTENER";
    // events finish on the client's own handler thread after our call returns, give it a beat
    static final long EVENT_LINGER_MS = 10000;
    // requests stay bound until answered, this is just the "app wedged" ceiling
    static final long REQUEST_MAX_MS = 30000;

    interface Call {
        void run(IWearableListener listener) throws RemoteException;
    }

    private final Context context;
    private final Handler handler;
    private final Call call;
    private final Runnable onFailure;
    private boolean released;
    private boolean failed;

    private ListenerBinding(Context context, Handler handler, Call call, Runnable onFailure) {
        this.context = context;
        this.handler = handler;
        this.call = call;
        this.onFailure = onFailure;
    }

    /** @return the live binding, or null when nobody in that package listens for this intent */
    static ListenerBinding deliver(Context context, Handler handler, Intent intent, long holdMs, Call call, Runnable onFailure) {
        ResolveInfo info = context.getPackageManager().resolveService(intent, 0);
        if (info == null || info.serviceInfo == null) return null;
        ListenerBinding binding = new ListenerBinding(context, handler, call, onFailure);
        Intent bind = new Intent(BIND_ACTION).setClassName(info.serviceInfo.packageName, info.serviceInfo.name);
        boolean bound = false;
        try {
            bound = context.bindService(bind, binding, Context.BIND_AUTO_CREATE);
        } catch (Exception e) {
            Log.w(TAG, "bind to " + bind.getComponent() + " blew up", e);
        }
        if (!bound) {
            Log.w(TAG, "couldn't bind " + bind.getComponent());
            try {
                context.unbindService(binding);
            } catch (Exception ignored) {
            }
            return null;
        }
        handler.postDelayed(binding::release, holdMs);
        return binding;
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        try {
            call.run(IWearableListener.Stub.asInterface(service));
        } catch (Exception e) {
            Log.w(TAG, "call into " + name + " failed", e);
            fail();
            release();
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        // app died under us
        fail();
        release();
    }

    @Override
    public void onNullBinding(ComponentName name) {
        Log.w(TAG, name + " refused the bind (not a WearableListenerService?)");
        fail();
        release();
    }

    private void fail() {
        handler.post(() -> {
            if (failed || released) return;
            failed = true;
            if (onFailure != null) onFailure.run();
        });
    }

    /** done: answer sent, linger over, or gave up. safe to call more than once */
    void release() {
        handler.post(() -> {
            if (released) return;
            released = true;
            try {
                context.unbindService(this);
            } catch (Exception ignored) {
            }
        });
    }
}
