/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.wearable;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;

import org.microg.wearable.WearableConnection;
import org.microg.wearable.proto.MessagePiece;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * petal 2-in-1: the watch lives in a profile on the same phone. microG in that profile is the watch
 * node, microG in the parent user is the phone node, and they talk the normal wear wire protocol
 * over a same-app cross-user binder pipe. no sockets = no randos on localhost pretending to be a watch.
 */
public class LocalPeerLink {
    private static final String TAG = "GmsWearLocal";

    /** per-user secure setting, "watch" makes this user's microG the watch node */
    public static final String ROLE_SETTING = "petal_wear_role";
    public static final String ROLE_WATCH = "watch";

    static final int TX_HELLO = IBinder.FIRST_CALL_TRANSACTION;
    static final int TX_ROLE = IBinder.FIRST_CALL_TRANSACTION + 1;
    static final int TX_CHUNK = IBinder.FIRST_CALL_TRANSACTION + 2;
    static final int TX_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 3;
    static final int TX_ACCOUNT = IBinder.FIRST_CALL_TRANSACTION + 4;

    /** watch-user secure settings the Watch app uses to ask for one of the phone's google accounts */
    public static final String ACCOUNT_IMPORT_SETTING = "petal_wear_account_import";      // "<nonce>|<account name>"
    public static final String ACCOUNT_RESULT_SETTING = "petal_wear_account_import_result"; // "<nonce>|ok" or "<nonce>|error: ..."
    private static final String GOOGLE_TYPE = "com.google";
    // what LoginActivity stores next to the master token; per-app perms/expiry keys get rebuilt on the watch
    private static final String[] ACCOUNT_KEYS = {"flags", "services", "oauthAccessToken", "firstName", "lastName", "GoogleUserId"};

    // binder async buffer is ~512k shared by everyone, keep chunks smol
    private static final int CHUNK_SIZE = 64 * 1024;
    private static final long RETRY_MIN_MS = 2000;
    private static final long RETRY_MAX_MS = 60000;

    private final Context context;
    private final WearableImpl wearable;
    private final Handler handler;
    private volatile boolean watchRole;
    private final Map<Integer, ServiceConnection> wakeBindings = new HashMap<>();
    private ServiceConnection phoneBinding;
    private volatile IBinder phoneHub;
    private volatile int linkedWatchUser = -1;
    private BinderConnection current;
    private long retryDelay = RETRY_MIN_MS;
    private boolean connecting;

    LocalPeerLink(Context context, WearableImpl wearable, Handler handler) {
        this.context = context;
        this.wearable = wearable;
        this.handler = handler;
        this.watchRole = isWatchRole(context);
        // the Watch app flips this right after creating the profile; follow it live, no force-stop dance
        try {
            context.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(ROLE_SETTING), false,
                    new android.database.ContentObserver(handler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            boolean now = isWatchRole(context);
                            if (now == watchRole) return;
                            Log.d(TAG, "role flipped to " + (now ? "watch" : "phone"));
                            watchRole = now;
                            if (current != null) current.closeQuietly();
                            ensure();
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "can't watch the role setting", e);
        }
        try {
            context.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(ACCOUNT_IMPORT_SETTING), false,
                    new android.database.ContentObserver(handler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            handler.post(LocalPeerLink.this::importRequestedAccount);
                        }
                    });
        } catch (Exception e) {
            Log.w(TAG, "can't watch the account import setting", e);
        }
    }

    // ---- watch side: pull one phone account the user picked in the Watch app ----

    private String lastImportNonce;

    private void importRequestedAccount() {
        if (!watchRole) return;
        String request = Settings.Secure.getString(context.getContentResolver(), ACCOUNT_IMPORT_SETTING);
        if (request == null || !request.contains("|")) return;
        String nonce = request.substring(0, request.indexOf('|'));
        String name = request.substring(request.indexOf('|') + 1);
        if (nonce.equals(lastImportNonce)) return;
        lastImportNonce = nonce;
        IBinder hub = phoneHub;
        if (hub == null) {
            importResult(nonce, "error: not linked to the phone yet");
            ensure();
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeString(name);
            hub.transact(TX_ACCOUNT, data, reply, 0);
            String token = reply.readString();
            Bundle extras = reply.readBundle(getClass().getClassLoader());
            if (token == null) {
                importResult(nonce, "error: the phone doesn't have that account");
                return;
            }
            android.accounts.AccountManager am = android.accounts.AccountManager.get(context);
            android.accounts.Account account = new android.accounts.Account(name, GOOGLE_TYPE);
            boolean exists = false;
            for (android.accounts.Account a : am.getAccountsByType(GOOGLE_TYPE)) exists |= a.name.equals(name);
            if (exists) {
                am.setPassword(account, token);
            } else if (!am.addAccountExplicitly(account, token, null)) {
                importResult(nonce, "error: couldn't add the account on the watch");
                return;
            }
            if (extras != null) for (String key : ACCOUNT_KEYS) {
                if (extras.getString(key) != null) am.setUserData(account, key, extras.getString(key));
            }
            Log.d(TAG, "imported a phone google account onto the watch");
            importResult(nonce, "ok");
        } catch (Exception e) {
            Log.w(TAG, "account import failed", e);
            importResult(nonce, "error: " + e.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // explicit broadcast to the Watch app (it checks the sender is us); no WRITE_SECURE_SETTINGS needed
    private void importResult(String nonce, String result) {
        Intent intent = new Intent("org.petalos.wearcompat.ACCOUNT_IMPORT_RESULT")
                .setPackage("org.petalos.wearcompat.launcher")
                .putExtra("nonce", nonce)
                .putExtra("result", result);
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            // share our identity so the Watch app can check the sender really is microG
            android.app.BroadcastOptions options = android.app.BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            context.sendBroadcast(intent, null, options.toBundle());
        } else {
            context.sendBroadcast(intent);
        }
    }

    public static boolean isWatchRole(Context context) {
        try {
            return ROLE_WATCH.equals(Settings.Secure.getString(context.getContentResolver(), ROLE_SETTING));
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isWatchRole() {
        return watchRole;
    }

    /** kick the link. safe to spam, it no-ops while connected or mid-connect */
    public void ensure() {
        handler.post(() -> {
            if (watchRole) {
                connectToPhone();
            } else {
                wakeWatchProfiles();
            }
        });
    }

    // ---- watch side: dial the parent user's microG ----

    private void connectToPhone() {
        if (connecting || (current != null && current.isOpen())) return;
        UserHandle parent = findParentUser();
        if (parent == null) {
            Log.w(TAG, "watch role but no parent user?? not connecting");
            return;
        }
        connecting = true;
        phoneBinding = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder hub) {
                phoneHub = hub;
                handler.post(() -> sayHello(hub));
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                Log.d(TAG, "phone side went away");
            }

            @Override
            public void onBindingDied(ComponentName name) {
                handler.post(() -> {
                    unbindQuietly(phoneBinding);
                    phoneBinding = null;
                    connecting = false;
                    scheduleRetry();
                });
            }

            @Override
            public void onNullBinding(ComponentName name) {
                handler.post(() -> {
                    unbindQuietly(phoneBinding);
                    phoneBinding = null;
                    connecting = false;
                    scheduleRetry();
                });
            }
        };
        if (!bindAsUser(peerServiceIntent(), phoneBinding, parent)) {
            Log.w(TAG, "can't bind phone side in user " + parent);
            phoneBinding = null;
            connecting = false;
            scheduleRetry();
        }
    }

    private void sayHello(IBinder hub) {
        Pipe inbound = new Pipe();
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeStrongBinder(inbound);
            hub.transact(TX_HELLO, data, reply, 0);
            IBinder remote = reply.readStrongBinder();
            if (remote == null) throw new RemoteException("phone said no");
            connecting = false;
            retryDelay = RETRY_MIN_MS;
            start(remote, inbound, "phone");
        } catch (RemoteException e) {
            Log.w(TAG, "hello failed, retrying later", e);
            connecting = false;
            scheduleRetry();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void scheduleRetry() {
        long delay = retryDelay;
        retryDelay = Math.min(retryDelay * 2, RETRY_MAX_MS);
        handler.postDelayed(this::connectToPhone, delay);
    }

    // ---- phone side: poke watch profiles awake so they dial us ----

    private void wakeWatchProfiles() {
        UserManager um = context.getSystemService(UserManager.class);
        if (um == null || um.isProfile()) return; // only the parent wakes watches; a plain profile has nothing to do here
        int me = userId(Process.myUserHandle());
        for (UserHandle user : um.getUserProfiles()) {
            int id = userId(user);
            if (id == me || wakeBindings.containsKey(id)) continue;
            ServiceConnection conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    handler.post(() -> {
                        if (!ROLE_WATCH.equals(askRole(service))) {
                            // plain work profile or whatever, not our business
                            unbindQuietly(wakeBindings.remove(id));
                        }
                    });
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                }

                @Override
                public void onBindingDied(ComponentName name) {
                    handler.post(() -> {
                        unbindQuietly(wakeBindings.remove(id));
                        handler.postDelayed(LocalPeerLink.this::wakeWatchProfiles, RETRY_MIN_MS);
                    });
                }

                @Override
                public void onNullBinding(ComponentName name) {
                    handler.post(() -> unbindQuietly(wakeBindings.remove(id)));
                }
            };
            if (bindAsUser(peerServiceIntent(), conn, user)) {
                wakeBindings.put(id, conn);
            }
        }
    }

    private static String askRole(IBinder service) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            service.transact(TX_ROLE, data, reply, 0);
            return reply.readString();
        } catch (RemoteException e) {
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ---- hub, handed out by LocalPeerService in both roles ----

    IBinder createHub() {
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
                enforceSameApp();
                if (code == TX_ROLE) {
                    reply.writeString(watchRole ? ROLE_WATCH : "phone");
                    return true;
                }
                if (code == TX_HELLO) {
                    IBinder remote = data.readStrongBinder();
                    if (watchRole || remote == null || !isInMyProfileGroup(Binder.getCallingUid())) {
                        reply.writeStrongBinder(null);
                        return true;
                    }
                    Pipe inbound = new Pipe();
                    reply.writeStrongBinder(inbound);
                    linkedWatchUser = Binder.getCallingUid() / 100000;
                    handler.post(() -> start(remote, inbound, "watch"));
                    return true;
                }
                if (code == TX_ACCOUNT) {
                    // only our own microG, only from the profile that's currently our watch, only the named account.
                    // the name comes from the Watch app's system account picker = the user's choice
                    String name = data.readString();
                    int caller = Binder.getCallingUid() / 100000;
                    if (watchRole || caller != linkedWatchUser || current == null || !current.isOpen() || name == null) {
                        reply.writeString(null);
                        reply.writeBundle(null);
                        return true;
                    }
                    long ident = Binder.clearCallingIdentity();
                    try {
                        android.accounts.AccountManager am = android.accounts.AccountManager.get(context);
                        for (android.accounts.Account a : am.getAccountsByType(GOOGLE_TYPE)) {
                            if (!a.name.equals(name)) continue;
                            reply.writeString(am.getPassword(a));
                            Bundle extras = new Bundle();
                            for (String key : ACCOUNT_KEYS) extras.putString(key, am.getUserData(a, key));
                            reply.writeBundle(extras);
                            Log.d(TAG, "handed one google account to the watch");
                            return true;
                        }
                    } finally {
                        Binder.restoreCallingIdentity(ident);
                    }
                    reply.writeString(null);
                    reply.writeBundle(null);
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
    }

    private boolean isInMyProfileGroup(int uid) {
        UserManager um = context.getSystemService(UserManager.class);
        if (um == null) return false;
        int caller = uid / 100000;
        for (UserHandle user : um.getUserProfiles()) {
            if (userId(user) == caller) return true;
        }
        return false;
    }

    private void start(IBinder remote, Pipe inbound, String peerKind) {
        if (current != null && current.isOpen()) {
            // new hello beats a zombie link
            Log.d(TAG, "replacing old local link");
            current.closeQuietly();
        }
        MessageHandler messageHandler = wearable.createLocalMessageHandler();
        BinderConnection connection = new BinderConnection(remote, inbound, messageHandler);
        current = connection;
        Log.d(TAG, "local link up with " + peerKind);
        Thread thread = new Thread(() -> {
            connection.run();
            Log.d(TAG, "local link with " + peerKind + " ended");
            handler.post(() -> {
                if (current == connection) current = null;
                if (watchRole) {
                    unbindQuietly(phoneBinding);
                    phoneBinding = null;
                    connecting = false;
                    scheduleRetry();
                }
            });
        }, "GmsWearLocalLink");
        thread.start();
    }

    // ---- plumbing ----

    private Intent peerServiceIntent() {
        return new Intent().setClassName(context.getPackageName(), LocalPeerService.class.getName());
    }

    private UserHandle findParentUser() {
        UserManager um = context.getSystemService(UserManager.class);
        if (um == null) return null;
        try {
            Method m = UserManager.class.getMethod("getProfileParent", UserHandle.class);
            UserHandle parent = (UserHandle) m.invoke(um, Process.myUserHandle());
            if (parent != null) return parent;
        } catch (Exception e) {
            Log.d(TAG, "getProfileParent not usable (" + e.getCause() + "), guessing");
        }
        // fallback: lowest user in the group that isn't us, which is the parent in practice
        int me = userId(Process.myUserHandle());
        UserHandle best = null;
        List<UserHandle> profiles = um.getUserProfiles();
        for (UserHandle user : profiles) {
            int id = userId(user);
            if (id != me && (best == null || id < userId(best))) best = user;
        }
        return best;
    }

    private boolean bindAsUser(Intent intent, ServiceConnection conn, UserHandle user) {
        try {
            Method m = Context.class.getMethod("bindServiceAsUser", Intent.class, ServiceConnection.class, int.class, UserHandle.class);
            return (Boolean) m.invoke(context, intent, conn, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT, user);
        } catch (Exception e) {
            Log.w(TAG, "bindServiceAsUser blew up (missing INTERACT_ACROSS_USERS?)", e);
            return false;
        }
    }

    private void unbindQuietly(ServiceConnection conn) {
        if (conn == null) return;
        try {
            context.unbindService(conn);
        } catch (Exception ignored) {
        }
    }

    static int userId(UserHandle user) {
        // UserHandle.hashCode() is literally the user id, getIdentifier() is hidden-ish
        return user.hashCode();
    }

    static void enforceSameApp() {
        int caller = Binder.getCallingUid() % 100000;
        if (caller != Process.myUid() % 100000) {
            throw new SecurityException("local wear link is microG-only, go away");
        }
    }

    /** inbound half: the peer pushes chunks at us, we stitch them back into pieces */
    static class Pipe extends Binder {
        private static final byte[] EOF = new byte[0];
        private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        private final ByteArrayOutputStream partial = new ByteArrayOutputStream();

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            enforceSameApp();
            if (code == TX_CHUNK) {
                boolean last = data.readInt() != 0;
                byte[] chunk = data.createByteArray();
                synchronized (partial) {
                    if (chunk != null) partial.write(chunk, 0, chunk.length);
                    if (last) {
                        queue.offer(partial.toByteArray());
                        partial.reset();
                    }
                }
                return true;
            }
            if (code == TX_CLOSE) {
                queue.offer(EOF);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }

        byte[] take() throws IOException {
            try {
                byte[] bytes = queue.take();
                if (bytes == EOF) {
                    queue.offer(EOF); // stay closed for anyone else reading
                    throw new IOException("local link closed");
                }
                return bytes;
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }

        void eof() {
            queue.offer(EOF);
        }
    }

    static class BinderConnection extends WearableConnection {
        private final IBinder remote;
        private final Pipe inbound;
        private final IBinder.DeathRecipient death;
        private volatile boolean open = true;

        BinderConnection(IBinder remote, Pipe inbound, Listener listener) {
            super(listener);
            this.remote = remote;
            this.inbound = inbound;
            this.death = () -> {
                open = false;
                inbound.eof();
            };
            try {
                remote.linkToDeath(death, 0);
            } catch (RemoteException e) {
                open = false;
                inbound.eof();
            }
        }

        boolean isOpen() {
            return open;
        }

        @Override
        protected synchronized void writeMessagePiece(MessagePiece piece) throws IOException {
            if (!open) throw new IOException("local link closed");
            byte[] bytes = MessagePiece.ADAPTER.encode(piece);
            int offset = 0;
            do {
                int len = Math.min(CHUNK_SIZE, bytes.length - offset);
                byte[] chunk = new byte[len];
                System.arraycopy(bytes, offset, chunk, 0, len);
                offset += len;
                Parcel data = Parcel.obtain();
                try {
                    data.writeInt(offset >= bytes.length ? 1 : 0);
                    data.writeByteArray(chunk);
                    remote.transact(TX_CHUNK, data, null, IBinder.FLAG_ONEWAY);
                } catch (RemoteException e) {
                    open = false;
                    inbound.eof();
                    throw new IOException(e);
                } finally {
                    data.recycle();
                }
            } while (offset < bytes.length);
        }

        @Override
        protected MessagePiece readMessagePiece() throws IOException {
            return MessagePiece.ADAPTER.decode(inbound.take());
        }

        @Override
        public void close() throws IOException {
            closeQuietly();
        }

        void closeQuietly() {
            if (!open) return;
            open = false;
            Parcel data = Parcel.obtain();
            try {
                remote.transact(TX_CLOSE, data, null, IBinder.FLAG_ONEWAY);
            } catch (RemoteException ignored) {
            } finally {
                data.recycle();
            }
            try {
                remote.unlinkToDeath(death, 0);
            } catch (Exception ignored) {
            }
            inbound.eof();
        }
    }
}
