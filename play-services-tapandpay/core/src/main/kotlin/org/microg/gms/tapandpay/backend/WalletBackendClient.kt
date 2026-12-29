/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.tapandpay.backend.proto.*

private const val TAG = "GmsWalletBackend"
private const val TAP_SCOPE = "oauth2:https://www.googleapis.com/auth/tapandpay"
private const val SETUP_SCOPE = "oauth2:https://www.googleapis.com/auth/sierra https://www.googleapis.com/auth/tapandpay"

class WalletAuthorizationRequired(val resolution: Intent) : IOException("Google account authorization is required")

/** GMS 26.44.32 gnli/gnlw: HTTP protobuf envelopes, not gRPC framing. Call off the main thread. */
class WalletBackendClient(private val context: Context, private val account: Account, private val sessionId: String,
                          private val callingPackage: String? = null, private val targetWearAndroidId: Long? = null) {
    private val accountManager = AccountManager.get(context)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private val androidId: Long
        get() = LastCheckinInfo.read(context).androidId.takeIf { it != 0L }
            ?: throw IOException("Google device registration is missing. Enable device registration in microG settings and retry.")

    private fun token(scope: String): String {
        val result = accountManager.getAuthToken(account, scope, null, false, null, null)
            .getResult(60, TimeUnit.SECONDS)
        @Suppress("DEPRECATION")
        val resolution = result.getParcelable<Intent>(AccountManager.KEY_INTENT)
        if (resolution != null) throw WalletAuthorizationRequired(resolution)
        return result.getString(AccountManager.KEY_AUTHTOKEN)?.takeIf(String::isNotBlank)
            ?: throw IOException("Google account did not return an authorization token")
    }

    private fun requestContext(): RequestContext {
        return RequestContext(
            android_id = targetWearAndroidId ?: androidId,
            // Stock gnli.i uses the watch ID as android_id and the phone ID as
            // proxy_android_id when a Wear target is supplied (gown.r / gnli.j).
            proxy_android_id = targetWearAndroidId?.let { androidId },
            // gnli sends the GMS build the protocol was recovered from; servers key features off it.
            client = ClientInfo(context.packageName, STOCK_VERSION_CODE, STOCK_VERSION_NAME, 1),
            calling_client = callingClient(),
            modules = listOf(ModuleToken("com.google.android.gms.tapandpay", ""), ModuleToken("com.google.android.gms.pay", "")),
            platform = 1,
            session_id = sessionId,
            // gnli's standard caller uses 3; iylc.a(i) returns i - 2.
            request_source = if (targetWearAndroidId != null) 3 else 1,
            device = DeviceInfo(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT.toLong(), Build.VERSION.RELEASE, Build.ID)
        )
    }

    /** gnli: iysl for glon.d (the calling app), only when it is installed. */
    private fun callingClient(): ClientInfo? {
        val name = callingPackage?.takeIf(String::isNotBlank) ?: return null
        return try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(name, 0)
            @Suppress("DEPRECATION")
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            ClientInfo(name, code.toString(), info.versionName.orEmpty())
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun post(path: String, body: ByteArray, scope: String = SETUP_SCOPE): ByteArray {
        val encoded = RequestEnvelope(requestContext(), Payload(body = body.toByteString())).encode()
        val url = (if (path.startsWith("g/")) "https://pay-users-pa.googleapis.com/"
            else "https://androidpay-users-pa.googleapis.com/cm/").toHttpUrl().newBuilder()
            .addEncodedPathSegments(path)
            .addQueryParameter("forcehl", "1")
            .addQueryParameter("hl", Locale.getDefault().toLanguageTag()).build()
        var authToken = token(scope)
        repeat(2) { attempt ->
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $authToken")
                .header("User-Agent", "androidpay $STOCK_VERSION_NAME-v$STOCK_VERSION_CODE (Android ${Build.PRODUCT} ${Build.ID} ${Build.MODEL} ${Build.TAGS})")
                .post(encoded.toRequestBody("application/x-protobuf".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                Log.d(TAG, "$path: HTTP ${response.code}")
                if (response.code == 401 && attempt == 0) {
                    accountManager.invalidateAuthToken("com.google", authToken)
                    authToken = token(scope)
                } else {
                    if (!response.isSuccessful) {
                        val source = response.body?.source()
                        val bytes = if (source == null) ByteArray(0) else { source.request(64 * 1024); source.buffer.readByteArray(minOf(source.buffer.size, 64L * 1024)) }
                        val detail = describeHttpError(response.header("Content-Type"), bytes)
                        Log.w(TAG, "$path: HTTP ${response.code} ${response.header("Content-Type").orEmpty()}: ${detail.orEmpty()}")
                        throw IOException("$path: HTTP ${response.code}" + (detail?.let { "\n$it" } ?: ""))
                    }
                    val source = response.body?.source() ?: throw IOException("$path: empty HTTP response")
                    // Bound untrusted response allocation; don't log the body (it can contain secrets).
                    if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("$path: response too large")
                    return decodeWalletResponse(path, source.readByteArray())
                }
            }
        }
        throw IOException("$path: authentication failed")
    }

    /**
     * `g/valuables/syncvaluables` (fjtq): full pass list for the account. Read-only. We always send an empty
     * held list, so the answer is everything the account has and the cache just gets replaced.
     */
    fun syncValuables(capabilities: List<Int>, country: String): SyncValuablesResponse {
        val now = System.currentTimeMillis()
        val request = SyncValuablesRequest(
            capabilities = capabilities,
            timezone = java.util.TimeZone.getDefault().id,
            client_time = ValuablesTimestamp(seconds = now / 1000, nanos = ((now % 1000) * 1_000_000).toInt()),
            country = country
        )
        return SyncValuablesResponse.ADAPTER.decode(post("g/valuables/syncvaluables", request.encode()))
    }

    fun checkAccount(): AccountEnablementResponse = AccountEnablementResponse.ADAPTER.decode(
        post("r/compliance/getaccountenablementstatus", EmptyRequest().encode(), TAP_SCOPE)
    )

    fun getTerms(): TermsResponse = TermsResponse.ADAPTER.decode(
        post("t/termsofservice/get", EmptyRequest().encode())
    )

    fun registerWallet(): RegisterWalletResponse = RegisterWalletResponse.ADAPTER.decode(
        // Optional fields intentionally omitted until normal phone registration requirements
        // are established. The server may reject this bootstrap request; surface that result.
        post("t/setup/registerwallet", RegisterWalletRequest().encode())
    )

    fun listUntokenizedCards(): ListUntokenizedCardsResponse = ListUntokenizedCardsResponse.ADAPTER.decode(
        post("t/untokenizedcards/list", ListUntokenizedCardsRequest(
            client_token = PaymentsClientTokenFactory.create(context).toByteString()
        ).encode())
    )

    /**
     * `t/security/getnonce`: returns the server nonce a DroidGuard `tapandpay_attestation` verdict
     * must be computed over. Read-only; it does not mutate the payment account.
     */
    fun getNonce(): ByteArray = GetNonceResponse.ADAPTER.decode(
        post("t/security/getnonce", GetNonceRequest().encode())
    ).nonce?.takeIf { it.size > 0 }?.toByteArray() ?: throw IOException("getnonce: server returned an empty nonce")

    /**
     * `t/cardtokenization/checkeligibility` (CheckEligibilityStep 10 / gorg). Determines the bundle type,
     * the eligibility receipt and the card reference that tokenizecard needs. Read-only for the account.
     */
    fun checkEligibility(callbackData: ByteString?, instrumentId: String, entryPoint: Int, clientType: Int): CheckEligibilityResponse {
        val request = CheckEligibilityRequest(
            // Cgoto: callback data takes precedence; the bare card reference is only used without it.
            card = if (callbackData == null) CardReference(instrument_id = instrumentId) else null,
            callback_data = callbackData,
            device = deviceInfo(),
            new_card = false,
            session_id = sessionId,
            client_type = clientType,
            supported_tsps = SUPPORTED_TSPS,
            calling_package = callingPackage.orEmpty(),
            supported_bundles = SUPPORTED_BUNDLES,
            capabilities = listOf(2, 3),
            entry_point = entryPoint,
            tokenization_method = 1
        )
        return CheckEligibilityResponse.ADAPTER.decode(post("t/cardtokenization/checkeligibility", request.encode()))
    }

    /**
     * `e/cardtokenization/tokenizecard` (gowy/gosb) using the checkeligibility result. Only the MCBP
     * bundle is supported: it carries an empty iyfu and no device crypto. MUTATING: tokenizes a real card
     * and may trigger identity verification; callers must gate it behind explicit user consent.
     */
    fun tokenizeCard(card: CardReference, receipt: ByteString?, attestation: AttestationContext): TokenizeCardResponse {
        val request = TokenizeCardRequest(
            card = card,
            eligibility_receipt = receipt?.takeIf { it.size > 0 },
            verdict = attestation.verdict,
            attestation = attestation,
            device = deviceInfo(),
            crypto_parameters = ByteString.EMPTY,
            session_id = sessionId,
            calling_package = callingPackage.orEmpty(),
            entry_point = 1 // iylx.TOKENIZATION_METHOD_HCE
        )
        return TokenizeCardResponse.ADAPTER.decode(
            post("e/cardtokenization/tokenizecard", request.encode())
        )
    }

    private fun deviceInfo(): TokenizeDeviceInfo {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        // gpbr.b uses the radio network type, not the presence of a TelephonyManager.
        // Permission denial is unknown, rather than evidence that cellular is active.
        val networkType = try {
            @Suppress("DEPRECATION")
            if (tm == null || tm.networkType == 0) 2 else 1
        } catch (_: SecurityException) {
            0
        }
        return TokenizeDeviceInfo(
            brand = Build.BRAND,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            network_operator = tm?.networkOperator.orEmpty(),
            network_type = networkType, // iyhi: UNKNOWN=0, CELLULAR=1, WIFI=2
            os_version = Build.VERSION.RELEASE,
            timezone = java.util.TimeZone.getDefault().id,
            // gpbr.e: iyhj CARRIER=1 when auto_time_zone is on, else USER=2.
            timezone_source = if (android.provider.Settings.Global.getInt(context.contentResolver, "auto_time_zone", 0) > 0) 1 else 2,
            // gpbr.c: iyld MOBILE=1 unless the device is a tablet (smallest width >= 600dp).
            device_type = if (context.resources.configuration.smallestScreenWidthDp >= 600) 2 else 1
        )
    }

    /**
     * `t/cardtokenization/savetoplatform` (govw.i): runs after tokenizecard when the Payments
     * verification returned integrator callback data. MUTATING: links the card to this platform.
     */
    fun saveToPlatform(card: CardReference, callbackData: ByteString): SaveToPlatformResponse {
        require(callbackData.size > 0)
        return SaveToPlatformResponse.ADAPTER.decode(post("t/cardtokenization/savetoplatform", SaveToPlatformRequest(
            callback_data = callbackData,
            card = card,
            session_id = sessionId,
            tokenization_method = 1 // iylx.TOKENIZATION_METHOD_HCE
        ).encode()))
    }

    fun acceptTerms(terms: TermsResponse) {
        post("t/termsofservice/update", UpdateTermsRequest(
            field1 = terms.field2 ?: 0,
            field2 = terms.field3 ?: 0,
            // goxc/gorg hardcode the GMS build number here.
            version_code = STOCK_VERSION_CODE,
            locale = terms.field4.orEmpty(),
            document_url = terms.field1.orEmpty(),
            android_id = androidId
        ).encode())
    }

    fun submitVerification(request: InstrumentSubmitRequest, secureHeaders: List<String>): InstrumentSubmitResponse {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        val version = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return InstrumentManagerTransport(
            http,
            { token("oauth2:https://www.googleapis.com/auth/sierra") },
            { accountManager.invalidateAuthToken("com.google", it) },
            version.toString()
        ).submit(request, secureHeaders)
    }

    companion object {
        // GMS 26.44.32 values used by gnli for iysl and the User-Agent.
        private const val STOCK_VERSION_CODE = "264432035"
        private const val STOCK_VERSION_NAME = "26.44.32 (260400-1015688330)"
        // gokt.c (iylt TSPs) and gokt.a (iylk bundles), as advertised by stock without optional flags.
        private val SUPPORTED_TSPS = listOf(3, 4, 5, 7, 9, 8, 11, 10, 19, 17, 18, 22, 24, 23)
        private val SUPPORTED_BUNDLES = listOf(1, 2, 3, 12, 7, 25, 8, 9, 18, 22, 24, 31, 23, 30)
        private const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
    }
}
