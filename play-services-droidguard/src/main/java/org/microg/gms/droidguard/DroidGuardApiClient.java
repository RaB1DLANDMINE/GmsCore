/*
 * SPDX-FileCopyrightText: 2022 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.droidguard;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.google.android.gms.droidguard.DroidGuardHandle;
import com.google.android.gms.droidguard.internal.DroidGuardInitReply;
import com.google.android.gms.droidguard.internal.DroidGuardResultsRequest;
import com.google.android.gms.droidguard.internal.IDroidGuardHandle;
import com.google.android.gms.droidguard.internal.IDroidGuardService;

import org.microg.gms.common.GmsClient;
import org.microg.gms.common.GmsService;
import com.google.android.gms.common.api.internal.ConnectionCallbacks;
import com.google.android.gms.common.api.internal.OnConnectionFailedListener;

public class DroidGuardApiClient extends GmsClient<IDroidGuardService> {
    private static final String TAG = "DroidGuardApiClient";
    private final Context context;
    private int openHandles = 0;
    private Handler handler;
    private HandleProxyFactory factory;

    public DroidGuardApiClient(Context context, ConnectionCallbacks callbacks, OnConnectionFailedListener connectionFailedListener) {
        super(context, callbacks, connectionFailedListener, GmsService.DROID_GUARD.ACTION);
        this.context = context;
        serviceId = GmsService.DROID_GUARD.SERVICE_ID;

        HandlerThread thread = new HandlerThread("DG");
        thread.start();
        handler = new Handler(thread.getLooper());

        factory = new HandleProxyFactory(context);
    }

    public void setPackageName(String packageName) {
        this.packageName = packageName;
    }

    public DroidGuardHandle openHandle(String flow, DroidGuardResultsRequest request) {
        try {
            IDroidGuardHandle handle = getServiceInterface().getHandle();
            request.setOpenHandles(openHandles);
            DroidGuardInitReply reply = handle.initWithRequest(flow, request);
            if (reply == null) {
                handle.init(flow);
            }
            if (reply != null) {
                if (reply.pfd != null && reply.object != null) {
                    Log.w(TAG, "DroidGuardInitReply suggests additional actions in main thread");
                    Bundle bundle = (Bundle) reply.object;
                    if (bundle != null) {
                        handleDroidGuardData(reply.pfd, (Bundle) reply.object);
                    }
                }
            }
            openHandles++;
            return new DroidGuardHandleImpl(this, request, handle);
        } catch (Exception e) {
            Throwable cause = e;
            for (int i = 0; i < 5 && cause.getCause() != null; i++) cause = cause.getCause();
            StackTraceElement[] frames = cause.getStackTrace();
            if (cause instanceof UnsatisfiedLinkError && cause.getMessage() != null) {
                String reason = cause.getMessage().replaceAll("[A-Za-z0-9_+=-]{32,}", "<redacted>");
                Log.w(TAG, "Native loader: " + reason.substring(0, Math.min(500, reason.length())));
            }
            Log.w(TAG, "Handle initialization failed: " + cause.getClass().getSimpleName()
                    + (frames.length == 0 ? "" : " at " + frames[0]));
            return new DroidGuardHandleImpl(this, request, "Initialization failed: " + e);
        }
    }

    private void handleDroidGuardData(ParcelFileDescriptor pfd, Bundle bundle) {
        String vmKey = bundle.getString("h");
        if (vmKey == null) {
            throw new RuntimeException("Missing vmKey");
        }
        HandleProxy proxy = factory.createHandle(vmKey, pfd, bundle);
        proxy.init();
        proxy.close();
    }

    public void markHandleClosed() {
        if (openHandles == 0) {
            Log.w(TAG, "Can't mark handle closed if none is open");
            return;
        }
        openHandles--;
        if (openHandles == 0) disconnect();
    }

    public void runOnHandler(Runnable runnable) {
        if (Looper.myLooper() == handler.getLooper()) {
            runnable.run();
        } else {
            handler.post(runnable);
        }
    }

    @Override
    protected IDroidGuardService interfaceFromBinder(IBinder binder) {
        return IDroidGuardService.Stub.asInterface(binder);
    }
}
