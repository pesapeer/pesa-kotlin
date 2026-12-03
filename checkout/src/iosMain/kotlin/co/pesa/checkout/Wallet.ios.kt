package co.pesa.checkout

import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSDecimalNumber
import platform.Foundation.base64EncodedStringWithOptions
import platform.PassKit.PKContactFieldName
import platform.PassKit.PKContactFieldPostalAddress
import platform.PassKit.PKMerchantCapability3DS
import platform.PassKit.PKPayment
import platform.PassKit.PKPaymentAuthorizationController
import platform.PassKit.PKPaymentAuthorizationControllerDelegateProtocol
import platform.PassKit.PKPaymentAuthorizationResult
import platform.PassKit.PKPaymentAuthorizationStatus
import platform.PassKit.PKPaymentNetworkMasterCard
import platform.PassKit.PKPaymentNetworkVisa
import platform.PassKit.PKPaymentRequest
import platform.PassKit.PKPaymentSummaryItem
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** [ApplePaySheet] for [applePayMerchantId]. Google Pay is never available here. */
actual fun walletSheet(context: Any?, applePayMerchantId: String?): WalletSheet = ApplePaySheet(applePayMerchantId.orEmpty())

/**
 * The Apple Pay sheet, from PassKit. [merchantId] is the app's Apple Pay
 * merchant ID, such as `merchant.com.example`; the app needs the
 * `com.apple.developer.in-app-payments` entitlement with it.
 *
 * The sheet asks for the billing name and postal address: the gateway
 * needs the payer's name and country. It shows one line, the merchant's
 * name, for the session's amount.
 */
class ApplePaySheet(private val merchantId: String) : WalletSheet {
    override suspend fun isAvailable(wallet: WalletKind, session: CheckoutSession): Boolean {
        val apple = session.wallets.applePay
        if (wallet != WalletKind.ApplePay || apple == null || merchantId.isBlank()) return false
        val networks = networks(apple)
        return networks.isNotEmpty() && PKPaymentAuthorizationController.canMakePaymentsUsingNetworks(networks)
    }

    override suspend fun authorize(wallet: WalletKind, session: CheckoutSession): WalletAuthorization? {
        val apple = session.wallets.applePay
        if (wallet != WalletKind.ApplePay || apple == null || merchantId.isBlank()) {
            throw walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session)
        }
        val request = PKPaymentRequest().apply {
            merchantIdentifier = merchantId
            countryCode = apple.countryCode
            currencyCode = session.currency
            supportedNetworks = networks(apple)
            merchantCapabilities = PKMerchantCapability3DS
            paymentSummaryItems = listOf(
                PKPaymentSummaryItem.summaryItemWithLabel(
                    session.merchant.displayName.ifBlank { session.descriptor }.ifBlank { "Pesa" },
                    NSDecimalNumber(string = session.amount),
                ),
            )
            requiredBillingContactFields = setOf(PKContactFieldName, PKContactFieldPostalAddress)
        }
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val controller = PKPaymentAuthorizationController(paymentRequest = request)
                val delegate = SheetDelegate(fallbackCountry = apple.countryCode) { authorization ->
                    controller.dismissWithCompletion {
                        showing = null
                        if (cont.isActive) cont.resume(authorization)
                    }
                }
                controller.delegate = delegate
                // The controller holds its delegate weakly: keep both until the sheet is gone.
                showing = controller to delegate
                // Cancellation can arrive on any thread; PassKit and [showing] belong to the main one.
                cont.invokeOnCancellation {
                    dispatch_async(dispatch_get_main_queue()) {
                        if (showing?.first === controller) showing = null
                        controller.dismissWithCompletion(null)
                    }
                }
                controller.presentWithCompletion { presented ->
                    if (!presented) {
                        showing = null
                        if (cont.isActive) cont.resumeWith(Result.failure(walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session)))
                    }
                }
            }
        }
    }

    private var showing: Pair<PKPaymentAuthorizationController, SheetDelegate>? = null

    private fun networks(apple: ApplePayConfig): List<String> = apple.supportedNetworks.mapNotNull {
        when (it.lowercase()) {
            "visa" -> PKPaymentNetworkVisa
            "mastercard" -> PKPaymentNetworkMasterCard
            else -> null
        }
    }
}

/** Takes the payment from the sheet once it is authorised, and reports when the sheet is gone. */
private class SheetDelegate(
    private val fallbackCountry: String,
    private val finished: (WalletAuthorization?) -> Unit,
) : NSObject(), PKPaymentAuthorizationControllerDelegateProtocol {
    private var authorization: WalletAuthorization? = null
    private var done = false

    override fun paymentAuthorizationController(
        controller: PKPaymentAuthorizationController,
        didAuthorizePayment: PKPayment,
        handler: (PKPaymentAuthorizationResult?) -> Unit,
    ) {
        authorization = didAuthorizePayment.toAuthorization(fallbackCountry)
        handler(PKPaymentAuthorizationResult(status = PKPaymentAuthorizationStatus.PKPaymentAuthorizationStatusSuccess, errors = null))
    }

    override fun paymentAuthorizationControllerDidFinish(controller: PKPaymentAuthorizationController) {
        if (done) return
        done = true
        finished(authorization)
    }
}

/** [fallbackCountry] is the session's Apple Pay country, for a contact that has none. */
private fun PKPayment.toAuthorization(fallbackCountry: String): WalletAuthorization {
    val contact = billingContact
    // Given name then family name, as the web checkout and the Flutter plugin send it.
    val name = listOfNotNull(contact?.name?.givenName, contact?.name?.familyName).joinToString(" ")
    val method = token.paymentMethod
    val last4 = method.displayName?.let { LAST4.find(it)?.groupValues?.get(1) }.orEmpty()
    return WalletAuthorization(
        token = token.paymentData.base64EncodedStringWithOptions(0u),
        payerName = name,
        payerCountry = contact?.postalAddress?.ISOCountryCode?.takeIf { it.isNotBlank() } ?: fallbackCountry,
        cardBrand = method.network?.lowercase().orEmpty(),
        cardLast4 = last4,
    )
}

private val LAST4 = Regex("""(\d{4})\s*$""")
