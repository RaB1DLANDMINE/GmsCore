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

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.gms.common.data.DataHolder;
import com.google.android.gms.wearable.Asset;
import com.google.android.gms.wearable.ConnectionConfiguration;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.wearable.internal.IRpcResponseCallback;
import com.google.android.gms.wearable.internal.IWearableCallbacks;
import com.google.android.gms.wearable.internal.IWearableListener;
import com.google.android.gms.wearable.internal.RpcResponse;
import com.google.android.gms.wearable.internal.MessageEventParcelable;
import com.google.android.gms.wearable.internal.NodeParcelable;
import com.google.android.gms.wearable.internal.PutDataRequest;

import org.microg.gms.common.Constants;
import org.microg.gms.common.PackageUtils;
import org.microg.gms.common.RemoteListenerProxy;
import org.microg.gms.common.Utils;
import org.microg.wearable.SocketConnectionThread;
import org.microg.wearable.StreamWearableConnection;
import org.microg.wearable.WearableConnection;
import org.microg.wearable.proto.AckAsset;
import org.microg.wearable.proto.AppKey;
import org.microg.wearable.proto.AppKeys;
import org.microg.wearable.proto.Connect;
import org.microg.wearable.proto.FetchAsset;
import org.microg.wearable.proto.FilePiece;
import org.microg.wearable.proto.Request;
import org.microg.wearable.proto.RootMessage;
import org.microg.wearable.proto.SetAsset;
import org.microg.wearable.proto.SetDataItem;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import okio.ByteString;

public class WearableImpl {

    private static final String TAG = "GmsWear";

    private static final int WEAR_TCP_PORT = 5601;

    // rpc flavour riding in Request.unknown5; only our own local link speaks this
    static final int RPC_REQUEST = 1;
    static final int RPC_REPLY_OK = 2;
    static final int RPC_REPLY_FAIL = 3;
    private static final long RPC_TIMEOUT_MS = 30000;
    private static final int RPC_GENERATION = 0;
    private static final int RPC_RESPONSE_OFFSET = 31 * (RPC_GENERATION + 527);

    private static WearableImpl instance;

    public static synchronized WearableImpl getInstance(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            instance = new WearableImpl(app, new NodeDatabaseHelper(app), new ConfigurationDatabaseHelper(app));
        }
        return instance;
    }

    private final Context context;
    private final NodeDatabaseHelper nodeDatabase;
    private final ConfigurationDatabaseHelper configDatabase;
    private final Map<String, List<ListenerInfo>> listeners = new HashMap<String, List<ListenerInfo>>();
    private final Set<Node> connectedNodes = new HashSet<Node>();
    private final Map<String, WearableConnection> activeConnections = new HashMap<String, WearableConnection>();
    private RpcHelper rpcHelper;
    private SocketConnectionThread sct;
    private ConnectionConfiguration[] configurations;
    private boolean configurationsUpdated = false;
    private ClockworkNodePreferences clockworkNodePreferences;
    private CountDownLatch networkHandlerLock = new CountDownLatch(1);
    public Handler networkHandler;
    private LocalPeerLink localLink;
    final ChannelManager channels = new ChannelManager(this);
    private final AtomicInteger rpcSeq = new AtomicInteger(1);
    private final Map<Integer, PendingRpc> pendingRpcs = new ConcurrentHashMap<>();

    private static final class PendingRpc {
        final WearableConnection connection;
        final String peer;
        final String packageName;
        final String digest;
        final String path;
        final IWearableCallbacks callbacks;

        PendingRpc(WearableConnection connection, String peer, String packageName, String digest, String path,
                   IWearableCallbacks callbacks) {
            this.connection = connection;
            this.peer = peer;
            this.packageName = packageName;
            this.digest = digest;
            this.path = path;
            this.callbacks = callbacks;
        }
    }

    public WearableImpl(Context context, NodeDatabaseHelper nodeDatabase, ConfigurationDatabaseHelper configDatabase) {
        this.context = context;
        this.nodeDatabase = nodeDatabase;
        this.configDatabase = configDatabase;
        this.clockworkNodePreferences = new ClockworkNodePreferences(context);
        this.rpcHelper = new RpcHelper(context);
        new Thread(() -> {
            Looper.prepare();
            networkHandler = new Handler(Looper.myLooper());
            networkHandlerLock.countDown();
            Looper.loop();
        }).start();
        try {
            networkHandlerLock.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        localLink = new LocalPeerLink(context, this, networkHandler);
        localLink.ensure();
        networkHandler.post(() -> {
            CapabilityManager.publishDeclared(context, this);
            // Wear Wallet locates its phone through this GMS capability before
            // sending /tapandpay/proxy/v2. It is a phone service, so do not
            // advertise it from the watch role in a local two-profile setup.
            if (!localLink.isWatchRole()) {
                new CapabilityManager(context, this, Constants.GMS_PACKAGE_NAME).add("mdm/ringable");
            }
        });
        // paired watch survives reboots, dial it again
        networkHandler.post(() -> {
            SharedPreferences prefs = context.getSharedPreferences("wearable.capabilities", Context.MODE_PRIVATE);
            if (!prefs.getBoolean("bluetooth_owner_v1", false)) {
                nodeDatabase.refreshLocalCapabilitySequences(getLocalNodeId());
                prefs.edit().putBoolean("bluetooth_owner_v1", true).apply();
            }
            startEnabledBtConnections();
        });
        watchPackages();
    }

    // ---- petal 2-in-1 package aliasing ----
    // a watch apk repacked as <pkg>.petalwear is <pkg> on the wire, otherwise it could never sit next to its phone twin

    public static final String ALIAS_SUFFIX = ".petalwear";

    /** what the wire and the database call this app */
    public String canonicalPackage(String packageName) {
        return org.microg.gms.common.PetalWearAlias.canonical(context.getPackageManager(), packageName);
    }

    /** who actually gets the intent in this user */
    public String localPackage(String packageName) {
        if (packageName == null || packageName.endsWith(ALIAS_SUFFIX)) return packageName;
        String alias = packageName + ALIAS_SUFFIX;
        return org.microg.gms.common.PetalWearAlias.isTrusted(context.getPackageManager(), alias) ? alias : packageName;
    }

    /** alias digests come back as the original signer's (PackageUtils knows about twins) */
    public String signatureDigest(String packageName) {
        return PackageUtils.firstSignatureDigest(context, localPackage(packageName));
    }

    private Intent forLocalPackage(Intent intent) {
        Intent copy = new Intent(intent);
        copy.setPackage(localPackage(intent.getPackage()));
        return copy;
    }

    public LocalPeerLink getLocalLink() {
        return localLink;
    }

    public void ensureLocalLink() {
        localLink.ensure();
    }

    public String getLocalNodeName() {
        return localLink.isWatchRole() ? android.os.Build.MODEL + " Watch" : android.os.Build.MODEL;
    }

    MessageHandler createLocalMessageHandler() {
        ConnectionConfiguration config = new ConnectionConfiguration("petal-local", "local", 4, localLink.isWatchRole() ? 1 : 2, true, getLocalNodeId());
        MessageHandler handler = new MessageHandler(context, this, config, getLocalNodeName());
        handler.setLocalLink(true);
        return handler;
    }

    public String getLocalNodeId() {
        return clockworkNodePreferences.getLocalNodeId();
    }

    public DataItemRecord putDataItem(String packageName, String signatureDigest, String source, DataItemInternal dataItem) {
        DataItemRecord record = new DataItemRecord();
        record.packageName = packageName;
        record.signatureDigest = signatureDigest;
        record.deleted = false;
        record.source = source;
        record.dataItem = dataItem;
        record.v1SeqId = clockworkNodePreferences.getNextSeqId();
        if (record.source.equals(getLocalNodeId())) record.seqId = record.v1SeqId;
        nodeDatabase.putRecord(record);
        return record;
    }

    public DataItemRecord putDataItem(DataItemRecord record) {
        nodeDatabase.putRecord(record);
        if (!record.assetsAreReady) {
            for (Asset asset : record.dataItem.getAssets().values()) {
                if (!nodeDatabase.hasAsset(asset)) {
                    Log.d(TAG, "Asset is missing: " + asset);
                }
            }
        }
        Intent intent = new Intent("com.google.android.gms.wearable.DATA_CHANGED");
        intent.setPackage(record.packageName);
        intent.setData(record.dataItem.uri);
        invokeListeners(intent, listener -> listener.onDataChanged(record.toEventDataHolder()));
        return record;
    }

    private Asset prepareAsset(String packageName, Asset asset) {
        if (asset.getFd() != null && asset.data == null) {
            try {
                asset.data = Utils.readStreamToEnd(new FileInputStream(asset.getFd().getFileDescriptor()));
            } catch (IOException e) {
                Log.w(TAG, e);
            }
        }
        if (asset.data != null) {
            String digest = calculateDigest(asset.data);
            File assetFile = createAssetFile(digest);
            boolean success = assetFile.exists();
            if (!success) {
                File tmpFile = new File(assetFile.getParent(), assetFile.getName() + ".tmp");

                try {
                    FileOutputStream stream = new FileOutputStream(tmpFile);
                    stream.write(asset.data);
                    stream.close();
                    success = tmpFile.renameTo(assetFile);
                } catch (IOException e) {
                    Log.w(TAG, e);
                }
            }
            if (success) {
                Log.d(TAG, "Successfully created asset file " + assetFile);
                return Asset.createFromRef(digest);
            } else {
                Log.w(TAG, "Failed creating asset file " + assetFile);
            }
        }
        return null;
    }

    public File createAssetFile(String digest) {
        File dir = new File(new File(context.getFilesDir(), "assets"), digest.substring(digest.length() - 2));
        dir.mkdirs();
        return new File(dir, digest + ".asset");
    }

    private File createAssetReceiveTempFile(String name) {
        File dir = new File(context.getFilesDir(), "piece");
        dir.mkdirs();
        return new File(dir, name);
    }

    private String calculateDigest(byte[] data) {
        try {
            return Base64.encodeToString(MessageDigest.getInstance("SHA1").digest(data), Base64.NO_WRAP | Base64.NO_PADDING | Base64.URL_SAFE);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    public synchronized ConnectionConfiguration[] getConfigurations() {
        if (configurations == null) {
            configurations = configDatabase.getAllConfigurations();
        }
        if (configurationsUpdated) {
            configurationsUpdated = false;
            ConnectionConfiguration[] newConfigurations = configDatabase.getAllConfigurations();
            for (ConnectionConfiguration configuration : configurations) {
                for (ConnectionConfiguration newConfiguration : newConfigurations) {
                    if (newConfiguration.name.equals(configuration.name)) {
                        newConfiguration.connected = configuration.connected;
                        newConfiguration.peerNodeId = configuration.peerNodeId;
                        newConfiguration.nodeId = configuration.nodeId;
                        break;
                    }
                }
            }
            configurations = newConfigurations;
        }
        Log.d(TAG, "Configurations reported: " + Arrays.toString(configurations));
        return configurations;
    }

    private void addConnectedNode(Node node) {
        connectedNodes.add(node);
        onConnectedNodes(getConnectedNodesParcelableList());
    }

    private void removeConnectedNode(String nodeId) {
        for (Node connectedNode : new ArrayList<Node>(connectedNodes)) {
            if (connectedNode.getId().equals(nodeId))
                connectedNodes.remove(connectedNode);
        }
        onConnectedNodes(getConnectedNodesParcelableList());
    }


    public Context getContext() {
        return context;
    }

    public void syncToPeer(String peerNodeId, String nodeId, long seqId) {
        Log.d(TAG, "-- Start syncing over to " + peerNodeId + ", nodeId " + nodeId + " starting with seqId " + seqId);
        String localNodeId = getLocalNodeId();
        boolean includeCapabilityDeletes = localNodeId.equals(nodeId)
                && activeConnections.get(peerNodeId) instanceof StreamWearableConnection;
        Cursor cursor = nodeDatabase.getModifiedDataItems(nodeId, seqId, includeCapabilityDeletes);
        if (cursor != null) {
            while (cursor.moveToNext()) {
                DataItemRecord record = DataItemRecord.fromCursor(cursor);
                if (record.deleted && !CapabilityManager.isLocalAdvertisement(record, localNodeId)) continue;
                if (!syncRecordToPeer(peerNodeId, record)) break;
            }
            cursor.close();
        }
        Log.d(TAG, "-- Done syncing over to " + peerNodeId + ", nodeId " + nodeId + " starting with seqId " + seqId);
    }


    void syncRecordToAll(DataItemRecord record) {
        for (String nodeId : new ArrayList<String>(activeConnections.keySet())) {
            syncRecordToPeer(nodeId, record);
        }
    }

    private boolean syncRecordToPeer(String nodeId, DataItemRecord record) {
        for (Asset asset : record.dataItem.getAssets().values()) {
            try {
                syncAssetToPeer(nodeId, record, asset);
            } catch (Exception e) {
                Log.w(TAG, "Could not sync asset " + asset + " for " + nodeId + " and " + record, e);
                closeConnection(nodeId);
                return false;
            }
        }

        try {
            SetDataItem item = record.toSetDataItem();
            WearableConnection connection = activeConnections.get(nodeId);
            if (connection instanceof StreamWearableConnection && CapabilityManager.isLocalAdvertisement(record, getLocalNodeId())) {
                // Wear OS reads capability rows from the service's own namespace.
                item = item.newBuilder().packageName(Constants.GMS_PACKAGE_NAME)
                        .signatureDigest(Constants.GMS_PACKAGE_SIGNATURE_SHA1)
                        .data(record.deleted ? null : ByteString.encodeUtf8("d")).build();
            }
            connection.writeMessage(new RootMessage.Builder().setDataItem(item).build());
        } catch (Exception e) {
            Log.w(TAG, e);
            closeConnection(nodeId);
            return false;
        }
        return true;
    }

    private void syncAssetToPeer(String nodeId, DataItemRecord record, Asset asset) throws IOException {
        RootMessage announceMessage = new RootMessage.Builder().setAsset(new SetAsset.Builder()
                .digest(asset.getDigest())
                .appkeys(new AppKeys(Collections.singletonList(new AppKey(record.packageName, record.signatureDigest))))
                .build()).hasAsset(true).build();
        activeConnections.get(nodeId).writeMessage(announceMessage);
        File assetFile = createAssetFile(asset.getDigest());
        String fileName = calculateDigest(announceMessage.encode());
        try (FileInputStream fis = new FileInputStream(assetFile)) {
            byte[] arr = new byte[12215];
            ByteString lastPiece = null;
            int c;
            while ((c = fis.read(arr)) > 0) {
                if (lastPiece != null) {
                    activeConnections.get(nodeId).writeMessage(new RootMessage.Builder().filePiece(new FilePiece(fileName, false, lastPiece, null)).build());
                }
                lastPiece = ByteString.of(arr, 0, c);
            }
            ByteString finalBytes = lastPiece != null ? lastPiece : ByteString.EMPTY;
            activeConnections.get(nodeId).writeMessage(new RootMessage.Builder().filePiece(new FilePiece(fileName, true, finalBytes, asset.getDigest())).build());
        }
    }

    public void addAssetToDatabase(Asset asset, List<AppKey> appKeys) {
        nodeDatabase.putAsset(asset, false);
        for (AppKey appKey : appKeys) {
            nodeDatabase.allowAssetAccess(asset.getDigest(), appKey.packageName, appKey.signatureDigest);
        }
    }

    public long getCurrentSeqId(String nodeId) {
        return nodeDatabase.getCurrentSeqId(nodeId);
    }

    public void handleFilePiece(WearableConnection connection, String fileName, byte[] bytes, String finalPieceDigest) {
        File file = createAssetReceiveTempFile(fileName);
        try {
            FileOutputStream fos = new FileOutputStream(file, true);
            fos.write(bytes);
            fos.close();
        } catch (IOException e) {
            Log.w(TAG, e);
        }
        if (finalPieceDigest != null) {
            // This is a final piece. If digest matches we're so happy!
            try {
                String digest = calculateDigest(Utils.readStreamToEnd(new FileInputStream(file)));
                if (digest.equals(finalPieceDigest)) {
                    if (file.renameTo(createAssetFile(digest))) {
                        nodeDatabase.markAssetAsPresent(digest);
                        connection.writeMessage(new RootMessage.Builder().ackAsset(new AckAsset(digest)).build());
                    } else {
                        Log.w(TAG, "Could not rename to target file name. delete=" + file.delete());
                    }
                } else {
                    Log.w(TAG, "Received digest does not match. delete=" + file.delete());
                }
            } catch (IOException e) {
                Log.w(TAG, "Failed working with temp file. delete=" + file.delete(), e);
            }
        }
    }

    public void markConfigConnected(String name, String peerNodeId, boolean connected) {
        for (ConnectionConfiguration config : getConfigurations()) {
            if (config.name.equals(name)) {
                if (peerNodeId != null) {
                    config.peerNodeId = peerNodeId;
                    if (BluetoothClientThread.handles(config)) config.nodeId = peerNodeId;
                }
                config.connected = connected;
            }
        }
    }

    public void onConnectReceivedForConfig(WearableConnection connection, String name, Connect connect) {
        markConfigConnected(name, connect.id, true);
        registerConnection(connection, connect);
    }

    public void onConnectReceived(WearableConnection connection, String nodeId, Connect connect) {
        for (ConnectionConfiguration config : getConfigurations()) {
            // bt configs carry our own node id too, dont let the local link light them up
            if (BluetoothClientThread.handles(config)) continue;
            if (config.nodeId.equals(nodeId)) {
                if (config.nodeId != nodeId) {
                    config.nodeId = connect.id;
                    configDatabase.putConfiguration(config, nodeId);
                }
                config.peerNodeId = connect.id;
                config.connected = true;
            }
        }
        registerConnection(connection, connect);
    }

    private void registerConnection(WearableConnection connection, Connect connect) {
        Log.d(TAG, "Adding connection to list of open connections: " + connection + " with connect " + connect);
        activeConnections.put(connect.id, connection);
        onPeerConnected(new NodeParcelable(connect.id, connect.name, 1, true));
        // Fetch missing assets
        Cursor cursor = nodeDatabase.listMissingAssets();
        if (cursor != null) {
            while (cursor.moveToNext()) {
                try {
                    Log.d(TAG, "Fetch for " + cursor.getString(12));
                    connection.writeMessage(new RootMessage.Builder()
                            .fetchAsset(new FetchAsset.Builder()
                                    .assetName(cursor.getString(12))
                                    .packageName(cursor.getString(1))
                                    .signatureDigest(cursor.getString(2))
                                    .permission(false)
                                    .build()).build());
                } catch (IOException e) {
                    Log.w(TAG, e);
                    closeConnection(connect.id);
                }
            }
            cursor.close();
        }
    }

    public void onDisconnectReceived(WearableConnection connection, Connect connect) {
        for (ConnectionConfiguration config : getConfigurations()) {
            if (config.nodeId.equals(connect.id)) {
                config.connected = false;
            }
        }
        Log.d(TAG, "Removing connection from list of open connections: " + connection);
        activeConnections.remove(connect.id);
        onPeerDisconnected(new NodeParcelable(connect.id, connect.name, 1, true));
    }

    public List<NodeParcelable> getConnectedNodesParcelableList() {
        List<NodeParcelable> nodes = new ArrayList<NodeParcelable>();
        for (Node connectedNode : connectedNodes) {
            nodes.add(new NodeParcelable(connectedNode));
        }
        return nodes;
    }

    interface ListenerInvoker {
        void invoke(IWearableListener listener) throws RemoteException;
    }

    private void invokeListeners(@Nullable Intent intent, ListenerInvoker invoker) {
        invokeListeners(intent, invoker, ListenerBinding.EVENT_LINGER_MS);
    }

    private ListenerBinding invokeListeners(@Nullable Intent intent, ListenerInvoker invoker, long serviceHoldMs) {
        for (String packageName : new ArrayList<>(listeners.keySet())) {
            // a message for app A is none of app B's business
            if (intent != null && intent.getPackage() != null && !intent.getPackage().equals(packageName)) continue;
            List<ListenerInfo> listeners = this.listeners.get(packageName);
            if (listeners == null) continue;
            for (int i = 0; i < listeners.size(); i++) {
                boolean filterMatched = false;
                if (intent != null) {
                    for (IntentFilter filter : listeners.get(i).filters) {
                        filterMatched |= filter.match(context.getContentResolver(), intent, false, TAG) > 0;
                    }
                }
                if (filterMatched || listeners.get(i).filters.length == 0) {
                    try {
                        invoker.invoke(listeners.get(i).listener);
                    } catch (RemoteException e) {
                        Log.w(TAG, "Registered listener at package " + packageName + " failed, removing.");
                        listeners.remove(i);
                        i--;
                    }
                }
            }
            if (listeners.isEmpty()) {
                this.listeners.remove(packageName);
            }
        }
        if (intent != null) {
            return ListenerBinding.deliver(context, networkHandler, forLocalPackage(intent), serviceHoldMs, invoker::invoke, null);
        }
        return null;
    }

    public void onPeerConnected(NodeParcelable node) {
        Log.d(TAG, "onPeerConnected: " + node);
        invokeListeners(null, listener -> listener.onPeerConnected(node));
        addConnectedNode(node);
    }

    public void onPeerDisconnected(NodeParcelable node) {
        Log.d(TAG, "onPeerDisconnected: " + node);
        channels.onPeerGone(node.getId());
        invokeListeners(null, listener -> listener.onPeerDisconnected(node));
        removeConnectedNode(node.getId());
    }

    public void onConnectedNodes(List<NodeParcelable> nodes) {
        Log.d(TAG, "onConnectedNodes: " + nodes);
        invokeListeners(null, listener -> listener.onConnectedNodes(nodes));
    }

    public DataItemRecord putData(PutDataRequest request, String packageName) {
        DataItemInternal dataItem = new DataItemInternal(fixHost(request.getUri().getHost(), true), request.getUri().getPath());
        for (Map.Entry<String, Asset> assetEntry : request.getAssets().entrySet()) {
            Asset asset = prepareAsset(packageName, assetEntry.getValue());
            if (asset != null) {
                nodeDatabase.putAsset(asset, true);
                dataItem.addAsset(assetEntry.getKey(), asset);
            }
        }
        dataItem.data = request.getData();
        DataItemRecord record = putDataItem(packageName, signatureDigest(packageName), getLocalNodeId(), dataItem);
        syncRecordToAll(record);
        return record;
    }

    // static wear.xml caps have to follow installs/updates/uninstalls, real gms does the same
    private void watchPackages() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        filter.addDataScheme("package");
        context.registerReceiver(new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (intent.getData() == null) return;
                String pkg = intent.getData().getSchemeSpecificPart();
                String action = intent.getAction();
                boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                if (Intent.ACTION_PACKAGE_ADDED.equals(action) && replacing) return; // REPLACED follows
                networkHandler.post(() -> {
                    String canonical = canonicalPackage(pkg);
                    if (!Intent.ACTION_PACKAGE_ADDED.equals(action)) CapabilityManager.retractAll(WearableImpl.this, canonical);
                    if (!Intent.ACTION_PACKAGE_FULLY_REMOVED.equals(action)) CapabilityManager.publishDeclared(context, WearableImpl.this, pkg);
                });
            }
        }, filter);
    }

    int deleteLocalCapabilities(String packageName) {
        int count = 0;
        Cursor cursor = nodeDatabase.getLocalCapabilityKeys(packageName, getLocalNodeId());
        if (cursor == null) return 0;
        try {
            while (cursor.moveToNext()) {
                for (DataItemRecord record : nodeDatabase.deleteDataItems(packageName, cursor.getString(0), getLocalNodeId(), cursor.getString(1))) {
                    syncRecordToAll(record);
                    count++;
                }
            }
        } finally {
            cursor.close();
        }
        return count;
    }

    WearableConnection getConnection(String nodeId) {
        return activeConnections.get(nodeId);
    }

    void onChannelRequest(String peerNodeId, Request request) {
        channels.onRequest(peerNodeId, request);
    }

    ListenerBinding deliverChannelEvent(String packageName, String path, com.google.android.gms.wearable.internal.ChannelEventParcelable event, long holdMs) {
        Intent intent = new Intent("com.google.android.gms.wearable.CHANNEL_EVENT");
        intent.setPackage(packageName);
        intent.setData(wearUri(path));
        return invokeListeners(intent, listener -> listener.onChannelEvent(event), holdMs);
    }

    public Cursor getCapabilityItems() {
        return nodeDatabase.getCapabilityItems();
    }

    public boolean isConnected(String nodeId) {
        return activeConnections.containsKey(nodeId);
    }

    public String getNodeName(String nodeId) {
        for (Node node : connectedNodes) {
            if (node.getId().equals(nodeId)) return node.getDisplayName();
        }
        return nodeId.equals(getLocalNodeId()) ? getLocalNodeName() : nodeId;
    }

    public DataHolder getDataItemsAsHolder(String packageName) {
        Cursor dataHolderItems = nodeDatabase.getDataItemsForDataHolder(packageName, signatureDigest(packageName));
        return new DataHolder(dataHolderItems, 0, null);
    }

    private String fixHost(String host, boolean nothingToLocal) {
        if (TextUtils.isEmpty(host) && nothingToLocal) return getLocalNodeId();
        if (TextUtils.isEmpty(host)) return null;
        if (host.equals("local")) return getLocalNodeId();
        return host;
    }

    public DataHolder getDataItemsByUriAsHolder(Uri uri, String packageName) {
        String firstSignature;
        try {
            firstSignature = signatureDigest(packageName);
        } catch (Exception e) {
            return null;
        }
        Cursor dataHolderItems = nodeDatabase.getDataItemsForDataHolderByHostAndPath(packageName, firstSignature, fixHost(uri.getHost(), false), uri.getPath());
        DataHolder dataHolder = new DataHolder(dataHolderItems, 0, null);
        Log.d(TAG, "Returning data holder of size " + dataHolder.getCount() + " for query " + uri);
        return dataHolder;
    }

    public synchronized void addListener(String packageName, IWearableListener listener, IntentFilter[] filters) {
        if (!listeners.containsKey(packageName)) {
            listeners.put(packageName, new ArrayList<ListenerInfo>());
        }
        listeners.get(packageName).add(new ListenerInfo(listener, filters));
    }

    public synchronized void removeListener(IWearableListener listener) {
        if (listener == null) return;
        for (List<ListenerInfo> list : listeners.values()) {
            for (int i = 0; i < list.size(); i++) {
                // every call hands us a fresh proxy, only the binder underneath is the same. compare proxies and nothing
                // ever gets removed, then the dead listener eats the next request
                if (list.get(i).listener.asBinder().equals(listener.asBinder())) {
                    list.remove(i);
                    i--;
                }
            }
        }
    }

    private final Map<String, BluetoothClientThread> btThreads = new HashMap<>();

    private ConnectionConfiguration findConfig(String name) {
        for (ConnectionConfiguration c : getConfigurations()) {
            if (c.name.equals(name)) return c;
        }
        return null;
    }

    private synchronized void startBt(ConnectionConfiguration config) {
        if (!BluetoothClientThread.handles(config)) return;
        BluetoothClientThread t = btThreads.get(config.name);
        if (t != null && t.isAlive()) {
            t.retryNow();
            return;
        }
        Log.d(TAG, "starting bt client for " + config.name);
        t = new BluetoothClientThread(context, this, config);
        btThreads.put(config.name, t);
        t.start();
    }

    private synchronized void stopBt(String name) {
        BluetoothClientThread t = btThreads.remove(name);
        if (t != null) {
            Log.d(TAG, "stopping bt client for " + name);
            t.shutdown();
        }
    }

    public void startEnabledBtConnections() {
        for (ConnectionConfiguration c : getConfigurations()) {
            if (c.enabled) startBt(c);
        }
    }

    boolean canReconnectBluetoothPeer(String nodeId) {
        if (TextUtils.isEmpty(nodeId)) return false;
        for (ConnectionConfiguration config : getConfigurations()) {
            if (config.enabled && BluetoothClientThread.handles(config) && nodeId.equals(config.peerNodeId)) return true;
        }
        return false;
    }

    public void enableConnection(String name) {
        configDatabase.setEnabledState(name, true);
        configurationsUpdated = true;
        startBt(findConfig(name));
        if (name.equals("server") && sct == null) {
            Log.d(TAG, "Starting server on :" + WEAR_TCP_PORT);
            (sct = SocketConnectionThread.serverListen(WEAR_TCP_PORT, new MessageHandler(context, this, configDatabase.getConfiguration(name)))).start();
        }
    }

    public void disableConnection(String name) {
        stopBt(name);
        configDatabase.setEnabledState(name, false);
        configurationsUpdated = true;
        if (name.equals("server") && sct != null) {
            activeConnections.remove(sct.getWearableConnection());
            sct.close();
            sct.interrupt();
            sct = null;
        }
    }

    public void deleteConnection(String name) {
        stopBt(name);
        configDatabase.deleteConfiguration(name);
        configurationsUpdated = true;
    }

    public void createConnection(ConnectionConfiguration config) {
        if (config.nodeId == null) config.nodeId = getLocalNodeId();
        Log.d(TAG, "putConfig[nyp]: " + config);
        configDatabase.putConfiguration(config);
        configurationsUpdated = true;
        if (config.enabled) startBt(findConfig(config.name));
    }

    public int deleteDataItems(Uri uri, String packageName) {
        List<DataItemRecord> records = nodeDatabase.deleteDataItems(packageName, signatureDigest(packageName), fixHost(uri.getHost(), false), uri.getPath());
        for (DataItemRecord record : records) {
            syncRecordToAll(record);
        }
        return records.size();
    }

    // paths already start with '/', the old "wear://node/" + path made //path and no pathPrefix filter ever matched
    private Uri wearUri(String path) {
        return new Uri.Builder().scheme("wear").authority(getLocalNodeId()).path(path == null ? "/" : path).build();
    }

    public void sendMessageReceived(String packageName, MessageEventParcelable messageEvent) {
        Log.d(TAG, "onMessageReceived: " + messageEvent);
        Intent intent = new Intent("com.google.android.gms.wearable.MESSAGE_RECEIVED");
        intent.setPackage(packageName);
        intent.setData(wearUri(messageEvent.getPath()));
        invokeListeners(intent, listener -> listener.onMessageReceived(messageEvent));
    }

    public DataItemRecord getDataItemByUri(Uri uri, String packageName) {
        Cursor cursor = nodeDatabase.getDataItemsByHostAndPath(packageName, signatureDigest(packageName), fixHost(uri.getHost(), true), uri.getPath());
        DataItemRecord record = null;
        if (cursor != null) {
            if (cursor.moveToNext()) {
                record = DataItemRecord.fromCursor(cursor);
            }
            cursor.close();
        }
        Log.d(TAG, "getDataItem: " + record);
        return record;
    }

    private IWearableListener getListener(String packageName, String action, Uri uri) {
        Intent intent = new Intent(action);
        intent.setPackage(localPackage(packageName));
        intent.setData(uri);

        return RemoteListenerProxy.get(context, intent, IWearableListener.class, "com.google.android.gms.wearable.BIND_LISTENER");
    }

    private void closeConnection(String nodeId) {
        WearableConnection connection = activeConnections.get(nodeId);
        try {
            if (connection != null) connection.close();
        } catch (IOException e1) {
            Log.w(TAG, e1);
        }
        if (sct != null && connection == sct.getWearableConnection()) {
            sct.close();
            sct = null;
        }
        activeConnections.remove(nodeId);
        for (ConnectionConfiguration config : getConfigurations()) {
            if (nodeId.equals(config.nodeId) || nodeId.equals(config.peerNodeId)) {
                config.connected = false;
            }
        }
        onPeerDisconnected(new NodeParcelable(nodeId, "Wear device"));
        Log.d(TAG, "Closed connection to " + nodeId + " on error");
    }

    public int sendMessage(String packageName, String targetNodeId, String path, byte[] data) {
        if (activeConnections.containsKey(targetNodeId)) {
            WearableConnection connection = activeConnections.get(targetNodeId);
            RpcHelper.RpcConnectionState state = rpcHelper.useConnectionState(packageName, targetNodeId, path);
            try {
                connection.writeMessage(new RootMessage.Builder().rpcRequest(new Request.Builder()
                        .targetNodeId(targetNodeId)
                        .path(path)
                        .rawData(data != null ? ByteString.of(data) : null)
                        .packageName(packageName)
                        .signatureDigest(signatureDigest(packageName))
                        .unknown5(0)
                        .sourceNodeId(getLocalNodeId())
                        .generation(state.generation)
                        .requestId(state.lastRequestId)
                        .priority(1)
                        .build()).build());
            } catch (IOException e) {
                Log.w(TAG, "Error while writing, closing link", e);
                closeConnection(targetNodeId);
                return -1;
            }
            return (state.generation + 527) * 31 + state.lastRequestId;
        }
        Log.d(TAG, targetNodeId + " seems not reachable");
        return -1;
    }

    public int sendRequest(String packageName, String targetNodeId, String path, byte[] data, IWearableCallbacks callbacks) {
        WearableConnection connection = activeConnections.get(targetNodeId);
        if (connection == null) {
            Log.d(TAG, targetNodeId + " not reachable for request " + path);
            return -1;
        }
        int requestId = rpcSeq.getAndIncrement();
        String digest = signatureDigest(packageName);
        pendingRpcs.put(requestId, new PendingRpc(connection, targetNodeId, packageName, digest, path, callbacks));
        try {
            Request.Builder request = new Request.Builder()
                    .targetNodeId(targetNodeId)
                    .path(path)
                    .rawData(data != null ? ByteString.of(data) : null)
                    .packageName(packageName)
                    .signatureDigest(digest)
                    .sourceNodeId(getLocalNodeId())
                    .generation(RPC_GENERATION)
                    .requestId(requestId);
            RootMessage.Builder envelope = new RootMessage.Builder();
            if (connection instanceof StreamWearableConnection) {
                envelope.requestResponse(request.unknown5(0).requiresResponse(true).priority(1).build());
            } else {
                envelope.rpcRequest(request.unknown5(RPC_REQUEST).build());
            }
            connection.writeMessage(envelope.build());
        } catch (IOException e) {
            Log.w(TAG, "request write failed, closing link", e);
            pendingRpcs.remove(requestId);
            closeConnection(targetNodeId);
            return -1;
        }
        networkHandler.postDelayed(() -> finishRpc(requestId, CommonStatusCodes.TIMEOUT, null), RPC_TIMEOUT_MS);
        return requestId;
    }

    private void finishRpc(int requestId, int statusCode, byte[] data) {
        PendingRpc pending = pendingRpcs.remove(requestId);
        if (pending == null) return;
        try {
            byte[] body = data == null && statusCode == CommonStatusCodes.SUCCESS ? new byte[0] : data;
            pending.callbacks.onRpcResponse(new RpcResponse(statusCode, requestId, body));
        } catch (RemoteException e) {
            Log.d(TAG, "requester died before the answer showed up");
        }
    }

    void onRpcReply(Request reply) {
        boolean ok = reply.unknown5 != null && reply.unknown5 == RPC_REPLY_OK;
        int requestId = reply.requestId != null ? reply.requestId : -1;
        byte[] data = reply.rawData != null ? reply.rawData.toByteArray() : null;
        networkHandler.post(() -> {
            PendingRpc pending = pendingRpcs.get(requestId);
            if (pending != null && !(pending.connection instanceof StreamWearableConnection)) {
                finishRpc(requestId, ok ? CommonStatusCodes.SUCCESS : CommonStatusCodes.INTERNAL_ERROR, data);
            }
        });
    }

    void onBluetoothRpc(WearableConnection connection, Request reply) {
        if (!(connection instanceof StreamWearableConnection) || !getLocalNodeId().equals(reply.targetNodeId)) return;
        if (reply.senderRequestId == null) {
            if (Boolean.TRUE.equals(reply.requiresResponse)) {
                networkHandler.post(() -> {
                    if (TextUtils.isEmpty(reply.sourceNodeId) || activeConnections.get(reply.sourceNodeId) != connection
                            || TextUtils.isEmpty(reply.packageName) || TextUtils.isEmpty(reply.signatureDigest)
                            || TextUtils.isEmpty(reply.path) || reply.requestId == null
                            || !reply.signatureDigest.equals(signatureDigest(reply.packageName))) return;
                    Log.d(TAG, "Incoming Bluetooth request: " + reply.path);
                    dispatchRpcRequest(reply.sourceNodeId, reply, connection);
                });
            }
            return;
        }
        int requestId = reply.senderRequestId - RPC_RESPONSE_OFFSET;
        networkHandler.post(() -> {
            PendingRpc pending = pendingRpcs.get(requestId);
            if (pending == null || pending.connection != connection || !pending.peer.equals(reply.sourceNodeId)
                    || !pending.packageName.equals(reply.packageName) || !TextUtils.equals(pending.digest, reply.signatureDigest)
                    || !pending.path.equals(reply.path)) return;
            byte[] data = reply.rawData != null ? reply.rawData.toByteArray() : null;
            if ("com.heytap.health.international".equals(pending.packageName)
                    && "/lock_screen/rpc/change_request".equals(pending.path)
                    && data != null && data.length == 2 && data[0] == 0x08 && data[1] == 0x03
                    && channels.hasOpenChannel(pending.packageName, pending.peer, "/setup/channel")) {
                // OHealth bails on verify; keep it waiting for the real finish request.
                data[1] = 0x02;
                Log.d(TAG, "Kept OHealth lock setup open during watch verification");
            }
            finishRpc(requestId, CommonStatusCodes.SUCCESS, data);
        });
    }

    void onRpcRequest(String peerNodeId, Request request) {
        dispatchRpcRequest(peerNodeId, request, null);
    }

    private void dispatchRpcRequest(String peerNodeId, Request request, @Nullable WearableConnection bluetooth) {
        MessageEventParcelable event = new MessageEventParcelable();
        event.requestId = request.requestId != null ? request.requestId : 0;
        if (bluetooth != null) event.requestId += 31 * ((request.generation != null ? request.generation : 0) + 527);
        event.path = request.path;
        // real gms never hands out null payloads, kotlin apps crash on it (non-null param)
        event.data = request.rawData != null ? request.rawData.toByteArray() : new byte[0];
        event.sourceNodeId = TextUtils.isEmpty(request.sourceNodeId) ? peerNodeId : request.sourceNodeId;
        String replyTo = event.sourceNodeId;
        AtomicBoolean answered = new AtomicBoolean();
        IRpcResponseCallback callback = new IRpcResponseCallback.Stub() {
            @Override
            public void onRpcResponse(boolean success, byte[] data) {
                if (answered.compareAndSet(false, true)) {
                    networkHandler.post(() -> {
                        if (bluetooth == null) sendRpcReply(replyTo, request, success, data);
                        else if (success) sendBluetoothRpcReply(bluetooth, replyTo, request, event.requestId, data);
                    });
                }
            }
        };
        if (bluetooth == null && localLink.isWatchRole()
                && Constants.GMS_PACKAGE_NAME.equals(request.packageName)
                && "/tapandpay/proxy/v2".equals(request.path)) {
            byte[] response = TapAndPayWearProxy.watchState(context, event.data);
            if (response != null) {
                try {
                    callback.onRpcResponse(true, response);
                } catch (RemoteException e) {
                    Log.w(TAG, "local watch state reply failed", e);
                }
                return;
            }
        }
        if (!localLink.isWatchRole() && Constants.GMS_PACKAGE_NAME.equals(request.packageName)
                && "/tapandpay/proxy/v2".equals(request.path)) {
            byte[] response = TapAndPayWearProxy.handle(context, peerNodeId, event.data);
            if (response != null) {
                try {
                    callback.onRpcResponse(true, response);
                } catch (RemoteException e) {
                    Log.w(TAG, "Wallet proxy reply failed", e);
                }
                return;
            }
        }
        Intent intent = new Intent("com.google.android.gms.wearable.REQUEST_RECEIVED");
        intent.setPackage(request.packageName);
        intent.setData(bluetooth == null ? wearUri(request.path)
                : new Uri.Builder().scheme("wear").authority(replyTo).path(request.path).build());
        if (!deliverRequest(intent, event, callback) && answered.compareAndSet(false, true)) {
            Log.d(TAG, "nobody in " + request.packageName + " takes requests for " + request.path);
            if (bluetooth == null) networkHandler.post(() -> sendRpcReply(replyTo, request, false, null));
        }
    }

    private void sendBluetoothRpcReply(WearableConnection connection, String peer, Request request, int senderRequestId, byte[] data) {
        if (activeConnections.get(peer) != connection) return;
        Request reply = new Request.Builder()
                .targetNodeId(peer)
                .sourceNodeId(getLocalNodeId())
                .packageName(request.packageName)
                .signatureDigest(request.signatureDigest)
                .path(request.path)
                .rawData(data == null ? null : ByteString.of(data))
                .requestId(rpcSeq.getAndIncrement())
                .generation(RPC_GENERATION)
                .unknown5(0)
                .senderRequestId(senderRequestId)
                .priority(1)
                .build();
        try {
            connection.writeMessage(new RootMessage.Builder().requestResponse(reply).build());
        } catch (IOException e) {
            Log.w(TAG, "Bluetooth reply write failed", e);
            closeConnection(peer);
        }
    }

    private boolean deliverRequest(Intent intent, MessageEventParcelable event, IRpcResponseCallback callback) {
        // live rpc listeners first, but only ones that actually asked for requests: exactly one answer allowed
        List<ListenerInfo> live = listeners.get(intent.getPackage());
        if (live != null) {
            for (ListenerInfo info : new ArrayList<>(live)) {
                boolean wants = false;
                if (info.filters == null) continue;
                for (IntentFilter filter : info.filters) {
                    wants |= filter.match(context.getContentResolver(), intent, false, TAG) > 0;
                }
                if (!wants) continue;
                try {
                    info.listener.onRequestReceived(event, callback);
                    return true;
                } catch (RemoteException e) {
                    Log.w(TAG, "rpc listener in " + intent.getPackage() + " is dead, dropping it");
                    live.remove(info);
                }
            }
        }
        // stay bound until the app answers, or the freezer eats the reply
        ListenerBinding[] binding = new ListenerBinding[1];
        IRpcResponseCallback releasing = new IRpcResponseCallback.Stub() {
            @Override
            public void onRpcResponse(boolean success, byte[] data) throws RemoteException {
                callback.onRpcResponse(success, data);
                if (binding[0] != null) binding[0].release();
            }
        };
        long holdMs = Constants.GMS_PACKAGE_NAME.equals(intent.getPackage())
                && "/tapandpay/proxy/v2".equals(event.path) ? 90_000 : ListenerBinding.REQUEST_MAX_MS;
        binding[0] = ListenerBinding.deliver(context, networkHandler, forLocalPackage(intent), holdMs,
                listener -> listener.onRequestReceived(event, releasing),
                () -> {
                    try {
                        callback.onRpcResponse(false, null);
                    } catch (RemoteException ignored) {
                    }
                });
        return binding[0] != null;
    }

    private void sendRpcReply(String targetNodeId, Request request, boolean success, byte[] data) {
        WearableConnection connection = activeConnections.get(targetNodeId);
        if (connection == null) {
            Log.d(TAG, "requester " + targetNodeId + " gone before we could answer");
            return;
        }
        try {
            connection.writeMessage(new RootMessage.Builder().rpcRequest(new Request.Builder()
                    .targetNodeId(targetNodeId)
                    .path(request.path)
                    .rawData(data != null ? ByteString.of(data) : null)
                    .packageName(request.packageName)
                    .signatureDigest(request.signatureDigest)
                    .sourceNodeId(getLocalNodeId())
                    .generation(request.generation)
                    .requestId(request.requestId)
                    .unknown5(success ? RPC_REPLY_OK : RPC_REPLY_FAIL)
                    .build()).build());
        } catch (IOException e) {
            Log.w(TAG, "reply write failed, closing link", e);
            closeConnection(targetNodeId);
        }
    }

    public void stop() {
        try {
            this.networkHandlerLock.await();
            this.networkHandler.getLooper().quit();
        } catch (InterruptedException e) {
            Log.w(TAG, e);
        }
    }

    private class ListenerInfo {
        private IWearableListener listener;
        private IntentFilter[] filters;

        private ListenerInfo(IWearableListener listener, IntentFilter[] filters) {
            this.listener = listener;
            this.filters = filters;
        }
    }
}
