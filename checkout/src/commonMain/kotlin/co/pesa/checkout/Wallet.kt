package co.pesa.checkout

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * What a wallet sheet hands back once the payer approved the payment.
 *
 * [token] is the wallet's payment token, base64: the `paymentData` of the
 * Apple Pay token, or the UTF-8 `tokenizationData.token` of Google Pay.
 * The SDK sends it to the checkout once and keeps nothing. [payerName] and
 * [payerCountry] (ISO 3166-1 alpha-2) come from the billing contact.
 * [cardBrand] and [cardLast4] are what the sheet showed; either may be
 * empty.
 */
data class WalletAuthorization(
    val token: String,
    val payerName: String,
    val payerCountry: String,
    val cardBrand: String,
    val cardLast4: String,
) {
    override fun toString(): String = "WalletAuthorization($cardBrand •••• $cardLast4, $payerCountry)"
}

/**
 * Opens the platform's wallet sheet. `GooglePaySheet` on Android and
 * `ApplePaySheet` on iOS, or [walletSheet] from common code. Tests and
 * other platforms pass their own.
 */
interface WalletSheet {
    /** True when this device can pay with [wallet] for [session]. */
    suspend fun isAvailable(wallet: WalletKind, session: CheckoutSession): Boolean

    /**
     * Shows the sheet for [session]'s amount. Returns null when the payer
     * closed it. Throws [PesaCheckoutException.Code.WALLET_UNAVAILABLE]
     * when the sheet cannot be shown.
     */
    suspend fun authorize(wallet: WalletKind, session: CheckoutSession): WalletAuthorization?
}

/**
 * The platform's wallet sheet. [context] is the `ComponentActivity` on
 * Android (required there). [applePayMerchantId] is the Apple Pay merchant
 * ID on iOS (required there). On the JVM the sheet is never available.
 */
expect fun walletSheet(context: Any? = null, applePayMerchantId: String? = null): WalletSheet

/**
 * The Google Pay `PaymentDataRequest` for [session], as JSON. Throws
 * [PesaCheckoutException.Code.WALLET_UNAVAILABLE] when the session does not
 * offer Google Pay.
 */
fun googlePayRequestJson(session: CheckoutSession): String {
    val g = googlePayConfig(session)
    return buildJsonObject {
        put("apiVersion", 2)
        put("apiVersionMinor", 0)
        put("allowedPaymentMethods", buildJsonArray { add(googlePayCardMethod(g, tokenization = true)) })
        putJsonObject("merchantInfo") {
            put("merchantName", g.merchantName)
            g.merchantId?.takeIf { it.isNotEmpty() }?.let { put("merchantId", it) }
        }
        putJsonObject("transactionInfo") {
            put("totalPriceStatus", "FINAL")
            put("totalPrice", session.amount)
            put("currencyCode", session.currency)
            put("countryCode", g.countryCode)
        }
    }.toString()
}

/** The Google Pay `IsReadyToPayRequest` for [session], as JSON. */
internal fun googlePayIsReadyToPayJson(session: CheckoutSession): String {
    val g = googlePayConfig(session)
    return buildJsonObject {
        put("apiVersion", 2)
        put("apiVersionMinor", 0)
        put("allowedPaymentMethods", buildJsonArray { add(googlePayCardMethod(g, tokenization = false)) })
    }.toString()
}

private fun googlePayConfig(session: CheckoutSession): GooglePayConfig =
    session.wallets.googlePay ?: throw walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session)

private fun googlePayCardMethod(g: GooglePayConfig, tokenization: Boolean): JsonObject = buildJsonObject {
    put("type", "CARD")
    putJsonObject("parameters") {
        putJsonArray("allowedAuthMethods") { add("PAN_ONLY"); add("CRYPTOGRAM_3DS") }
        put("allowedCardNetworks", JsonArray(g.allowedCardNetworks.map(::JsonPrimitive)))
        put("billingAddressRequired", true)
        putJsonObject("billingAddressParameters") { put("format", "MIN") }
    }
    if (tokenization) {
        putJsonObject("tokenizationSpecification") {
            put("type", "PAYMENT_GATEWAY")
            putJsonObject("parameters") {
                put("gateway", g.gatewayId)
                put("gatewayMerchantId", g.gatewayMerchantId)
            }
        }
    }
}

/** Reads the `PaymentData` JSON Google Pay answers into a [WalletAuthorization]. */
@OptIn(ExperimentalEncodingApi::class)
internal fun googlePayAuthorization(paymentDataJson: String): WalletAuthorization {
    val method = Json.parseToJsonElement(paymentDataJson).jsonObject.obj("paymentMethodData")
    val info = method.obj("info")
    val billing = info.obj("billingAddress")
    val token = method.obj("tokenizationData").str("token")
    return WalletAuthorization(
        token = Base64.encode(token.encodeToByteArray()),
        payerName = billing.str("name"),
        payerCountry = billing.str("countryCode"),
        cardBrand = info.str("cardNetwork").lowercase(),
        cardLast4 = info.str("cardDetails"),
    )
}

private fun JsonObject?.obj(key: String): JsonObject? = (this?.get(key) as? JsonObject)

private fun JsonObject?.str(key: String): String = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

/**
 * The payer's name as the gateway takes it: whitespace collapsed, at most
 * 26 characters (code points, so a surrogate pair is never split). A name
 * under 3 characters is sent as it is and the gateway refuses it with the
 * field `payer.name`.
 */
internal fun walletPayerName(name: String): String {
    val collapsed = name.split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ")
    var end = 0
    var points = 0
    while (end < collapsed.length && points < 26) {
        val pair = collapsed[end].isHighSurrogate() && end + 1 < collapsed.length && collapsed[end + 1].isLowSurrogate()
        end += if (pair) 2 else 1
        points++
    }
    return collapsed.substring(0, end).trimEnd()
}

private val WHITESPACE = Regex("""\s+""")

/** A wallet error in the client's language for [session]. */
internal fun walletException(code: PesaCheckoutException.Code, session: CheckoutSession? = null, locale: String? = null): PesaCheckoutException =
    PesaCheckoutException(code, PesaStrings.resolve(locale, session?.locale).errorMessage(code))
