package org.microg.gms.smartdevice;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import org.json.JSONArray;
import org.microg.gms.cryptauth.D2dConnectionContext;
import org.microg.gms.cryptauth.Ukey2Server;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Source-side D2D direct-transfer controller for the Wear account copy (gitf/gins in stock). We get
 * two pipes from OHealth. First move is ours: offer encryption types; the watch demands Ukey2 and acts
 * as the Ukey2 client. We run the Ukey2 server, bring up the D2D channel, then (this phase) decrypt and
 * log the watch's first message (its BootstrapOptions) — the next milestone before the bootstrap replies.
 * Frames are length-prefixed: 4-byte big-endian length + payload.
 */
final class D2dTransferController {
    private static final String TAG = "GmsDirectTransfer";

    private static final int ENC_NONE = 1;
    private static final int ENC_UKEY2 = 8;
    private static final byte SUPPORTED_ENC = (byte) (ENC_NONE | ENC_UKEY2);
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();

    /** Tells the companion app how it went. It waits forever otherwise, even with the pipes closed. */
    interface Outcome {
        void onResults(JSONArray results);

        void onFailed();
    }

    static void startObserver(Context context, ParcelFileDescriptor fromWatch, ParcelFileDescriptor toWatch, Outcome outcome) {
        if (!ACTIVE.compareAndSet(false, true)) {
            try (ParcelFileDescriptor ignoredFrom = fromWatch; ParcelFileDescriptor ignoredTo = toWatch) {
                Log.i(TAG, "d2d: another transfer is active");
            } catch (java.io.IOException e) {
                Log.w(TAG, "d2d: could not close duplicate transfer pipes");
            }
            outcome.onFailed();
            return;
        }
        Thread t = new Thread(() -> {
            try {
                JSONArray results = run(context, fromWatch, toWatch);
                if (results != null) outcome.onResults(results);
                else outcome.onFailed();
            } finally {
                ACTIVE.set(false);
            }
        }, "d2d-transfer");
        t.setDaemon(true);
        t.start();
    }

    /** @return what the watch said about each account, null if it never got that far */
    private static JSONArray run(Context context, ParcelFileDescriptor fromWatch, ParcelFileDescriptor toWatch) {
        boolean waitingForWatch = false;
        boolean sawAuthResponse = false;
        try (DataInputStream in = new DataInputStream(new ParcelFileDescriptor.AutoCloseInputStream(fromWatch));
             DataOutputStream out = new DataOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(toWatch))) {

            // 1. offer supported encryption types (we speak first)
            Log.i(TAG, "d2d: offering encryption types 0x" + Integer.toHexString(SUPPORTED_ENC & 0xff));
            writeFrame(out, new byte[]{SUPPORTED_ENC});

            // 2. watch replies with its chosen type
            byte[] chosen = readFrame(in);
            int enc = chosen.length == 1 ? (chosen[0] & 0xff) : -1;
            Log.i(TAG, "d2d: watch chose encryption 0x" + Integer.toHexString(enc));
            if (enc != ENC_UKEY2) {
                Log.w(TAG, "d2d: unexpected encryption choice, only Ukey2 wired; bailing");
                return null;
            }

            // 3. Ukey2 handshake, server role: ClientInit -> ServerInit -> ClientFinished
            Ukey2Server ukey2 = new Ukey2Server();
            ukey2.handleClientInit(readFrame(in));
            writeFrame(out, ukey2.buildServerInit());
            D2dConnectionContext ctx = ukey2.handleClientFinished(readFrame(in));
            // role-12 end-of-handshake marker (giyl.b), sent RAW before the codec flips to encrypted.
            // The watch waits for this, then sends its BootstrapOptions.
            writeFrame(out, new byte[]{1, 1, 2, 3, 5, 8});
            Log.i(TAG, "d2d: Ukey2 channel established, sent handshake marker");

            // 4. channel up: run the bootstrap exchange (decrypt watch msgs, send JSON replies)
            WearBootstrapSession session = new WearBootstrapSession(context);
            int n = 0;
            long observationDeadline = 0;
            while (true) {
                long deadline = observationDeadline != 0 ? observationDeadline : SystemClock.elapsedRealtime() + 60_000;
                byte[] frame = readFrameBefore(in, fromWatch.getFileDescriptor(), deadline);
                byte[] msg;
                try {
                    msg = ctx.decode(frame);
                } catch (Exception e) {
                    Log.w(TAG, "d2d: decode failed on frame " + frame.length + "B: " + e.getClass().getSimpleName());
                    return null;
                }
                n++;
                Log.i(TAG, "d2d: RX message #" + n + " (" + msg.length + " bytes)");
                List<byte[]> replies = session.onMessage(msg);
                if (!sawAuthResponse && session.getSawAuthResponse()) {
                    sawAuthResponse = true;
                    observationDeadline = SystemClock.elapsedRealtime() + 30_000;
                    Log.i(TAG, "d2d: observing watch follow-up for 30 seconds");
                }
                for (byte[] r : replies) {
                    writeReply(out, ctx, r);
                }
                byte[] start = session.awaitStartMessage();
                if (start != null) {
                    waitingForWatch = true;
                    writeReply(out, ctx, start);
                }
                if (session.getTerminal()) return session.getTransferResults();
            }
        } catch (SocketTimeoutException e) {
            Log.i(TAG, sawAuthResponse ? "d2d: follow-up observation window expired" : "d2d: timed out waiting for a watch message");
        } catch (Exception e) {
            Log.w(TAG, "d2d: controller ended: " + e.getClass().getSimpleName());
        } finally {
            if (waitingForWatch && !WearTransferProgress.INSTANCE.getFinished()) {
                WearTransferProgress.INSTANCE.finish(false, sawAuthResponse
                        ? "Watch response recorded. No account was copied."
                        : "Account setup ended before the watch responded");
            }
        }
        return null;
    }

    private static void writeReply(DataOutputStream out, D2dConnectionContext ctx, byte[] reply) throws java.io.IOException {
        byte[] encoded = ctx.encode(reply);
        Log.i(TAG, "d2d: TX reply (" + reply.length + " bytes, " + (encoded.length + Integer.BYTES) + " framed bytes)");
        writeFrame(out, encoded);
    }

    private static void writeFrame(DataOutputStream out, byte[] payload) throws java.io.IOException {
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    private static byte[] readFrame(DataInputStream in) throws java.io.IOException {
        int len = in.readInt();
        if (len < 0 || len > 8 * 1024 * 1024) throw new java.io.IOException("bogus frame length " + len);
        byte[] buf = new byte[len];
        in.readFully(buf);
        return buf;
    }

    private static byte[] readFrameBefore(DataInputStream in, FileDescriptor fd, long deadline) throws Exception {
        byte[] prefix = new byte[4];
        readFullyBefore(in, fd, prefix, deadline);
        int length = java.nio.ByteBuffer.wrap(prefix).getInt();
        if (length < 0 || length > 8 * 1024 * 1024) throw new IOException("bogus frame length");
        byte[] frame = new byte[length];
        readFullyBefore(in, fd, frame, deadline);
        return frame;
    }

    private static void readFullyBefore(DataInputStream in, FileDescriptor fd, byte[] bytes, long deadline) throws Exception {
        StructPollfd ready = new StructPollfd();
        ready.fd = fd;
        ready.events = (short) OsConstants.POLLIN;
        StructPollfd[] fds = {ready};
        int offset = 0;
        while (offset < bytes.length) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0 || Os.poll(fds, (int) remaining) == 0) throw new SocketTimeoutException();
            int count = in.read(bytes, offset, bytes.length - offset);
            if (count < 0) throw new EOFException();
            offset += count;
        }
    }

    private D2dTransferController() {}
}
