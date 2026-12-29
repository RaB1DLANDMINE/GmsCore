package org.microg.gms.wearable;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.util.Log;

import com.google.android.gms.wearable.ConnectionConfiguration;

import org.microg.wearable.StreamWearableConnection;
import org.microg.wearable.proto.Heartbeat;
import org.microg.wearable.proto.RootMessage;

import java.io.IOException;
import java.util.UUID;

// phone side of a real wear os watch link. gms does exactly this: secure rfcomm to the bonded watch,
// then the same framed protobuf as the old tcp emulator link. no crypto unless type 3 (cloud)
public class BluetoothClientThread extends Thread {
    private static final String TAG = "GmsWearBtClient";
    public static final UUID WEAR_UUID = UUID.fromString("5e8945b0-9525-11e3-a5e2-0800200c9a66");
    private static final long MIN_BACKOFF = 2000;
    private static final long MAX_BACKOFF = 60000;

    private final Context context;
    private final WearableImpl wearable;
    private final ConnectionConfiguration config;
    private volatile boolean running = true;
    private volatile BluetoothSocket socket;
    private final Object kick = new Object();

    public BluetoothClientThread(Context context, WearableImpl wearable, ConnectionConfiguration config) {
        super("PetalWearBt-" + config.address);
        this.context = context;
        this.wearable = wearable;
        this.config = config;
    }

    public static boolean handles(ConnectionConfiguration config) {
        // 1 = classic bt, 5 = classic bt the companion sdk way. role 1 = we dial out
        return config != null && (config.type == 1 || config.type == 5) && config.role == 1
                && config.address != null && !config.address.isEmpty();
    }

    public void shutdown() {
        running = false;
        closeSocket();
        interrupt();
    }

    /** skip whatever backoff we're sleeping in, setup is poking us */
    public void retryNow() {
        synchronized (kick) {
            kick.notifyAll();
        }
    }

    private void closeSocket() {
        BluetoothSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // gms TransportWriter pings when the link idles, watch bins us after ~30s of silence otherwise
    private static final long HEARTBEAT_MS = 10000;

    private Thread heartbeat(StreamWearableConnection conn) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(HEARTBEAT_MS);
                    conn.writeMessage(new RootMessage.Builder().heartbeat(new Heartbeat()).build());
                } catch (InterruptedException e) {
                    return;
                } catch (IOException e) {
                    return;
                }
            }
        }, "PetalWearBeat");
        t.setDaemon(true);
        t.start();
        return t;
    }

    @SuppressLint("MissingPermission")
    @Override
    public void run() {
        long backoff = MIN_BACKOFF;
        while (running) {
            boolean wasUp = false;
            try {
                BluetoothManager bm = context.getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null || !adapter.isEnabled()) {
                    Log.d(TAG, "bt off, chilling");
                } else {
                    BluetoothDevice device = adapter.getRemoteDevice(config.address);
                    if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
                        // gms refuses unbonded too. companion sdk bonds before the connection step
                        Log.d(TAG, "not bonded yet: " + config.address);
                    } else {
                        Log.d(TAG, "connecting rfcomm to " + config.address);
                        BluetoothSocket s = device.createRfcommSocketToServiceRecord(WEAR_UUID);
                        socket = s;
                        s.connect();
                        Log.d(TAG, "rfcomm up, handshaking with " + config.address);
                        wasUp = true;
                        backoff = MIN_BACKOFF;
                        MessageHandler handler = new MessageHandler(context, wearable, config);
                        handler.setConfigName(config.name);
                        StreamWearableConnection conn = new StreamWearableConnection(s.getInputStream(), s.getOutputStream(), s, handler);
                        Thread beat = heartbeat(conn);
                        // blocks till the watch hangs up
                        try {
                            conn.run();
                        } finally {
                            beat.interrupt();
                        }
                        Log.d(TAG, "link dropped: " + config.address);
                    }
                }
            } catch (IOException e) {
                Log.d(TAG, "connect failed " + config.address + ": " + e.getMessage());
            } catch (SecurityException e) {
                Log.w(TAG, "no bt permission, cant reach the watch", e);
            } catch (RuntimeException e) {
                Log.w(TAG, "bt thread hiccup", e);
            } finally {
                closeSocket();
            }
            if (!running) break;
            long wait = wasUp ? MIN_BACKOFF : backoff;
            if (!wasUp) backoff = Math.min(backoff * 2, MAX_BACKOFF);
            synchronized (kick) {
                try {
                    kick.wait(wait);
                } catch (InterruptedException e) {
                    if (!running) break;
                }
            }
        }
        Log.d(TAG, "bt thread done for " + config.address);
    }
}
