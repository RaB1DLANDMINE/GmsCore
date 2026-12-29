package org.microg.gms.wearable;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.microg.gms.checkin.LastCheckinInfo;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** The small subset of the GMS Wear Wallet proxy served by the phone node. */
final class TapAndPayWearProxy {
    private static final String TAG = "GmsWearWalletProxy";

    private TapAndPayWearProxy() { }

    /** Answer the read-only state query from the phone when this node is the local watch profile. */
    static byte[] watchState(Context context, byte[] request) {
        String requestedAccount = stateAccount(request);
        if (requestedAccount == null) return null;

        String activeAccount = null;
        for (Account account : AccountManager.get(context).getAccountsByType("com.google")) {
            if (requestedAccount.equals(account.name)) {
                activeAccount = account.name;
                break;
            }
        }

        ByteArrayOutputStream response = new ByteArrayOutputStream();
        if (activeAccount != null) writeBytes(response, 2, activeAccount.getBytes(StandardCharsets.UTF_8));
        long androidId = LastCheckinInfo.read(context).getAndroidId();
        if (androidId != 0) writeVarintField(response, 3, androidId);
        ByteArrayOutputStream state = new ByteArrayOutputStream();
        if (activeAccount != null) writeBytes(state, 6, activeAccount.getBytes(StandardCharsets.UTF_8));
        writeBytes(response, 5, state.toByteArray());
        Log.i(TAG, "local watch state: accountPresent=" + (activeAccount != null)
                + " checkinPresent=" + (androidId != 0));
        return response.toByteArray();
    }

    private static String stateAccount(byte[] request) {
        if (request == null || request.length > 4096) return null;
        int[] offset = {0};
        try {
            while (offset[0] < request.length) {
                long tag = varint(request, offset);
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == 2) {
                    byte[] query = readBytes(request, offset);
                    int[] inner = {0};
                    while (inner[0] < query.length) {
                        long innerTag = varint(query, inner);
                        int innerField = (int) (innerTag >>> 3);
                        int innerWire = (int) (innerTag & 7);
                        if (innerField == 1 && innerWire == 2) {
                            String name = new String(readBytes(query, inner), StandardCharsets.UTF_8);
                            return name.isEmpty() ? null : name;
                        }
                        skip(query, inner, innerWire);
                    }
                    return null;
                }
                skip(request, offset, wire);
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        return null;
    }

    private static byte[] readBytes(byte[] data, int[] offset) {
        long length = varint(data, offset);
        if (length < 0 || length > data.length - offset[0]) throw new IllegalArgumentException("invalid length");
        byte[] result = new byte[(int) length];
        System.arraycopy(data, offset[0], result, 0, result.length);
        offset[0] += result.length;
        return result;
    }

    private static void skip(byte[] data, int[] offset, int wire) {
        switch (wire) {
            case 0: varint(data, offset); break;
            case 1: offset[0] += 8; break;
            case 2: readBytes(data, offset); break;
            case 5: offset[0] += 4; break;
            default: throw new IllegalArgumentException("invalid wire type");
        }
        if (offset[0] > data.length) throw new IllegalArgumentException("truncated field");
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, (long) field << 3);
        writeVarint(out, value);
    }

    private static void writeBytes(ByteArrayOutputStream out, int field, byte[] value) {
        writeVarint(out, ((long) field << 3) | 2);
        writeVarint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write(((int) value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }

    /** Returns null for operations that still need a phone-side implementation. */
    static byte[] handle(Context context, String watchNodeId, byte[] request) {
        int operation = operation(request);
        Log.i(TAG, "Wallet proxy request operation=" + operation + " bytes=" + request.length);
        if (operation == 4) {
            // ShowWearCardManagementView: stock opens its phone-side card
            // management activity and immediately acknowledges the handoff.
            // The existing microG setup activity is the phone's card entry.
            Intent intent = new Intent("com.google.android.gms.tapandpay.ACTION_TOKENIZE_PAN")
                    .setPackage(context.getPackageName())
                    .putExtra("org.microg.gms.tapandpay.WEAR_HANDOFF", true)
                    .putExtra("org.microg.gms.tapandpay.WEAR_NODE_ID", watchNodeId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            try {
                context.startActivity(intent);
                Log.i(TAG, "opened phone card setup for Wear Wallet");
                // hqxl field 6 = hqxc { field 1: true }
                return new byte[]{0x32, 0x02, 0x08, 0x01};
            } catch (RuntimeException e) {
                Log.w(TAG, "could not open phone card setup", e);
                return new byte[]{0x32, 0x00};
            }
        }
        if (operation == 20) {
            // Show token activation on phone (hqzg). Stock opens TokenizePanActivity
            // for the card already stored on the watch and acknowledges with hqxa.
            Intent intent = new Intent("org.microg.gms.tapandpay.ACTIVATE_WEAR_CARD")
                    .setPackage(context.getPackageName())
                    .putExtra("org.microg.gms.tapandpay.WEAR_NODE_ID", watchNodeId)
                    .putExtra("org.microg.gms.tapandpay.WEAR_ACTIVATION_REQUEST", request)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            try {
                context.startActivity(intent);
                Log.i(TAG, "opened phone verification for Wear Wallet token");
                // hqxl field 17 = empty hqxa acknowledgement.
                return new byte[]{(byte) 0x8a, 0x01, 0x00};
            } catch (RuntimeException e) {
                Log.w(TAG, "could not open phone watch-card verification", e);
                return null;
            }
        }
        if (operation == 59) {
            // Stock WearProxyChimeraService.i() answers GetSortOrder (request
            // field 59) with response field 54. An empty hqwc means there are
            // no phone-side sort overrides; Wallet can use its own order.
            return new byte[]{(byte) 0xb2, 0x03, 0x00};
        }
        return null;
    }

    /** Find the oneof operation at the top level without logging account data. */
    private static int operation(byte[] data) {
        int[] offset = {0};
        try {
            while (offset[0] < data.length) {
                long tag = varint(data, offset);
                int field = (int) (tag >>> 3);
                int wireType = (int) (tag & 7);
                if (field == 0) return -1;
                if (field >= 4 && field != 22 && field != 58) return field;
                switch (wireType) {
                    case 0:
                        varint(data, offset);
                        break;
                    case 1:
                        offset[0] += 8;
                        break;
                    case 2:
                        long length = varint(data, offset);
                        if (length < 0 || length > data.length - offset[0]) return -1;
                        offset[0] += (int) length;
                        break;
                    case 5:
                        offset[0] += 4;
                        break;
                    default:
                        return -1;
                }
                if (offset[0] > data.length) return -1;
            }
        } catch (IllegalArgumentException e) {
            return -1;
        }
        return -1;
    }

    private static long varint(byte[] data, int[] offset) {
        long value = 0;
        for (int shift = 0; shift < 64 && offset[0] < data.length; shift += 7) {
            int next = data[offset[0]++] & 0xff;
            value |= (long) (next & 0x7f) << shift;
            if ((next & 0x80) == 0) return value;
        }
        throw new IllegalArgumentException("invalid varint");
    }
}
