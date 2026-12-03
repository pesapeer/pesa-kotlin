package co.pesa.checkout

/** The JVM has no wallet: the sheet is never available. Apple Pay needs iOS, Google Pay needs Android. */
actual fun walletSheet(context: Any?, applePayMerchantId: String?): WalletSheet = NoWalletSheet

private object NoWalletSheet : WalletSheet {
    override suspend fun isAvailable(wallet: WalletKind, session: CheckoutSession): Boolean = false

    override suspend fun authorize(wallet: WalletKind, session: CheckoutSession): WalletAuthorization? =
        throw walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session)
}
