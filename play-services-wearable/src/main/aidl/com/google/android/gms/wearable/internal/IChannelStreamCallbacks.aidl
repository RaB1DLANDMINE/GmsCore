package com.google.android.gms.wearable.internal;

interface IChannelStreamCallbacks {
    oneway void onChannelClosed(int closeReason, int appSpecificErrorCode) = 1;
}
