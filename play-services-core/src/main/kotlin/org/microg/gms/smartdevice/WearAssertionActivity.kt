package org.microg.gms.smartdevice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionRequest
import org.microg.gms.fido.core.transport.CtapStatus
import org.microg.gms.fido.core.transport.screenlock.ScreenLockTransportHandler
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Connects the blocking D2D worker to a lifecycle-owned, per-use biometric prompt. */
class WearAssertionActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = pending.get()?.takeIf { it.id == intent.getStringExtra(EXTRA_ID) }
        if (request == null || Build.VERSION.SDK_INT < 23 || !request.result.isActive ||
            !request.claimed.compareAndSet(false, true)) {
            finish()
            return
        }
        val job = lifecycleScope.launch {
            try {
                val assertion = ScreenLockTransportHandler(this@WearAssertionActivity)
                    .signWearAccount(request.options, request.account)
                request.result.complete(assertion?.let { byteArrayOf(0) + it.encodePayload() }
                    ?: byteArrayOf(CtapStatus.CTAP2_ERR_NO_CREDENTIALS.code))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                request.result.complete(byteArrayOf(CtapStatus.CTAP2_ERR_OPERATION_DENIED.code))
            } finally {
                request.result.complete(byteArrayOf(CtapStatus.CTAP2_ERR_OPERATION_DENIED.code))
                finish()
            }
        }
        request.result.invokeOnCompletion { if (request.result.isCancelled) job.cancel() }
    }

    private class Request(val options: AuthenticatorGetAssertionRequest, val account: String) {
        val id = UUID.randomUUID().toString()
        val claimed = AtomicBoolean()
        val result = CompletableDeferred<ByteArray>()
    }

    companion object {
        private const val EXTRA_ID = "wearAssertionId"
        private val pending = AtomicReference<Request?>()

        internal fun exchange(context: Context, options: AuthenticatorGetAssertionRequest, account: String): ByteArray {
            val request = Request(options, account)
            if (!pending.compareAndSet(null, request)) return byteArrayOf(CtapStatus.CTAP1_ERR_CHANNEL_BUSY.code)
            try {
                context.startActivity(Intent(context, WearAssertionActivity::class.java)
                    .putExtra(EXTRA_ID, request.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return runBlocking { withTimeoutOrNull(25_000L) { request.result.await() } }
                    ?: byteArrayOf(CtapStatus.CTAP2_ERR_USER_ACTION_TIMEOUT.code)
            } catch (_: android.content.ActivityNotFoundException) {
                return byteArrayOf(CtapStatus.CTAP2_ERR_OPERATION_DENIED.code)
            } finally {
                request.result.cancel()
                pending.compareAndSet(request, null)
            }
        }
    }
}
