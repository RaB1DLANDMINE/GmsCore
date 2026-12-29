package org.microg.gms.smartdevice

import android.content.Context
import android.content.Intent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.UUID

/** Shared live state for the on-screen account-copy progress popup, updated by the D2D controller. */
object WearTransferProgress {
    internal const val REQUEST_ID = "wearTransferRequestId"
    @Volatile var title: String = "Copying Google account"
    @Volatile var status: String = "Starting…"
    @Volatile var finished: Boolean = false
    @Volatile var ok: Boolean = false

    private val listeners = CopyOnWriteArrayList<Runnable>()
    fun addListener(r: Runnable) { listeners.add(r) }
    fun removeListener(r: Runnable) { listeners.remove(r) }
    private fun notifyListeners() { for (l in listeners) runCatching { l.run() } }

    internal class Confirmation(val accounts: List<String>) {
        val id: String = UUID.randomUUID().toString()
        private val done = CountDownLatch(1)
        @Volatile private var selected: String? = null

        @Synchronized fun complete(account: String?) {
            if (done.count == 0L) return
            selected = account?.takeIf { it in accounts }
            done.countDown()
        }

        fun await(): String? {
            if (!done.await(90, TimeUnit.SECONDS)) complete(null)
            return selected
        }
    }

    @Volatile internal var confirmation: Confirmation? = null
        private set

    internal fun confirm(context: Context, watchName: String, accounts: List<String>): String? {
        val request = Confirmation(accounts)
        synchronized(this) {
            if (confirmation != null) return null
            title = "Copying Google account"
            status = "Choose an account to use on $watchName."
            finished = false; ok = false
            confirmation = request
        }
        notifyListeners()
        try {
            context.startActivity(Intent(context, WearTransferProgressActivity::class.java)
                .putExtra(REQUEST_ID, request.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return request.await()
        } catch (_: android.content.ActivityNotFoundException) {
            return null
        } finally {
            request.complete(null)
            confirmation = null
            notifyListeners()
        }
    }

    fun update(s: String) { status = s; notifyListeners() }

    fun finish(success: Boolean, s: String) { status = s; ok = success; finished = true; notifyListeners() }
}
