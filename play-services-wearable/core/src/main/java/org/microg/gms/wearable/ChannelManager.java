/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.wearable;

import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import com.google.android.gms.wearable.internal.ChannelEventParcelable;
import com.google.android.gms.wearable.internal.ChannelParcelable;
import com.google.android.gms.wearable.internal.IChannelStreamCallbacks;

import org.microg.wearable.WearableConnection;
import org.microg.wearable.proto.ChannelControlRequest;
import org.microg.wearable.proto.ChannelDataAckRequest;
import org.microg.wearable.proto.ChannelDataHeader;
import org.microg.wearable.proto.ChannelDataRequest;
import org.microg.wearable.proto.ChannelRequest;
import org.microg.wearable.proto.Request;
import org.microg.wearable.proto.RootMessage;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

import okio.ByteString;

/**
 * ChannelClient over the node link. microG only ever had stubs here.
 * Ack-driven window per direction so a reader that never shows up stalls the sender instead of
 * ballooning memory, and every sink gets its own drain thread so a slow app can't wedge the link.
 */
class ChannelManager {
    private static final String TAG = "GmsWearChannel";
    private static final String ACCOUNT_SYNC_TRACE = "GmsWearAcctTrace";

    // real gms numbering (haau.c): 2 is the accept, not close. got this wrong first time, watch kept hanging up
    static final int CTRL_OPEN = 1;
    static final int CTRL_OPEN_ACK = 2;
    static final int CTRL_CLOSE = 3;

    // ChannelClient event types / close reasons as the client lib dispatches them
    static final int EVENT_OPENED = 1;
    static final int EVENT_CLOSED = 2;
    static final int EVENT_INPUT_CLOSED = 3;
    static final int EVENT_OUTPUT_CLOSED = 4;
    static final int CLOSE_NORMAL = 0;
    static final int CLOSE_DISCONNECTED = 1;
    static final int CLOSE_REMOTE = 2;
    static final int CLOSE_LOCAL = 3;

    private static final int CHUNK = 32 * 1024;
    // gms is stop-and-wait: one data msg, wait for its ack. watch throws a protocol error if we run ahead
    private static final int WINDOW = 1;
    // receiving app stays bound (unfrozen) while a channel is open, but not forever
    private static final long OPEN_HOLD_MS = 10 * 60 * 1000;

    private final WearableImpl wearable;
    private final Map<String, Chan> channels = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    ChannelManager(WearableImpl wearable) {
        this.wearable = wearable;
    }

    private static String token(String openerNode, long id) {
        return "petalchl:" + openerNode + ":" + id;
    }

    // ---- app-facing ----

    ChannelParcelable open(String packageName, String targetNodeId, String path) {
        if (!wearable.isConnected(targetNodeId)) return null;
        long id = random.nextLong() & Long.MAX_VALUE;
        Chan chan = new Chan(token(wearable.getLocalNodeId(), id), id, targetNodeId, path, packageName, true);
        channels.put(chan.token, chan);
        if (!chan.sendControl(CTRL_OPEN, 0)) {
            channels.remove(chan.token);
            return null;
        }
        return chan.parcel();
    }

    boolean close(String packageName, String token, int errorCode) {
        Chan chan = find(packageName, token);
        if (chan == null) return false;
        channels.remove(token);
        chan.sendControl(CTRL_CLOSE, errorCode);
        chan.teardown(CLOSE_LOCAL, errorCode);
        return true;
    }

    ParcelFileDescriptor inputStream(String packageName, String token, IChannelStreamCallbacks callbacks) throws IOException {
        Chan chan = find(packageName, token);
        if (chan == null) return null;
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        if (!chan.attachSink(pipe[1], callbacks)) {
            pipe[0].close();
            pipe[1].close();
            return null;
        }
        return pipe[0];
    }

    ParcelFileDescriptor outputStream(String packageName, String token, IChannelStreamCallbacks callbacks) throws IOException {
        Chan chan = find(packageName, token);
        if (chan == null) return null;
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        if (!chan.attachSource(pipe[0], 0, -1, callbacks, null)) {
            pipe[0].close();
            pipe[1].close();
            return null;
        }
        return pipe[1];
    }

    boolean receiveFile(String packageName, String token, ParcelFileDescriptor fd) {
        Chan chan = find(packageName, token);
        return chan != null && chan.attachSink(fd, null);
    }

    boolean sendFile(String packageName, String token, ParcelFileDescriptor fd, long offset, long length, Runnable done) {
        Chan chan = find(packageName, token);
        return chan != null && chan.attachSource(fd, offset, length, null, done);
    }

    boolean exists(String packageName, String token) {
        return find(packageName, token) != null;
    }

    boolean hasOpenChannel(String packageName, String peer, String path) {
        for (Chan chan : channels.values()) {
            if (chan.opener && chan.established && !chan.closed && packageName.equals(chan.packageName)
                    && peer.equals(chan.peer) && path.equals(chan.path)) return true;
        }
        return false;
    }

    private Chan find(String packageName, String token) {
        Chan chan = token == null ? null : channels.get(token);
        // channel tokens are per app, another app guessing one gets nothing
        return chan != null && chan.packageName.equals(packageName) ? chan : null;
    }

    // ---- wire side ----

    void onRequest(String peerNodeId, Request request) {
        ChannelRequest cr = request.request;
        if (cr == null) return;
        String local = wearable.getLocalNodeId();
        if (cr.channelControlRequest != null) {
            ChannelControlRequest ctrl = cr.channelControlRequest;
            if (ctrl.channelId == null || ctrl.type == null) return;
            boolean peerOpened = Boolean.TRUE.equals(ctrl.fromChannelOperator);
            String token = token(peerOpened ? peerNodeId : local, ctrl.channelId);
            if (ctrl.type == CTRL_OPEN && peerOpened) {
                String pkg = ctrl.packageName != null ? ctrl.packageName : request.packageName;
                Chan chan = new Chan(token, ctrl.channelId, peerNodeId, ctrl.path, pkg, false);
                channels.put(token, chan);
                Log.d(TAG, "peer opened " + ctrl.path + " for " + pkg);
                chan.sendControl(CTRL_OPEN_ACK, 0);
                chan.hold = wearable.deliverChannelEvent(pkg, ctrl.path, chan.event(EVENT_OPENED, 0, 0), OPEN_HOLD_MS);
            } else if (ctrl.type == CTRL_OPEN_ACK) {
                Chan chan = channels.get(token);
                if (chan != null) {
                    Log.d(TAG, "peer accepted " + chan.path);
                    chan.markEstablished();
                }
            } else if (ctrl.type == CTRL_CLOSE) {
                Chan chan = channels.remove(token);
                if (chan != null) chan.teardown(CLOSE_REMOTE, ctrl.closeErrorCode != null ? ctrl.closeErrorCode : 0);
            }
        } else if (cr.channelDataRequest != null) {
            ChannelDataRequest data = cr.channelDataRequest;
            if (data.header == null || data.header.channelId == null) return;
            boolean senderOpened = Boolean.TRUE.equals(data.header.fromChannelOperator);
            Chan chan = channels.get(token(senderOpened ? peerNodeId : local, data.header.channelId));
            if (chan == null) return;
            chan.inbox.offer(new Chunk(data.payload != null ? data.payload.toByteArray() : new byte[0],
                    data.header.requestId != null ? data.header.requestId : 0, Boolean.TRUE.equals(data.finalMessage)));
        } else if (cr.channelDataAckRequest != null) {
            ChannelDataAckRequest ack = cr.channelDataAckRequest;
            if (ack.header == null || ack.header.channelId == null) return;
            // The bit belongs to whoever sent the ack.
            boolean peerOpened = Boolean.TRUE.equals(ack.header.fromChannelOperator);
            Chan chan = channels.get(token(peerOpened ? peerNodeId : local, ack.header.channelId));
            if ((chan != null && "/accounts/sync".equals(chan.path)) || "/accounts/sync".equals(request.path)) {
                Log.i(ACCOUNT_SYNC_TRACE, "ACK channel=" + ack.header.channelId + " chunk=" + ack.header.requestId
                        + " final=" + Boolean.TRUE.equals(ack.finalMessage) + " channelFound=" + (chan != null));
            }
            if (chan != null) chan.onAck();
        }
    }

    void onPeerGone(String peerNodeId) {
        for (Chan chan : channels.values()) {
            if (chan.peer.equals(peerNodeId)) {
                channels.remove(chan.token);
                chan.teardown(CLOSE_DISCONNECTED, 0);
            }
        }
    }

    private static class Chunk {
        final byte[] bytes;
        final long requestId;
        final boolean last;

        Chunk(byte[] bytes, long requestId, boolean last) {
            this.bytes = bytes;
            this.requestId = requestId;
            this.last = last;
        }
    }

    private static final Chunk STOP = new Chunk(new byte[0], -1, true);

    private class Chan {
        final String token;
        final long id;
        final String peer;
        final String path;
        final String packageName;
        final boolean opener;
        final LinkedBlockingQueue<Chunk> inbox = new LinkedBlockingQueue<>();
        final List<IChannelStreamCallbacks> streamCallbacks = new CopyOnWriteArrayList<>();
        final AtomicLong requestSeq = new AtomicLong();
        final Object window = new Object();
        int outstanding;
        // opener has to wait for OPEN_ACK before any data, gms state machine OPEN_SENT -> ESTABLISHED
        volatile boolean established;
        volatile boolean closed;
        ParcelFileDescriptor source;
        ParcelFileDescriptor sink;
        ListenerBinding hold;

        Chan(String token, long id, String peer, String path, String packageName, boolean opener) {
            this.token = token;
            this.id = id;
            this.peer = peer;
            this.path = path;
            this.packageName = packageName;
            this.opener = opener;
            this.established = !opener;
        }

        void markEstablished() {
            synchronized (window) {
                established = true;
                window.notifyAll();
            }
        }

        private void waitEstablished() {
            synchronized (window) {
                long until = System.currentTimeMillis() + 15000;
                while (!established && !closed) {
                    long left = until - System.currentTimeMillis();
                    if (left <= 0) {
                        Log.w(TAG, "no OPEN_ACK for " + path + ", sending anyway");
                        return;
                    }
                    try {
                        window.wait(left);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }

        ChannelParcelable parcel() {
            return new ChannelParcelable(token, peer, path);
        }

        ChannelEventParcelable event(int type, int reason, int appError) {
            ChannelEventParcelable event = new ChannelEventParcelable();
            event.channel = parcel();
            event.eventType = type;
            event.closeReason = reason;
            event.appSpecificErrorCode = appError;
            return event;
        }

        private Request.Builder envelope() {
            return new Request.Builder()
                    .targetNodeId(peer)
                    .sourceNodeId(wearable.getLocalNodeId())
                    .requestId(0)
                    .unknown5(0)
                    .generation(0)
                    .priority(1)
                    .packageName(packageName)
                    .signatureDigest(wearable.signatureDigest(packageName))
                    .path(path);
        }

        private boolean write(ChannelRequest request) {
            ChannelDataRequest data = "/accounts/sync".equals(path) ? request.channelDataRequest : null;
            WearableConnection connection = wearable.getConnection(peer);
            if (connection == null) {
                traceDataWrite(data, "no_connection");
                return false;
            }
            try {
                connection.writeMessage(new RootMessage.Builder().channelRequest(envelope().request(request).build()).build());
                traceDataWrite(data, "written");
                return true;
            } catch (IOException e) {
                traceDataWrite(data, "io_error");
                Log.w(TAG, "channel write failed", e);
                return false;
            }
        }

        private void traceDataWrite(ChannelDataRequest data, String result) {
            if (data == null) return;
            Log.i(ACCOUNT_SYNC_TRACE, "TX channel=" + id + " chunk=" + data.header.requestId
                    + " bytes=" + data.payload.size() + " final=" + Boolean.TRUE.equals(data.finalMessage)
                    + " result=" + result);
        }

        boolean sendControl(int type, int closeErrorCode) {
            ChannelControlRequest.Builder ctrl = new ChannelControlRequest.Builder()
                    .type(type)
                    .channelId(id)
                    .fromChannelOperator(opener);
            // field sets copied from gms gygu (open), gyhu.l (ack), gyhu.x (close). extra fields = watch hangs up
            if (type == CTRL_OPEN) {
                ctrl.packageName(packageName).signatureDigest(wearable.signatureDigest(packageName)).path(path).unknown8(true);
            } else if (type == CTRL_OPEN_ACK) {
                ctrl.unknown8(true);
            } else {
                ctrl.packageName(packageName).signatureDigest(wearable.signatureDigest(packageName)).closeErrorCode(closeErrorCode);
            }
            return write(new ChannelRequest.Builder().version(0).origin(0).channelControlRequest(ctrl.build()).build());
        }

        private ChannelDataHeader header(long requestId) {
            return new ChannelDataHeader.Builder().channelId(id).fromChannelOperator(opener).requestId(requestId).build();
        }

        synchronized boolean attachSource(ParcelFileDescriptor fd, long offset, long length, IChannelStreamCallbacks callbacks, Runnable done) {
            if (closed || source != null) return false; // one writer per channel, same as gms
            source = fd;
            if (callbacks != null) streamCallbacks.add(callbacks);
            new Thread(() -> pump(fd, offset, length, done), "GmsWearChanOut").start();
            return true;
        }

        synchronized boolean attachSink(ParcelFileDescriptor fd, IChannelStreamCallbacks callbacks) {
            if (closed || sink != null) return false;
            sink = fd;
            if (callbacks != null) streamCallbacks.add(callbacks);
            new Thread(() -> drain(fd), "GmsWearChanIn").start();
            return true;
        }

        private void pump(ParcelFileDescriptor fd, long offset, long length, Runnable done) {
            try (InputStream in = new FileInputStream(fd.getFileDescriptor())) {
                if (offset > 0) in.skip(offset);
                long left = length < 0 ? Long.MAX_VALUE : length;
                waitEstablished();
                byte[] buf = new byte[CHUNK];
                while (!closed && left > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) break;
                    left -= n;
                    waitWindow();
                    if (closed) return;
                    if (!write(new ChannelRequest.Builder().version(0).origin(0).channelDataRequest(new ChannelDataRequest.Builder()
                            .header(header(requestSeq.getAndIncrement()))
                            .payload(ByteString.of(buf, 0, n))
                            .finalMessage(false)
                            .build()).build())) {
                        return;
                    }
                }
                if (!closed) {
                    waitWindow();
                    write(new ChannelRequest.Builder().version(0).origin(0).channelDataRequest(new ChannelDataRequest.Builder()
                            .header(header(requestSeq.getAndIncrement()))
                            .payload(ByteString.EMPTY)
                            .finalMessage(true)
                            .build()).build());
                }
            } catch (IOException e) {
                if (!closed) Log.w(TAG, "reading app side of " + path + " failed", e);
            } finally {
                closeQuietly(fd);
                if (done != null) done.run();
            }
        }

        private void waitWindow() {
            synchronized (window) {
                outstanding++;
                while (outstanding > WINDOW && !closed) {
                    try {
                        window.wait(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }

        void onAck() {
            synchronized (window) {
                if (outstanding > 0) outstanding--;
                window.notifyAll();
            }
        }

        private void drain(ParcelFileDescriptor fd) {
            boolean finished = false;
            try (FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
                while (true) {
                    Chunk chunk = inbox.take();
                    if (chunk == STOP) return;
                    if (chunk.bytes.length > 0) out.write(chunk.bytes);
                    // ack everything incl the last one, gms sender sits waiting for the final ack before it closes
                    write(new ChannelRequest.Builder().version(0).origin(0).channelDataAckRequest(new ChannelDataAckRequest.Builder()
                            .header(header(chunk.requestId))
                            .finalMessage(chunk.last)
                            .build()).build());
                    if (chunk.last) {
                        finished = true;
                        break;
                    }
                }
            } catch (IOException e) {
                if (!closed) Log.d(TAG, "app stopped reading " + path + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                closeQuietly(fd);
            }
            if (finished && !closed) {
                // reader got EOF; tell the app its input side is done, that's how receiveFile users know
                wearable.deliverChannelEvent(packageName, path, event(EVENT_INPUT_CLOSED, CLOSE_NORMAL, 0), ListenerBinding.EVENT_LINGER_MS);
            }
        }

        void teardown(int reason, int appError) {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            synchronized (window) {
                window.notifyAll();
            }
            inbox.offer(STOP);
            closeQuietly(source);
            closeQuietly(sink);
            for (IChannelStreamCallbacks callbacks : streamCallbacks) {
                try {
                    callbacks.onChannelClosed(reason, appError);
                } catch (RemoteException ignored) {
                }
            }
            wearable.deliverChannelEvent(packageName, path, event(EVENT_CLOSED, reason, appError), ListenerBinding.EVENT_LINGER_MS);
            if (hold != null) hold.release();
            Log.d(TAG, "channel " + path + " closed, reason " + reason);
        }
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd == null) return;
        try {
            fd.close();
        } catch (IOException ignored) {
        }
    }
}
