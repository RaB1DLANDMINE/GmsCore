package com.google.android.gms.wearable.internal;

// answer path for onRequestReceived; client side fires it oneway
interface IRpcResponseCallback {
    oneway void onRpcResponse(boolean success, in byte[] data) = 0;
}
