package org.microg.gms.smartdevice

import android.accounts.AccountManager
import android.app.KeyguardManager
import android.content.Context
import android.util.Log
import com.google.android.gms.BuildConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.cryptauth.CryptAuthKeyStore
import org.microg.gms.cryptauth.enrollAccountKeys
import org.microg.gms.fido.core.transport.CtapStatus

/**
 * Source-side Smart Setup bootstrap exchange over the live D2D channel (gitf.j/C/giqe in stock).
 * Sends the initial configuration, then starts the watch account UI after local confirmation.
 */
class WearBootstrapSession private constructor(
    private val context: Context,
    endpoint: WearFidoTransport.Endpoint?,
) {
    constructor(context: Context) : this(context, null)

    private var sessionId: Long? = null
    private var confirmedAccount: String? = null
    private val fidoTransport = WearFidoTransport(endpoint ?: WearDirectTransferCtap({ sessionId }) { request ->
        val account = confirmedAccount
        // Sign the watch's google.com GetAssertion with the CryptAuth-enrolled fido:android_software_key
        // (persisted by FIDO_WEAR_ENROLL). The user already confirmed the account, so no extra biometric.
        val reply = if (account != null && AccountManager.get(context).getAccountsByType("com.google").any { it.name == account }) {
            val assertion = context.buildWearAccountAssertion(request, account)
            if (assertion != null) byteArrayOf(0) + assertion.encodePayload()
            else byteArrayOf(CtapStatus.CTAP2_ERR_NO_CREDENTIALS.code)
        } else {
            byteArrayOf(CtapStatus.CTAP2_ERR_NO_CREDENTIALS.code)
        }
        val status = CtapStatus.fromByte(reply[0])
        Log.i(TAG, "fido: assertion result=$status")
        when (status) {
            CtapStatus.CTAP1_ERR_SUCCESS -> {
                // The phone's part is done: we signed the google.com assertion the watch asked for. The
                // watch now completes sign-in with Google on its own. Report success now so the popup stops
                // showing the "No account was copied" failure; keep the channel open (don't force terminal)
                // so the proven flow is untouched, and guard against a late watch message flipping it back.
                succeeded = true
                WearTransferProgress.finish(true, "Account sent to your watch. Finish setup on the watch.")
            }
            CtapStatus.CTAP2_ERR_NO_CREDENTIALS ->
                finish(context.getString(com.google.android.gms.R.string.wear_account_transfer_fido_unavailable))
            else -> finish("The phone could not verify the watch’s sign-in request. No account was copied.")
        }
        reply
    })

    private var watchName: String? = null
    private var canStartAccountUi = false
    private var sawOptions = false
    private var confirmed = false
    private var succeeded = false
    var terminal = false
        private set
    var sawAuthResponse = false
        private set
    /** Per-account outcome from the watch, null until it sends one. */
    var transferResults: JSONArray? = null
        private set

    companion object { private const val TAG = "GmsDirectTransfer" }

    fun onMessage(plain: ByteArray): List<ByteArray> {
        val json = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) {
            Log.w(TAG, "bootstrap: non-JSON message (${plain.size}B)"); return emptyList()
        }
        return when {
            json.has("bootstrapOptions") -> onBootstrapOptions(json.getJSONObject("bootstrapOptions"))
            json.has("secondDeviceAuthPayload") -> {
                val payload = json.optJSONObject("secondDeviceAuthPayload")
                val hasFidoMessage = payload?.has("fidoMessage") == true
                val sessions = payload?.optJSONArray("startSessionResponses")
                val results = (0 until minOf(sessions?.length() ?: 0, 16)).joinToString { index ->
                    val session = sessions?.optJSONObject(index)
                    "status=${session?.optInt("status", -1)} rejection=${session?.optInt("rejectionReason", -1)}"
                }
                Log.i(TAG, "bootstrap: RX second-device auth response: " +
                    "state=${json.optInt("bootstrapState", -1)} sessions=${sessions?.length() ?: 0} " +
                    "fallback=${payload?.optInt("sourceFallbackStatus", -1)} " +
                    "hasFidoMessage=$hasFidoMessage [$results]")
                if (hasFidoMessage) {
                    return onFidoMessage(payload?.opt("fidoMessage") as? String)
                }
                if (!sawAuthResponse) {
                    sawAuthResponse = true
                    WearTransferProgress.update("The watch responded. Checking for any follow-up…")
                }
                emptyList()
            }
            json.has("accountBootstrapPayload") -> onAccountBootstrap(json.getJSONObject("accountBootstrapPayload"))
            json.has("accountTransferResults") -> {
                val results = json.getJSONArray("accountTransferResults")
                transferResults = results
                Log.i(TAG, "bootstrap: RX transfer results " + (0 until results.length()).joinToString {
                    "result=${results.optJSONObject(it)?.optInt("RESULT", -1)}"
                })
                if ((0 until results.length()).any { results.optJSONObject(it)?.optInt("RESULT") == 1 }) {
                    terminal = true
                    succeeded = true
                    WearTransferProgress.finish(true, "Account copied to your watch.")
                } else {
                    succeeded = false
                    finish("The watch couldn't add the account.")
                }
                emptyList()
            }
            else -> { Log.i(TAG, "bootstrap: RX other payload"); emptyList() }
        }
    }

    private fun onBootstrapOptions(bo: JSONObject): List<ByteArray> {
        if (sawOptions) return emptyList()
        sawOptions = true
        if (bo.has("sessionId") && !bo.isNull("sessionId")) sessionId = bo.getLong("sessionId")
        watchName = bo.optString("deviceName", "your watch").take(64)
        val flags = bo.optLong("optionFlags")
        val requiredFlags = (1L shl 11) or (1L shl 13)
        canStartAccountUi = flags and requiredFlags == requiredFlags
        Log.i(TAG, "bootstrap: RX BootstrapOptions")
        return listOf(buildConfigs())
    }

    fun awaitStartMessage(): ByteArray? {
        val watch = watchName ?: return null
        watchName = null
        if (!canStartAccountUi) {
            terminal = true
            Log.i(TAG, "bootstrap: watch did not advertise the account UI flow")
            return null
        }
        val accounts = AccountManager.get(context).getAccountsByType("com.google").map { it.name }
        if (accounts.isEmpty()) {
            terminal = true
            Log.i(TAG, "bootstrap: no Google account on this phone")
            return null
        }
        val account = WearTransferProgress.confirm(context, watch, accounts)
        if (account == null) {
            finish("Account selection was cancelled or timed out")
            Log.i(TAG, "bootstrap: local confirmation did not complete")
            return null
        }
        // fresh install = no keys yet. nothing else enrolls them, so without this setup hangs on "obtaining account info"
        if (CryptAuthKeyStore(context).get(account) == null) {
            WearTransferProgress.update("Registering this phone with Google…")
            val result = runCatching { runBlocking { context.enrollAccountKeys(account) } }
                .getOrElse { "enroll threw ${it.javaClass.simpleName}: ${it.message}" }
            Log.i(TAG, "bootstrap: key enroll: $result")
            if (CryptAuthKeyStore(context).get(account) == null) {
                finish("Google didn't accept this phone's keys. No account was copied.")
                return null
            }
        }
        WearTransferProgress.update("Confirmed. Waiting for the watch to open account setup…")
        val selected = JSONObject().put("name", account).put("type", "com.google")
        val payload = JSONObject().put("isTransferUnicorn", false)
            .put("bootstrapAccounts", JSONArray().put(selected))
        confirmed = true
        confirmedAccount = account
        Log.i(TAG, "bootstrap: local confirmation complete; sending account UI start")
        return JSONObject().put("protocolVersion", 3).put("bootstrapState", 5)
            .put("secondDeviceAuthPayload", payload).toString().toByteArray(Charsets.UTF_8)
    }

    private fun onFidoMessage(encoded: String?): List<ByteArray> {
        if (!confirmed || encoded == null) {
            finish("The watch sent an unexpected account transfer message.")
            return emptyList()
        }
        return try {
            listOfNotNull(fidoTransport.accept(encoded))
        } catch (_: IllegalArgumentException) {
            finish("The watch sent an invalid account transfer message.")
            emptyList()
        }
    }

    private fun finish(message: String) {
        terminal = true
        // Never flip a completed success back to a failure message (a late watch result may arrive).
        if (succeeded) return
        WearTransferProgress.finish(false, message)
    }

    private fun onAccountBootstrap(abp: JSONObject): List<ByteArray> {
        if (abp.has("challenges")) {
            val challenges = abp.getJSONArray("challenges")
            Log.i(TAG, "bootstrap: RX ${challenges.length()} challenge(s)")
            finish("The watch reached the account step. Account copy is not available in this build.")
            return emptyList()
        }
        if (abp.has("userCredentials")) {
            Log.i(TAG, "bootstrap: RX userCredentials")
            WearTransferProgress.update("Credentials received — watch is adding the account")
            return emptyList()
        }
        Log.i(TAG, "bootstrap: RX accountBootstrapPayload")
        return emptyList()
    }

    private fun buildConfigs(): ByteArray {
        val androidId = LastCheckinInfo.read(context).androidId
        val deviceDetails = JSONObject()
            .put("androidId", androidId)
            .put("gmsVersion", BuildConfig.VERSION_CODE)
            .put("model", android.os.Build.MODEL)
            .put("deviceType", 1) // source = android phone
            .put("hasLockscreen", (context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isDeviceSecure)
            .put("hasConnectivity", true)
            .put("useEnrollment2", true)
            .put("deviceFingerprint", android.os.Build.FINGERPRINT)
            .put("instanceId", "")
        // gipx option flags: bit i uses 1<<(i-1). Source advertises bit 2 (the flag gitf always sets).
        val flagBit2 = 1L shl 1
        // The reference sender omits its local account list from the initial wire reply.
        val configs = JSONObject()
            .put("hasUserConfirmed", false)
            .put("supportsUnencryptedCommunication", false)
            // A positive packet size switches the peer to packet mode after this reply.
            // This controller only implements the length-prefixed stream mode.
            .put("maxPacketSize", 0)
            .put("optionFlags", flagBit2)
            .put("optionFlagSetIndicators", flagBit2)
            .put("deviceDetails", deviceDetails)
        return JSONObject().put("protocolVersion", 3).put("bootstrapConfigurations", configs)
            .toString().toByteArray(Charsets.UTF_8)
    }

}
