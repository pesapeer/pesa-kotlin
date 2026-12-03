package co.pesa.checkout

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Where the intent is. Only [OPEN] accepts a card. */
@Serializable
enum class IntentState {
    @SerialName("open") OPEN,
    @SerialName("authorized") AUTHORIZED,
    @SerialName("settled") SETTLED,
    @SerialName("expired") EXPIRED,
    @SerialName("cancelled") CANCELLED;

    val isFinal: Boolean get() = this != OPEN
}

/** Where the latest card attempt is. */
@Serializable
enum class AttemptState {
    @SerialName("pending") PENDING,
    @SerialName("requires_3ds") REQUIRES_3DS,
    @SerialName("authorized") AUTHORIZED,
    @SerialName("captured") CAPTURED,
    @SerialName("declined") DECLINED,
    @SerialName("failed") FAILED,
    @SerialName("cancelled") CANCELLED,
    @SerialName("refunded") REFUNDED,
    @SerialName("unknown") UNKNOWN;

    /** True once the acquirer has answered and nothing more will happen without the app. */
    val isSettled: Boolean get() = this == AUTHORIZED || this == CAPTURED || this == DECLINED || this == FAILED || this == CANCELLED || this == REFUNDED
}

@Serializable
data class CardSummary(
    val brand: String = "",
    val last4: String = "",
    val expiry: String = "",
    val holderName: String = "",
    val token: String = "",
)

@Serializable
data class Attempt(
    val state: AttemptState,
    val challengeUrl: String = "",
    val card: CardSummary = CardSummary(),
    val failureReason: String = "",
    val declineCode: String = "",
)

@Serializable
data class Merchant(
    val displayName: String = "",
    val logoUrl: String = "",
    val supportUrl: String = "",
)

/** Whether the form asks the CVV again for a saved card. A missing or unknown value reads as [NEVER]. */
@Serializable
enum class SavedCardSecurityCode {
    @SerialName("required") REQUIRED,
    @SerialName("optional") OPTIONAL,
    @SerialName("never") NEVER,
}

/** A card the customer kept on file. [token] is opaque: pass it to [PesaCheckout.payWithSavedCard] and nowhere else. */
@Serializable
data class SavedCard(
    val token: String = "",
    val brand: String = "",
    val last4: String = "",
    val expiry: String = "",
    val holderName: String = "",
) {
    val cardBrand: CardBrand get() = CardBrand.parse(brand)

    /** The expiry as MM/YY, or [expiry] as sent when it does not parse. */
    val shortExpiry: String
        get() = CardValidation.parseExpiry(expiry)
            ?.let { (m, y) -> "${m.toString().padStart(2, '0')}/${(y % 100).toString().padStart(2, '0')}" }
            ?: expiry

    /** False once the expiry month has passed. A card whose expiry does not parse stays usable; the gateway decides. */
    fun isUsable(nowYear: Int, nowMonth: Int): Boolean {
        val (m, y) = CardValidation.parseExpiry(expiry) ?: return true
        return y > nowYear || (y == nowYear && m >= nowMonth)
    }

    override fun toString(): String = "SavedCard($brand •••• $last4, $expiry)"
}

/** The checkout view of an intent, as the edge answers it. */
@Serializable
data class CheckoutSession(
    val intentId: String,
    val state: IntentState,
    val amount: String,
    val currency: String,
    val description: String = "",
    val descriptor: String = "",
    val merchant: Merchant = Merchant(),
    val methods: List<String> = emptyList(),
    val needsEmail: Boolean = false,
    val returnUrl: String = "",
    val cancelUrl: String = "",
    val attempt: Attempt? = null,
    val expiresAt: String = "",
    val canSaveCard: Boolean = false,
    val savedCards: List<SavedCard> = emptyList(),
    val savedCardSecurityCode: SavedCardSecurityCode = SavedCardSecurityCode.NEVER,
    /** The tenant's language for this checkout: `en`, `fr`, `fr-CA`, `zh-Hans`, or null. */
    val locale: String? = null,
    /** What the wallet sheets need. A wallet is here only when the checkout offers it. */
    val wallets: CheckoutWallets = CheckoutWallets(),
) {
    val acceptsCard: Boolean get() = state == IntentState.OPEN && "card" in methods && attempt?.state.let { it == null || it == AttemptState.DECLINED || it == AttemptState.FAILED }

    /** True when [methods] has [wallet] and [wallets] has its configuration. */
    fun offers(wallet: WalletKind): Boolean = wallet.method in methods && when (wallet) {
        WalletKind.ApplePay -> wallets.applePay != null
        WalletKind.GooglePay -> wallets.googlePay != null
    }
}

/** A wallet the checkout can take a payment from. [method] is its name in [CheckoutSession.methods]. */
enum class WalletKind(val method: String) {
    ApplePay("apple_pay"),
    GooglePay("google_pay"),
}

/** What the Apple Pay sheet needs from the session. Networks are in Apple's names, such as `visa` and `masterCard`. */
@Serializable
data class ApplePayConfig(
    val countryCode: String = "",
    val supportedNetworks: List<String> = emptyList(),
    val merchantCapabilities: List<String> = emptyList(),
)

/**
 * What the Google Pay sheet needs from the session. [environment] is
 * `TEST` or `PRODUCTION`. [merchantId] is absent in `TEST`. Networks are
 * in Google's names, such as `VISA` and `MASTERCARD`.
 */
@Serializable
data class GooglePayConfig(
    val environment: String = "",
    val countryCode: String = "",
    val merchantId: String? = null,
    val merchantName: String = "",
    val gatewayId: String = "",
    val gatewayMerchantId: String = "",
    val allowedCardNetworks: List<String> = emptyList(),
)

/** The wallets a session offers. A null wallet is not offered. */
@Serializable
data class CheckoutWallets(
    val applePay: ApplePayConfig? = null,
    val googlePay: GooglePayConfig? = null,
)

/**
 * What [PesaCheckout.payWithCard] resolves with. It is the client's view
 * only: the merchant backend credits on the gateway's event or on
 * `GET /v1/intents/{reference}`, never on this.
 */
data class CheckoutResult(
    val state: IntentState,
    val intentId: String,
    val attempt: Attempt?,
) {
    val succeeded: Boolean get() = state == IntentState.SETTLED || state == IntentState.AUTHORIZED
}

/**
 * The errors the SDK raises. [code] is stable. [message] is safe to show and
 * is in the client's language ([PesaStrings.errorMessage]). [gatewayMessage]
 * is the gateway's English sentence, for support; it may be empty.
 */
class PesaCheckoutException(
    val code: Code,
    message: String,
    cause: Throwable? = null,
    val gatewayMessage: String = "",
    /** The request field the gateway refused, such as `payer.name`. Empty when it named none. */
    val field: String = "",
) : Exception(message, cause) {
    enum class Code {
        INVALID_CARD,
        INVALID_REQUEST,
        NOT_FOUND,
        INTENT_CLOSED,
        ATTEMPT_IN_PROGRESS,
        RATE_LIMITED,
        NETWORK,
        TIMEOUT,
        /** The cardholder closed the 3-D Secure page before it finished. */
        CHALLENGE_CANCELLED,
        SERVER,
        /** The payer closed the wallet sheet. Nothing was charged. */
        WALLET_CANCELLED,
        /** The session does not offer the wallet, or this device cannot pay with it. */
        WALLET_UNAVAILABLE,
    }
}

@Serializable
internal data class CardChargeRequest(
    val clientSecret: String,
    val cardNumber: String,
    val expiryMonth: Int,
    val expiryYear: Int,
    val securityCode: String,
    val holderName: String,
    val email: String? = null,
    val saveCard: Boolean = false,
    val deviceId: String? = null,
)

@Serializable
internal data class SavedCardChargeRequest(
    val clientSecret: String,
    val savedCard: SavedCardReference,
    val email: String? = null,
    val deviceId: String? = null,
)

@Serializable
internal data class WalletChargeRequest(
    val clientSecret: String,
    val wallet: String,
    val token: String,
    val payer: WalletPayer,
    val card: WalletCard? = null,
    val deviceId: String? = null,
) {
    override fun toString(): String = "WalletChargeRequest($wallet)"
}

@Serializable
internal data class WalletPayer(val name: String, val country: String, val email: String? = null)

@Serializable
internal data class WalletCard(val brand: String, val last4: String)

@Serializable
internal data class SavedCardReference(val token: String, val securityCode: String? = null)

@Serializable
internal data class ErrorBody(val error: ErrorDetail = ErrorDetail())

@Serializable
internal data class ErrorDetail(val code: String = "", val message: String = "", val field: String = "")
