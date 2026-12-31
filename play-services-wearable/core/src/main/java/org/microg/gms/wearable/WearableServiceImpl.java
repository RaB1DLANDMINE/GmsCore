/*
 * Copyright (C) 2013-2019 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.wearable;

import java.io.IOException;
import com.google.android.gms.wearable.internal.IChannelStreamCallbacks;
import com.google.android.gms.wearable.internal.ChannelSendFileResponse;
import com.google.android.gms.wearable.internal.ChannelReceiveFileResponse;
import com.google.android.gms.wearable.internal.GetChannelOutputStreamResponse;
import com.google.android.gms.wearable.internal.GetChannelInputStreamResponse;
import com.google.android.gms.wearable.internal.CloseChannelResponse;
import com.google.android.gms.wearable.internal.OpenChannelResponse;
import com.google.android.gms.wearable.internal.ChannelParcelable;
import java.util.Map;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.wearable.WearableStatusCodes;
import com.google.android.gms.wearable.internal.GetNodeIdResponse;
import com.google.android.gms.wearable.internal.GetCompanionPackageForNodeResponse;
import com.google.android.gms.wearable.internal.RpcResponse;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Base64;
import android.util.Log;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.ConnectionConfiguration;
import com.google.android.gms.wearable.internal.*;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class WearableServiceImpl extends IWearableService.Stub {
    private static final String TAG = "GmsWearSvcImpl";
    static final String DESCRIPTOR_NAME = "com.google.android.gms.wearable.internal.IWearableService";

    private final Context context;
    private final String packageName;
    private final WearableImpl wearable;
    private final Handler mainHandler;
    private final CapabilityManager capabilities;

    public WearableServiceImpl(Context context, WearableImpl wearable, String packageName) {
        this.context = context;
        this.wearable = wearable;
        // repacked watch twins (<pkg>.petalwear) speak as <pkg>
        this.packageName = wearable.canonicalPackage(packageName);
        this.capabilities = new CapabilityManager(context, wearable, this.packageName);
        this.mainHandler = new Handler(context.getMainLooper());
    }

    private void postMain(IWearableCallbacks callbacks, RemoteExceptionRunnable runnable) {
        mainHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                runnable.run();
            }
        });
    }

    private void postNetwork(IWearableCallbacks callbacks, RemoteExceptionRunnable runnable) {
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                runnable.run();
            }
        });
    }

    /*
     * Config
     */

    @Override
    public void putConfig(IWearableCallbacks callbacks, final ConnectionConfiguration config) throws RemoteException {
        postMain(callbacks, () -> {
            wearable.createConnection(config);
            callbacks.onStatus(Status.SUCCESS);
        });
    }

    @Override
    public void deleteConfig(IWearableCallbacks callbacks, final String name) throws RemoteException {
        postMain(callbacks, () -> {
            wearable.deleteConnection(name);
            callbacks.onStatus(Status.SUCCESS);
        });
    }

    @Override
    public void getConfigs(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "getConfigs");
        postMain(callbacks, () -> {
            try {
                callbacks.onGetConfigsResponse(new GetConfigsResponse(0, wearable.getConfigurations()));
            } catch (Exception e) {
                callbacks.onGetConfigsResponse(new GetConfigsResponse(8, new ConnectionConfiguration[0]));
            }
        });
    }


    @Override
    public void enableConfig(IWearableCallbacks callbacks, final String name) throws RemoteException {
        Log.d(TAG, "enableConfig: " + name);
        postMain(callbacks, () -> {
            wearable.enableConnection(name);
            callbacks.onStatus(Status.SUCCESS);
        });
    }

    @Override
    public void disableConfig(IWearableCallbacks callbacks, final String name) throws RemoteException {
        Log.d(TAG, "disableConfig: " + name);
        postMain(callbacks, () -> {
            wearable.disableConnection(name);
            callbacks.onStatus(Status.SUCCESS);
        });
    }

    /*
     * DataItems
     */

    @Override
    public void putData(IWearableCallbacks callbacks, final PutDataRequest request) throws RemoteException {
        Log.d(TAG, "putData: " + request.toString(true));
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                DataItemRecord record = wearable.putData(request, packageName);
                callbacks.onPutDataResponse(new PutDataResponse(0, record.toParcelable()));
            }
        });
    }

    @Override
    public void getDataItem(IWearableCallbacks callbacks, final Uri uri) throws RemoteException {
        Log.d(TAG, "getDataItem: " + uri);
        postMain(callbacks, () -> {
            DataItemRecord record = wearable.getDataItemByUri(uri, packageName);
            if (record != null) {
                callbacks.onGetDataItemResponse(new GetDataItemResponse(0, record.toParcelable()));
            } else {
                callbacks.onGetDataItemResponse(new GetDataItemResponse(0, null));
            }
        });
    }

    @Override
    public void getDataItems(final IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "getDataItems: " + callbacks);
        postMain(callbacks, () -> {
            callbacks.onDataItemChanged(wearable.getDataItemsAsHolder(packageName));
        });
    }

    @Override
    public void getDataItemsByUri(IWearableCallbacks callbacks, Uri uri) throws RemoteException {
        getDataItemsByUriWithFilter(callbacks, uri, 0);
    }

    @Override
    public void getDataItemsByUriWithFilter(IWearableCallbacks callbacks, final Uri uri, int typeFilter) throws RemoteException {
        Log.d(TAG, "getDataItemsByUri: " + uri);
        postMain(callbacks, () -> {
            callbacks.onDataItemChanged(wearable.getDataItemsByUriAsHolder(uri, packageName));
        });
    }

    @Override
    public void deleteDataItems(IWearableCallbacks callbacks, Uri uri) throws RemoteException {
        deleteDataItemsWithFilter(callbacks, uri, 0);
    }

    @Override
    public void deleteDataItemsWithFilter(IWearableCallbacks callbacks, final Uri uri, int typeFilter) throws RemoteException {
        Log.d(TAG, "deleteDataItems: " + uri);
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                callbacks.onDeleteDataItemsResponse(new DeleteDataItemsResponse(0, wearable.deleteDataItems(uri, packageName)));
            }
        });
    }

    @Override
    public void sendMessage(IWearableCallbacks callbacks, final String targetNodeId, final String path, final byte[] data) throws RemoteException {
        Log.d(TAG, "sendMessage: " + targetNodeId + " / " + path + ": " + (data == null ? null : Base64.encodeToString(data, Base64.NO_WRAP)));
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                SendMessageResponse sendMessageResponse = new SendMessageResponse();
                try {
                    sendMessageResponse.requestId = wearable.sendMessage(packageName, targetNodeId, path, data);
                    if (sendMessageResponse.requestId == -1) {
                        sendMessageResponse.statusCode = 4000;
                    }
                } catch (Exception e) {
                    sendMessageResponse.statusCode = 8;
                }
                mainHandler.post(() -> {
                    try {
                        callbacks.onSendMessageResponse(sendMessageResponse);
                    } catch (RemoteException e) {
                        e.printStackTrace();
                    }
                });
            }
        });
    }

    @Override
    public void sendRequest(IWearableCallbacks callbacks, final String targetNodeId, final String path, final byte[] data) throws RemoteException {
        Log.d(TAG, "sendRequest: " + targetNodeId + " / " + path);
        wearable.networkHandler.post(() -> {
            int requestId;
            try {
                requestId = wearable.sendRequest(packageName, targetNodeId, path, data, callbacks);
            } catch (Exception e) {
                Log.w(TAG, "sendRequest blew up", e);
                requestId = -1;
            }
            if (requestId == -1) {
                try {
                    callbacks.onRpcResponse(new RpcResponse(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED, -1, null));
                } catch (RemoteException ignored) {
                }
            }
        });
    }

    @Override
    public void getCompanionPackageForNode(IWearableCallbacks callbacks, String nodeId) throws RemoteException {
        // the "companion" for our watch node is just the same app on the phone side, wear os app is the classic answer
        postMain(callbacks, () -> callbacks.onGetCompanionPackageForNodeResponse(new GetCompanionPackageForNodeResponse(
                wearable.isConnected(nodeId) ? CommonStatusCodes.SUCCESS : WearableStatusCodes.TARGET_NODE_NOT_CONNECTED,
                wearable.isConnected(nodeId) ? "com.google.android.wearable.app" : null)));
    }

    @Override
    public void getNodeId(IWearableCallbacks callbacks, String address) throws RemoteException {
        // bt address -> node id; our watch has no bt address at all
        postMain(callbacks, () -> callbacks.onGetNodeIdResponse(new GetNodeIdResponse(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED, null)));
    }

    @Override
    public void getFdForAsset(IWearableCallbacks callbacks, final Asset asset) throws RemoteException {
        Log.d(TAG, "getFdForAsset " + asset);
        postMain(callbacks, () -> {
            // TODO: Access control
            try {
                callbacks.onGetFdForAssetResponse(new GetFdForAssetResponse(0, ParcelFileDescriptor.open(wearable.createAssetFile(asset.getDigest()), ParcelFileDescriptor.MODE_READ_ONLY)));
            } catch (FileNotFoundException e) {
                callbacks.onGetFdForAssetResponse(new GetFdForAssetResponse(8, null));
            }
        });
    }

    @Override
    public void optInCloudSync(IWearableCallbacks callbacks, boolean enable) throws RemoteException {
        callbacks.onStatus(Status.SUCCESS);
    }

    @Override
    @Deprecated
    public void getCloudSyncOptInDone(IWearableCallbacks callbacks) throws RemoteException {
        callbacks.onGetCloudSyncOptInOutDoneResponse(new GetCloudSyncOptInOutDoneResponse(CommonStatusCodes.SUCCESS, true));
    }

    @Override
    public void setCloudSyncSetting(IWearableCallbacks callbacks, boolean enable) throws RemoteException {
        // no cloud sync here lol, just say ok so callers dont hang
        callbacks.onStatus(Status.SUCCESS);
    }

    @Override
    public void getCloudSyncSetting(IWearableCallbacks callbacks) throws RemoteException {
        callbacks.onGetCloudSyncSettingResponse(new GetCloudSyncSettingResponse(0, false));
    }

    @Override
    public void getCloudSyncOptInStatus(IWearableCallbacks callbacks) throws RemoteException {
        // ohealth tos step sits on "Initializing" forever without this reply
        callbacks.onGetCloudSyncOptInStatusResponse(new GetCloudSyncOptInStatusResponse(CommonStatusCodes.SUCCESS, true, false));
    }

    @Override
    public void sendRemoteCommand(IWearableCallbacks callbacks, byte b) throws RemoteException {
        Log.d(TAG, "unimplemented Method: sendRemoteCommand: " + b);
    }

    @Override
    public void getLocalNode(IWearableCallbacks callbacks) throws RemoteException {
        postMain(callbacks, () -> {
            try {
                callbacks.onGetLocalNodeResponse(new GetLocalNodeResponse(0, new NodeParcelable(wearable.getLocalNodeId(), wearable.getLocalNodeName(), 0, true)));
            } catch (Exception e) {
                callbacks.onGetLocalNodeResponse(new GetLocalNodeResponse(8, null));
            }
        });
    }

    @Override
    public void getConnectedNodes(IWearableCallbacks callbacks) throws RemoteException {
        postMain(callbacks, () -> {
            callbacks.onGetConnectedNodesResponse(new GetConnectedNodesResponse(0, wearable.getConnectedNodesParcelableList()));
        });
    }

    /*
     * Capability
     */

    @Override
    public void getConnectedCapability(IWearableCallbacks callbacks, String capability, int nodeFilter) throws RemoteException {
        Log.d(TAG, "getConnectedCapability " + capability + ", " + nodeFilter);
        postNetwork(callbacks, () -> {
            CapabilityInfoParcelable capabilityInfo = new CapabilityInfoParcelable(capability, nodesFor(capabilities.getNodesForCapability(capability), nodeFilter));
            callbacks.onGetCapabilityResponse(new GetCapabilityResponse(0, capabilityInfo));
        });
    }

    // FILTER_ALL = 0, FILTER_REACHABLE = 1. never hand back ourselves, apps message whatever node they get
    private List<NodeParcelable> nodesFor(Set<String> hosts, int nodeFilter) {
        List<NodeParcelable> nodes = new ArrayList<>();
        for (String host : hosts) {
            if (host.equals(wearable.getLocalNodeId())) continue;
            boolean connected = wearable.isConnected(host);
            if (nodeFilter == 1 && !connected) continue;
            nodes.add(new NodeParcelable(host, wearable.getNodeName(host), 1, connected));
        }
        return nodes;
    }

    @Override
    public void getAllCapabilities(IWearableCallbacks callbacks, int nodeFilter) throws RemoteException {
        Log.d(TAG, "getAllCapabilities: " + nodeFilter);
        postNetwork(callbacks, () -> {
            List<CapabilityInfoParcelable> infos = new ArrayList<>();
            for (Map.Entry<String, Set<String>> entry : capabilities.getAllCapabilities().entrySet()) {
                List<NodeParcelable> nodes = nodesFor(entry.getValue(), nodeFilter);
                if (!nodes.isEmpty()) infos.add(new CapabilityInfoParcelable(entry.getKey(), nodes));
            }
            callbacks.onGetAllCapabilitiesResponse(new GetAllCapabilitiesResponse(0, infos));
        });
    }

    @Override
    public void addLocalCapability(IWearableCallbacks callbacks, String capability) throws RemoteException {
        Log.d(TAG, "addLocalCapability: " + capability);
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                callbacks.onAddLocalCapabilityResponse(new AddLocalCapabilityResponse(capabilities.add(capability)));
            }
        });
    }

    @Override
    public void removeLocalCapability(IWearableCallbacks callbacks, String capability) throws RemoteException {
        Log.d(TAG, "removeLocalCapability: " + capability);
        this.wearable.networkHandler.post(new CallbackRunnable(callbacks) {
            @Override
            public void run(IWearableCallbacks callbacks) throws RemoteException {
                callbacks.onRemoveLocalCapabilityResponse(new RemoveLocalCapabilityResponse(capabilities.remove(capability)));
            }
        });
    }

    @Override
    public void addListener(IWearableCallbacks callbacks, AddListenerRequest request) throws RemoteException {
        if (request.listener != null) {
            wearable.addListener(packageName, request.listener, request.intentFilters);
        }
        callbacks.onStatus(Status.SUCCESS);
    }

    @Override
    public void removeListener(IWearableCallbacks callbacks, RemoveListenerRequest request) throws RemoteException {
        wearable.removeListener(request.listener);
        callbacks.onStatus(Status.SUCCESS);
    }

    @Override
    public void getStorageInformation(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "unimplemented Method: getStorageInformation");
    }

    @Override
    public void clearStorage(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "unimplemented Method: clearStorage");
    }

    @Override
    public void endCall(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "unimplemented Method: endCall");
    }

    @Override
    public void acceptRingingCall(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "unimplemented Method: acceptRingingCall");
    }

    @Override
    public void silenceRinger(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "unimplemented Method: silenceRinger");
    }

    /*
     * Apple Notification Center Service
     */

    @Override
    public void injectAncsNotificationForTesting(IWearableCallbacks callbacks, AncsNotificationParcelable notification) throws RemoteException {
        Log.d(TAG, "unimplemented Method: injectAncsNotificationForTesting: " + notification);
    }

    @Override
    public void doAncsPositiveAction(IWearableCallbacks callbacks, int i) throws RemoteException {
        Log.d(TAG, "unimplemented Method: doAncsPositiveAction: " + i);
    }

    @Override
    public void doAncsNegativeAction(IWearableCallbacks callbacks, int i) throws RemoteException {
        Log.d(TAG, "unimplemented Method: doAncsNegativeAction: " + i);
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd == null) return;
        try {
            fd.close();
        } catch (IOException ignored) {
        }
    }

    // ---- channels ----

    @Override
    public void openChannel(IWearableCallbacks callbacks, String targetNodeId, String path) throws RemoteException {
        wearable.networkHandler.post(() -> openChannelDuringReconnect(callbacks, targetNodeId, path, 20));
    }

    private void openChannelDuringReconnect(IWearableCallbacks callbacks, String targetNodeId, String path, int retries) {
        if (!callbacks.asBinder().isBinderAlive()) return;
        if (retries > 0 && !wearable.isConnected(targetNodeId) && wearable.canReconnectBluetoothPeer(targetNodeId)) {
            // OHealth can beat the Bluetooth reconnect by a hair.
            wearable.networkHandler.postDelayed(() -> openChannelDuringReconnect(callbacks, targetNodeId, path, retries - 1), 250);
            return;
        }
        ChannelParcelable channel = wearable.channels.open(packageName, targetNodeId, path);
        try {
            callbacks.onOpenChannelResponse(new OpenChannelResponse(channel != null ? 0 : WearableStatusCodes.TARGET_NODE_NOT_CONNECTED, channel));
        } catch (RemoteException ignored) {
            if (channel != null) wearable.channels.close(packageName, channel.token, 0);
        }
    }

    @Override
    public void closeChannel(IWearableCallbacks callbacks, String token) throws RemoteException {
        postNetwork(callbacks, () -> callbacks.onCloseChannelResponse(new CloseChannelResponse(
                wearable.channels.close(packageName, token, 0) ? 0 : WearableStatusCodes.INVALID_TARGET_NODE)));
    }

    @Override
    public void closeChannelWithError(IWearableCallbacks callbacks, String token, int errorCode) throws RemoteException {
        postNetwork(callbacks, () -> callbacks.onCloseChannelWithErrorResponse(new CloseChannelResponse(
                wearable.channels.close(packageName, token, errorCode) ? 0 : WearableStatusCodes.INVALID_TARGET_NODE)));
    }

    @Override
    public void getChannelInputStream(IWearableCallbacks callbacks, IChannelStreamCallbacks channelCallbacks, String token) throws RemoteException {
        postNetwork(callbacks, () -> {
            ParcelFileDescriptor fd = null;
            try {
                fd = wearable.channels.inputStream(packageName, token, channelCallbacks);
            } catch (IOException e) {
                Log.w(TAG, "input pipe failed", e);
            }
            try {
                callbacks.onGetChannelInputStreamResponse(new GetChannelInputStreamResponse(fd != null ? 0 : CommonStatusCodes.INTERNAL_ERROR, fd));
            } finally {
                // binder dup'd it for the app; our copy kept the pipe open, so no EOF ever reached the pump
                closeQuietly(fd);
            }
        });
    }

    @Override
    public void getChannelOutputStream(IWearableCallbacks callbacks, IChannelStreamCallbacks channelCallbacks, String token) throws RemoteException {
        postNetwork(callbacks, () -> {
            ParcelFileDescriptor fd = null;
            try {
                fd = wearable.channels.outputStream(packageName, token, channelCallbacks);
            } catch (IOException e) {
                Log.w(TAG, "output pipe failed", e);
            }
            try {
                callbacks.onGetChannelOutputStreamResponse(new GetChannelOutputStreamResponse(fd != null ? 0 : CommonStatusCodes.INTERNAL_ERROR, fd, false));
            } finally {
                // binder dup'd it for the app; our copy kept the pipe open, so no EOF ever reached the pump
                closeQuietly(fd);
            }
        });
    }

    @Override
    public void writeChannelInputToFd(IWearableCallbacks callbacks, String token, ParcelFileDescriptor fd) throws RemoteException {
        // receiveFile: done is signalled to the app via onInputClosed, not here
        postNetwork(callbacks, () -> callbacks.onChannelReceiveFileResponse(new ChannelReceiveFileResponse(
                wearable.channels.receiveFile(packageName, token, fd) ? 0 : CommonStatusCodes.INTERNAL_ERROR)));
    }

    @Override
    public void readChannelOutputFromFd(IWearableCallbacks callbacks, String token, ParcelFileDescriptor fd, long offset, long length) throws RemoteException {
        postNetwork(callbacks, () -> {
            boolean started = wearable.channels.sendFile(packageName, token, fd, offset, length, () -> {
                try {
                    callbacks.onChannelSendFileResponse(new ChannelSendFileResponse(0));
                } catch (RemoteException ignored) {
                }
            });
            if (!started) callbacks.onChannelSendFileResponse(new ChannelSendFileResponse(CommonStatusCodes.INTERNAL_ERROR));
        });
    }

    @Override
    public void notifyChannelFlushed(IWearableCallbacks callbacks, String token) throws RemoteException {
        // our pump forwards as soon as the app writes, nothing sits around to flush
        postNetwork(callbacks, () -> callbacks.onStatus(wearable.channels.exists(packageName, token) ? Status.SUCCESS : Status.INTERNAL_ERROR));
    }

    @Override
    public void syncWifiCredentials(IWearableCallbacks callbacks) throws RemoteException {
        // watch setup sits on a spinner till this answers. no wifi handoff yet, ok anyway
        Log.d(TAG, "syncWifiCredentials: faking ok");
        callbacks.onStatus(Status.SUCCESS);
    }

    /*
     * Connection deprecated
     */

    @Override
    @Deprecated
    public void putConnection(IWearableCallbacks callbacks, ConnectionConfiguration config) throws RemoteException {
        Log.d(TAG, "putConnection: " + config);
        postMain(callbacks, () -> {
            wearable.createConnection(config);
            callbacks.onStatus(Status.SUCCESS);
        });
    }

    @Override
    @Deprecated
    public void getConnection(IWearableCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "getConfig");
        postMain(callbacks, () -> {
            ConnectionConfiguration[] configurations = wearable.getConfigurations();
            if (configurations == null || configurations.length == 0) {
                callbacks.onGetConfigResponse(new GetConfigResponse(1, new ConnectionConfiguration(null, null, 0, 0, false)));
            } else {
                callbacks.onGetConfigResponse(new GetConfigResponse(0, configurations[0]));
            }
        });
    }

    @Override
    @Deprecated
    public void enableConnection(IWearableCallbacks callbacks) throws RemoteException {
        postMain(callbacks, () -> {
            ConnectionConfiguration[] configurations = wearable.getConfigurations();
            if (configurations.length > 0) {
                enableConfig(callbacks, configurations[0].name);
            }
        });
    }

    @Override
    @Deprecated
    public void disableConnection(IWearableCallbacks callbacks) throws RemoteException {
        postMain(callbacks, () -> {
            ConnectionConfiguration[] configurations = wearable.getConfigurations();
            if (configurations.length > 0) {
                disableConfig(callbacks, configurations[0].name);
            }
        });
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (super.onTransact(code, data, reply, flags)) return true;
        // ConsentClient lives in raw txn land, see WearConsentStore
        if (WearConsentStore.handle(context, code, data, reply)) return true;
        // 59 = sendMessage, 60 = sendRequest, both with MessageOptions on the end. only a priority in there, we have one lane anyway
        if (code == 59 || code == 60) {
            data.setDataPosition(0);
            data.enforceInterface(DESCRIPTOR);
            IWearableCallbacks cb = IWearableCallbacks.Stub.asInterface(data.readStrongBinder());
            String nodeId = data.readString();
            String path = data.readString();
            byte[] payload = data.createByteArray();
            if (code == 59) sendMessage(cb, nodeId, path, payload);
            else sendRequest(cb, nodeId, path, payload);
            if (reply != null) reply.writeNoException();
            return true;
        }
        // 106-109 = ClearcutLoggingClient (counter/logEvent/timer/flush), companion sdk awaits the task. eat it, say ok
        if (code >= 106 && code <= 109) {
            data.setDataPosition(0);
            data.enforceInterface(DESCRIPTOR);
            IWearableCallbacks cb = IWearableCallbacks.Stub.asInterface(data.readStrongBinder());
            if (cb != null) cb.onStatus(Status.SUCCESS);
            if (reply != null) reply.writeNoException();
            return true;
        }
        Log.d(TAG, "onTransact [unknown]: " + code + ", " + data + ", " + flags);
        return false;
    }

    public abstract class CallbackRunnable implements Runnable {
        private IWearableCallbacks callbacks;

        public CallbackRunnable(IWearableCallbacks callbacks) {
            this.callbacks = callbacks;
        }

        @Override
        public void run() {
            try {
                run(callbacks);
            } catch (RemoteException e) {
                mainHandler.post(() -> {
                    try {
                        callbacks.onStatus(Status.CANCELED);
                    } catch (RemoteException e2) {
                        Log.w(TAG, e);
                    }
                });
            }
        }

        public abstract void run(IWearableCallbacks callbacks) throws RemoteException;
    }

    public interface RemoteExceptionRunnable {
        void run() throws RemoteException;
    }
}
