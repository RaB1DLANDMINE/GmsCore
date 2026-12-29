package org.microg.gms.wearable;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import com.google.android.gms.common.internal.safeparcel.SafeParcelReader;
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter;

// wear setup consent bits. real gms keeps these server side, we just jam em in prefs
public class WearConsentStore {
    private static final String TAG = "GmsWearConsent";
    private static final String PREFS = "wear_consent";
    private static final String CALLBACKS = "com.google.android.gms.wearable.internal.IWearableCallbacks";
    // IWearableCallbacks txn for ConsentInfo reply (aidl 37), found in ohealth's stub switch
    private static final int TX_ON_CONSENT_INFO = 38;

    public static void setTosAccepted(Context context, boolean accepted) {
        // commit not apply, tos activity is in :ui and dies right after
        prefs(context).edit().putBoolean("tos", accepted).putLong("updated", System.currentTimeMillis()).commit();
    }

    private static SharedPreferences prefs(Context context) {
        // multi_process = reread from disk, :ui writes and the wear svc process reads. deprecated, dont care
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS);
    }

    // returns true if we ate the txn. codes are from the client proxy (zzkh), not our aidl
    public static boolean handle(Context context, int code, Parcel data, Parcel reply) throws RemoteException {
        switch (code) {
            case 65:  // getConsentStatus
            case 104: // getConsentStatusForWatch(nodeId)
            {
                data.setDataPosition(0); // stub already ate the token, rewind or enforce shits itself
                data.enforceInterface(WearableServiceImpl.DESCRIPTOR_NAME);
                IBinder cb = data.readStrongBinder();
                String nodeId = null;
                if (code == 104) nodeId = readFirstString(data);
                sendConsentInfo(context, cb, nodeId);
                break;
            }
            case 71: // recordOptIn {1 str, 2 int type, 3 bool, 4 nodeId}
            {
                data.setDataPosition(0);
                data.enforceInterface(WearableServiceImpl.DESCRIPTOR_NAME);
                IBinder cb = data.readStrongBinder();
                recordOptIn(context, data);
                sendOk(cb);
                break;
            }
            case 66:  // recordAccount
            case 70:  // recordAccountSupervised
            case 102: // migrateToConsentsPerWatch
            case 105: // recordConsentUntetheredSupervisedAccountTransfer
            {
                data.setDataPosition(0);
                data.enforceInterface(WearableServiceImpl.DESCRIPTOR_NAME);
                sendOk(data.readStrongBinder());
                break;
            }
            default:
                return false;
        }
        if (reply != null) reply.writeNoException();
        return true;
    }

    private static String readFirstString(Parcel data) {
        if (data.readInt() == 0) return null;
        int end = SafeParcelReader.readObjectHeader(data);
        String s = null;
        while (data.dataPosition() < end) {
            int header = SafeParcelReader.readHeader(data);
            if (SafeParcelReader.getFieldId(header) == 1) s = SafeParcelReader.readString(data, header);
            else SafeParcelReader.skip(data, header);
        }
        data.setDataPosition(end);
        return s;
    }

    private static void recordOptIn(Context context, Parcel data) {
        if (data.readInt() == 0) return;
        int end = SafeParcelReader.readObjectHeader(data);
        int type = -1;
        boolean on = false;
        while (data.dataPosition() < end) {
            int header = SafeParcelReader.readHeader(data);
            switch (SafeParcelReader.getFieldId(header)) {
                case 2: type = SafeParcelReader.readInt(data, header); break;
                case 3: on = SafeParcelReader.readBool(data, header); break;
                default: SafeParcelReader.skip(data, header);
            }
        }
        data.setDataPosition(end);
        Log.d(TAG, "recordOptIn type=" + type + " on=" + on);
        if (type >= 1 && type <= 3) {
            prefs(context).edit().putBoolean("optin" + type, on).putLong("updated", System.currentTimeMillis()).apply();
        }
    }

    private static void sendConsentInfo(Context context, IBinder cb, String nodeId) throws RemoteException {
        if (cb == null) return;
        SharedPreferences p = prefs(context);
        Parcel out = Parcel.obtain();
        try {
            out.writeInterfaceToken(CALLBACKS);
            out.writeInt(1);
            int start = SafeParcelWriter.writeObjectHeader(out);
            SafeParcelWriter.write(out, 1, (Integer) 0);
            SafeParcelWriter.write(out, 2, (Boolean) p.getBoolean("tos", false));
            SafeParcelWriter.write(out, 3, (Boolean) p.getBoolean("optin1", false));
            SafeParcelWriter.write(out, 4, (Boolean) p.getBoolean("optin2", false));
            SafeParcelWriter.write(out, 5, (Boolean) p.getBoolean("optin3", false));
            if (nodeId != null) SafeParcelWriter.write(out, 7, nodeId, false);
            SafeParcelWriter.write(out, 8, (Long) p.getLong("updated", System.currentTimeMillis()));
            SafeParcelWriter.finishObjectHeader(out, start);
            Log.d(TAG, "consent info -> tos=" + p.getBoolean("tos", false) + " node=" + nodeId);
            cb.transact(TX_ON_CONSENT_INFO, out, null, IBinder.FLAG_ONEWAY);
        } finally {
            out.recycle();
        }
    }

    private static void sendOk(IBinder cb) throws RemoteException {
        if (cb == null) return;
        com.google.android.gms.wearable.internal.IWearableCallbacks.Stub.asInterface(cb)
                .onStatus(com.google.android.gms.common.api.Status.SUCCESS);
    }
}
