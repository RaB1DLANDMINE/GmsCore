package org.microg.gms.smartdevice;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import com.google.android.gms.common.Feature;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.common.internal.ConnectionInfo;
import com.google.android.gms.common.internal.GetServiceRequest;
import com.google.android.gms.common.internal.IGmsCallbacks;
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader;
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter;

import org.json.JSONArray;
import org.json.JSONObject;
import org.microg.gms.BaseService;
import org.microg.gms.common.GmsService;
import org.microg.gms.common.PackageUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class SourceDirectTransferService extends BaseService {
    private static final String TAG = "GmsDirectTransfer";
    private static final String SERVICE = "com.google.android.gms.smartdevice.directtransfer.internal.ISourceDirectTransferService";
    private static final String CALLBACK = "com.google.android.gms.smartdevice.directtransfer.internal.IDirectTransferCallback";
    private static final String LISTENER = "com.google.android.gms.smartdevice.d2d.internal.IDirectTransferListener";
    private static final int SMART_SETUP_ERROR = 11002;
    private static final String OHEALTH_PACKAGE = "com.heytap.health.international";
    private static final String OHEALTH_SIGNATURE = "b58d9a4ce294abe1ab8e577d20233122b1a49199";
    private static long nextNoticeAt;

    public SourceDirectTransferService() {
        super(TAG, GmsService.SMARTDEVICE_SOURCE_DIRECT_TRANSFER);
    }

    @Override
    public void handleServiceRequest(IGmsCallbacks callback, GetServiceRequest request, GmsService service) throws RemoteException {
        String callingPackage = PackageUtils.getAndCheckCallingPackage(this, request.packageName);
        if (callingPackage == null) {
            throw new SecurityException("Missing calling package");
        }
        boolean showNotice = OHEALTH_PACKAGE.equals(callingPackage)
                && OHEALTH_SIGNATURE.equals(PackageUtils.firstSignatureDigest(this, callingPackage));
        ConnectionInfo info = new ConnectionInfo();
        info.features = new Feature[]{new Feature("source_direct_transfer_api", 1L)};
        callback.onPostInitCompleteWithConnectionInfo(0,
                new TransferBinder(getApplicationContext(), Binder.getCallingUid(), showNotice), info);
    }

    private static synchronized boolean takeNoticeSlot() {
        long now = SystemClock.elapsedRealtime();
        if (now < nextNoticeAt) return false;
        nextNoticeAt = now + 5000;
        return true;
    }

    private static final class TransferBinder extends Binder {
        private final Context context;
        private final int ownerUid;
        private final boolean showNotice;

        TransferBinder(Context context, int ownerUid, boolean showNotice) {
            this.context = context;
            this.ownerUid = ownerUid;
            this.showNotice = showNotice;
            attachInterface(null, SERVICE);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != 1 && code != 2) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(SERVICE);
            if (Binder.getCallingUid() != ownerUid) throw new SecurityException("Wrong transfer client");
            IBinder callback = data.readStrongBinder();
            if (code == 2) {
                data.enforceNoDataAvail();
                acknowledge(callback);
                return true;
            }

            if (data.readInt() != 0) data.setDataPosition(SafeParcelReader.readObjectHeader(data));
            if (data.readInt() != 2) throw new IllegalArgumentException("Expected two transfer pipes");
            try (ParcelFileDescriptor fromWatch = data.readTypedObject(ParcelFileDescriptor.CREATOR);
                 ParcelFileDescriptor toWatch = data.readTypedObject(ParcelFileDescriptor.CREATOR)) {
                IBinder listener = data.readStrongBinder();
                data.enforceNoDataAvail();
                if (listener == null) throw new IllegalArgumentException("Missing transfer listener");
                acknowledge(callback);
                if (showNotice) {
                    // dup so the pipes outlive this transact; observe what the watch actually sends
                    ParcelFileDescriptor fromDup = fromWatch.dup();
                    ParcelFileDescriptor toDup = toWatch.dup();
                    D2dTransferController.startObserver(context, fromDup, toDup, new D2dTransferController.Outcome() {
                        @Override
                        public void onResults(JSONArray results) {
                            try {
                                reportResults(listener, results);
                                Log.i(TAG, "Told the client the copy is done");
                            } catch (RemoteException | RuntimeException e) {
                                Log.w(TAG, "Couldn't deliver the transfer result", e);
                            }
                        }

                        @Override
                        public void onFailed() {
                            try {
                                reportError(listener, "Account copy didn't finish");
                            } catch (RemoteException | RuntimeException e) {
                                Log.w(TAG, "Couldn't deliver the transfer error", e);
                            }
                        }
                    });
                    Log.i(TAG, "Started D2D transfer controller");
                } else {
                    reportUnavailable(listener);
                    Log.i(TAG, "Reported unsupported account copy to the client");
                }
            } catch (IOException e) {
                Log.w(TAG, "Couldn't set up transfer pipes", e);
            }
            return true;
        }

        private void requestNotice(IBinder listener) {
            Intent intent = new Intent(context, AccountTransferNoticeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent notice = PendingIntent.getActivity(context, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT);
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(LISTENER);
                data.writeTypedObject(notice, 0);
                if (listener.transact(2, data, reply, 0)) {
                    reply.readException();
                    Log.i(TAG, "Requested OHealth account transfer popup");
                }
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "Couldn't request the account transfer popup", e);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        private static void acknowledge(IBinder callback) throws RemoteException {
            if (callback == null) return;
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK);
                data.writeTypedObject(Status.SUCCESS, 0);
                callback.transact(1, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        // IDirectTransferListener txn 1, AccountTransferResult[] {2 account {2 name, 3 type}, 3 result (1 = ok, 2 = failed)}
        private static void reportResults(IBinder listener, JSONArray results) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(LISTENER);
                // no null entries, the companion sdk would crash on them
                List<JSONObject> valid = new ArrayList<>();
                for (int i = 0; i < results.length(); i++) {
                    JSONObject result = results.optJSONObject(i);
                    if (result != null && result.optJSONObject("bootstrapAccount") != null) valid.add(result);
                }
                data.writeInt(valid.size());
                for (JSONObject result : valid) {
                    JSONObject account = result.optJSONObject("bootstrapAccount");
                    data.writeInt(1);
                    int start = SafeParcelWriter.writeObjectHeader(data);
                    Parcel accountParcel = Parcel.obtain();
                    try {
                        int accountStart = SafeParcelWriter.writeObjectHeader(accountParcel);
                        SafeParcelWriter.write(accountParcel, 2, account.optString("name"), false);
                        SafeParcelWriter.write(accountParcel, 3, account.optString("type", "com.google"), false);
                        SafeParcelWriter.finishObjectHeader(accountParcel, accountStart);
                        SafeParcelWriter.write(data, 2, accountParcel, false);
                    } finally {
                        accountParcel.recycle();
                    }
                    SafeParcelWriter.write(data, 3, (Integer) result.optInt("RESULT", 2));
                    SafeParcelWriter.finishObjectHeader(data, start);
                }
                if (listener.transact(1, data, reply, 0)) reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        private static void reportUnavailable(IBinder listener) throws RemoteException {
            reportError(listener, "Google account transfer isn't supported by Petal microG.");
        }

        private static void reportError(IBinder listener, String message) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(LISTENER);
                data.writeInt(SMART_SETUP_ERROR);
                data.writeString(message);
                if (listener.transact(3, data, reply, 0)) reply.readException();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }
    }
}
