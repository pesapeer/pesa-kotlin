package co.pesa.checkout

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json

/**
 * @property checkoutUrl The checkout edge. Only ever Pesa's.
 * @property pins SPKI pins (`sha256/…`) for the edge's certificate chain.
 * Two or more, rotated by SDK release. Empty disables pinning (tests only).
 * @property pollInterval How long between reads while the acquirer works.
 * @property maxPolls How many reads before giving up with [PesaCheckoutException.Code.TIMEOUT].
 * @property challengePolls How many reads while a 3-D Secure challenge is open with the cardholder.
 * @property locale The language of error messages, such as `fr`. Null follows
 * the session's `locale`, then the device. See [PesaStrings.resolve].
 */
data class PesaCheckoutConfig(
    val checkoutUrl: String = "https://checkout.pesa.co",
    val pins: List<String> = emptyList(),
    val pollInterval: Long = 1_500,
    val maxPolls: Int = 60,
    val challengePolls: Int = 200,
    val locale: String? = null,
    /**
     * Sends the install's random device ID with each payment, so that
     * Pesa's fraud checks can count the cards tried from one device. Set
     * false to send none. See "Fraud signals" in README.md.
     */
    val fraudSignals: Boolean = true,
)

/**
 * The Pesa checkout client. The app holds an intent id and a client secret
 * from its own backend, collects the card in its own native fields, and
 * calls [payWithCard]. The card number leaves the device once, to the
 * checkout edge, and the SDK keeps nothing.
 */
class PesaCheckout internal constructor(
    private val config: PesaCheckoutConfig,
    engine: HttpClientEngine,
    deviceId: String? = if (config.fraudSignals) loadDeviceId() else null,
    private val now: () -> Pair<Int, Int> = ::currentYearMonth,
) {
    constructor(config: PesaCheckoutConfig = PesaCheckoutConfig()) :
        this(config, httpClientEngine(config.pins))

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }
    private val http = HttpClient(engine) {
        expectSuccess = false
        install(ContentNegotiation) { json(this@PesaCheckout.json) }
    }
    private val base = config.checkoutUrl.trimEnd('/')
    private val deviceId: String? = deviceId.takeIf { config.fraudSignals }
    private val walletLock = Mutex()

    /** Reads the checkout view of the intent: amount, methods, latest attempt. */
    suspend fun session(intentId: String, clientSecret: String): CheckoutSession {
        val res = transport(strings()) { http.get("$base/c/$intentId/session") { header("X-Client-Secret", clientSecret) } }
        return parse(res)
    }

    /** The URL to open for a 3-D Secure challenge, when one is pending. */
    fun challengeUrl(intentId: String, clientSecret: String): String = "$base/c/$intentId/challenge?t=$clientSecret"

    /**
     * Charges the card and waits for the acquirer's answer.
     *
     * [openChallenge] shows the page the cardholder authenticates on when
     * the issuer asks: `challengePresenter(ChallengeSurface.IN_APP, activity)`
     * for a full-screen web view inside the app, `ChallengeSurface.BROWSER`
     * for the system browser, or your own [ChallengePresenter]. This call
     * keeps polling until the attempt settles, then closes the page. The
     * card is wiped before this function returns, whatever happened.
     */
    suspend fun payWithCard(
        intentId: String,
        clientSecret: String,
        card: CardDetails,
        email: String? = null,
        saveCard: Boolean = false,
        openChallenge: ChallengePresenter,
    ): CheckoutResult {
        try {
            val (y, m) = now()
            val problems = CardValidation.validate(card, y, m, strings())
            if (problems.isNotEmpty()) throw PesaCheckoutException(PesaCheckoutException.Code.INVALID_CARD, problems.first().message)
            val res = transport(strings()) { http.post("$base/c/$intentId/card") {
                contentType(ContentType.Application.Json)
                setBody(
                    CardChargeRequest(
                        clientSecret = clientSecret, cardNumber = card.digits(),
                        expiryMonth = card.expiryMonth, expiryYear = card.expiryYear,
                        securityCode = card.code(), holderName = card.holderName.trim(),
                        email = email?.trim()?.ifEmpty { null }, saveCard = saveCard,
                        deviceId = deviceId,
                    ),
                )
            } }
            val first: CheckoutSession = parse(res)
            return await(intentId, clientSecret, first, openChallenge)
        } finally {
            card.wipe()
        }
    }

    /**
     * Charges one of the session's [CheckoutSession.savedCards] and waits for
     * the acquirer's answer, as [payWithCard] does. Send [securityCode] when
     * [CheckoutSession.savedCardSecurityCode] is required, or when the
     * cardholder typed one. It is wiped before this function returns.
     */
    suspend fun payWithSavedCard(
        intentId: String,
        clientSecret: String,
        token: String,
        securityCode: CharArray? = null,
        email: String? = null,
        openChallenge: ChallengePresenter,
    ): CheckoutResult {
        try {
            val code = securityCode?.concatToString()?.ifEmpty { null }
            val problem = code?.let { CardValidation.securityCode(it, CardBrand.UNKNOWN, strings()) }
            if (problem != null) throw PesaCheckoutException(PesaCheckoutException.Code.INVALID_CARD, problem.message)
            val res = transport(strings()) { http.post("$base/c/$intentId/card") {
                contentType(ContentType.Application.Json)
                setBody(
                    SavedCardChargeRequest(
                        clientSecret = clientSecret,
                        savedCard = SavedCardReference(token = token, securityCode = code),
                        email = email?.trim()?.ifEmpty { null },
                        deviceId = deviceId,
                    ),
                )
            } }
            val first: CheckoutSession = parse(res)
            return await(intentId, clientSecret, first, openChallenge)
        } finally {
            securityCode?.fill('\u0000')
        }
    }

    /**
     * True when [session] offers [wallet] and [sheet] can pay with it on this
     * device. Show the wallet button only then.
     */
    suspend fun canPayWithWallet(session: CheckoutSession, wallet: WalletKind, sheet: WalletSheet): Boolean =
        session.offers(wallet) && sheet.isAvailable(wallet, session)

    /**
     * Pays with Apple Pay or Google Pay and waits for the acquirer's answer,
     * as [payWithCard] does.
     *
     * Reads the session, opens [sheet] for its amount, sends the wallet's
     * token to the checkout once, then follows the attempt. Throws
     * [PesaCheckoutException.Code.WALLET_UNAVAILABLE] when the session does
     * not offer [wallet] (the sheet does not open) or while another wallet
     * payment is running, and [PesaCheckoutException.Code.WALLET_CANCELLED]
     * when the payer closes the sheet (nothing is sent).
     *
     * A wallet card can still need 3-D Secure. [openChallenge] shows that
     * page, as for [payWithCard]; the default shows nothing, and the
     * payment then ends in [PesaCheckoutException.Code.TIMEOUT].
     */
    suspend fun payWithWallet(
        intentId: String,
        clientSecret: String,
        wallet: WalletKind,
        sheet: WalletSheet,
        email: String? = null,
        openChallenge: ChallengePresenter = ChallengeOpener {},
    ): CheckoutResult {
        if (!walletLock.tryLock()) throw walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, locale = config.locale)
        try {
            val session = session(intentId, clientSecret)
            if (!session.offers(wallet)) throw walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session, config.locale)
            val authorization = sheet.authorize(wallet, session)
                ?: throw walletException(PesaCheckoutException.Code.WALLET_CANCELLED, session, config.locale)
            val res = transport(strings(session)) { http.post("$base/c/$intentId/wallet") {
                contentType(ContentType.Application.Json)
                setBody(
                    WalletChargeRequest(
                        clientSecret = clientSecret, wallet = wallet.method, token = authorization.token,
                        payer = WalletPayer(
                            name = walletPayerName(authorization.payerName),
                            country = authorization.payerCountry.trim(),
                            email = email?.trim()?.ifEmpty { null },
                        ),
                        card = WalletCard(authorization.cardBrand.trim(), authorization.cardLast4.trim())
                            .takeIf { it.brand.isNotEmpty() || it.last4.isNotEmpty() },
                        deviceId = deviceId,
                    ),
                )
            } }
            val first: CheckoutSession = parse(res, session)
            return await(intentId, clientSecret, first, openChallenge)
        } finally {
            walletLock.unlock()
        }
    }

    /** Resumes waiting on an intent, e.g. after the app was backgrounded for the challenge. */
    suspend fun await(intentId: String, clientSecret: String, openChallenge: ChallengePresenter = ChallengeOpener {}): CheckoutResult =
        await(intentId, clientSecret, session(intentId, clientSecret), openChallenge)

    private suspend fun await(
        intentId: String,
        clientSecret: String,
        initial: CheckoutSession,
        openChallenge: ChallengePresenter,
    ): CheckoutResult {
        var s = initial
        var challengeOpened = false
        var challengeCancelled = false
        var polls = 0
        try {
            while (true) {
                val a = s.attempt
                when {
                    s.state.isFinal && a?.state != AttemptState.REQUIRES_3DS -> return CheckoutResult(s.state, s.intentId, a)
                    a == null -> return CheckoutResult(s.state, s.intentId, null)
                    a.state.isSettled || a.state == AttemptState.UNKNOWN -> return CheckoutResult(s.state, s.intentId, a)
                    challengeCancelled -> throw PesaCheckoutException(
                        PesaCheckoutException.Code.CHALLENGE_CANCELLED,
                        strings(s).errorMessage(PesaCheckoutException.Code.CHALLENGE_CANCELLED),
                    )
                    a.state == AttemptState.REQUIRES_3DS && !challengeOpened -> {
                        challengeOpened = true
                        openChallenge.open(a.challengeUrl.ifEmpty { challengeUrl(intentId, clientSecret) }) { challengeCancelled = true }
                    }
                }
                val limit = if (challengeOpened) config.challengePolls else config.maxPolls
                if (++polls > limit) {
                    throw PesaCheckoutException(PesaCheckoutException.Code.TIMEOUT, strings(s).errorMessage(PesaCheckoutException.Code.TIMEOUT))
                }
                delay(config.pollInterval)
                s = try {
                    session(intentId, clientSecret)
                } catch (e: PesaCheckoutException) {
                    if (e.code == PesaCheckoutException.Code.NETWORK) s else throw e
                }
            }
        } finally {
            if (challengeOpened) openChallenge.close()
        }
    }

    private suspend inline fun <reified T> parse(res: HttpResponse, session: CheckoutSession? = null): T {
        if (res.status.value in 200..299) return res.body()
        val body = runCatching { json.decodeFromString(ErrorBody.serializer(), res.bodyAsText()) }.getOrNull()?.error
        val code = when (res.status) {
            HttpStatusCode.BadRequest, HttpStatusCode.UnprocessableEntity ->
                if (body?.field in CARD_FIELDS) PesaCheckoutException.Code.INVALID_CARD else PesaCheckoutException.Code.INVALID_REQUEST
            HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden, HttpStatusCode.NotFound -> PesaCheckoutException.Code.NOT_FOUND
            HttpStatusCode.Conflict -> PesaCheckoutException.Code.ATTEMPT_IN_PROGRESS
            HttpStatusCode.Gone -> PesaCheckoutException.Code.INTENT_CLOSED
            HttpStatusCode.TooManyRequests -> PesaCheckoutException.Code.RATE_LIMITED
            else -> PesaCheckoutException.Code.SERVER
        }
        val field = body?.field.orEmpty()
        throw PesaCheckoutException(code, strings(session).errorMessage(code, field), gatewayMessage = body?.message.orEmpty(), field = field)
    }

    /** The client's language: [PesaCheckoutConfig.locale], then [session]'s, then the device. */
    private fun strings(session: CheckoutSession? = null): PesaStrings = PesaStrings.resolve(config.locale, session?.locale)

    fun close() = http.close()

    private companion object {
        val CARD_FIELDS = setOf("cardNumber", "expiryMonth", "expiryYear", "securityCode", "holderName", "savedCard.token", "savedCard.securityCode")
    }
}

internal fun currentYearMonth(): Pair<Int, Int> {
    val d = Clock.System.now().toLocalDateTime(TimeZone.UTC)
    return d.year to d.monthNumber
}

/** Builds the platform engine with certificate pinning on [pins]. */
internal expect fun httpClientEngine(pins: List<String>): HttpClientEngine

/** Wraps transport failures as [PesaCheckoutException.Code.NETWORK]. */
internal suspend inline fun <T> transport(strings: PesaStrings, block: suspend () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: PesaCheckoutException) {
    throw e
} catch (e: Exception) {
    throw PesaCheckoutException(PesaCheckoutException.Code.NETWORK, strings.errorNetwork, e)
}
