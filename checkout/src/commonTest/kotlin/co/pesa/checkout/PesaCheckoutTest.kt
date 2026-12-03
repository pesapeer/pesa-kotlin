package co.pesa.checkout

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.content.TextContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PesaCheckoutTest {
    private val intent = "int_01J"
    private val secret = "cs_test_secret"

    private fun session(state: String, attempt: String? = null): String {
        val a = attempt?.let { ""","attempt":{"state":"$it","challengeUrl":"https://checkout.test/c/$intent/challenge?t=$secret","card":{"brand":"visa","last4":"1111"}}""" } ?: ""
        return """{"intentId":"$intent","state":"$state","amount":"25.00","currency":"GBP","methods":["card"],"needsEmail":false,"returnUrl":"https://app.test/return"$a}"""
    }

    private fun client(
        script: MutableList<String>,
        posts: MutableList<HttpRequestData> = mutableListOf(),
        locale: String? = null,
        deviceId: String? = null,
        fraudSignals: Boolean = true,
        postStatus: HttpStatusCode = HttpStatusCode.Accepted,
        status: (HttpRequestData) -> HttpStatusCode = { HttpStatusCode.OK },
    ): PesaCheckout {
        val engine = MockEngine { req ->
            when (req.method) {
                HttpMethod.Post -> {
                    posts += req
                    respond(script.removeAt(0), postStatus, headersOf(HttpHeaders.ContentType, "application/json"))
                }
                else -> {
                    assertEquals(secret, req.headers["X-Client-Secret"])
                    respond(script.removeAt(0), status(req), headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }
        }
        return PesaCheckout(PesaCheckoutConfig(checkoutUrl = "https://checkout.test", pollInterval = 0, maxPolls = 5, challengePolls = 8, locale = locale, fraudSignals = fraudSignals), engine, deviceId) { 2026 to 10 }
    }

    private fun card() = CardDetails("4111 1111 1111 1111", 12, 2028, "000", "A Cardholder")

    @Test
    fun saleWithoutChallenge() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("open", "pending"), session("open", "pending"), session("settled", "captured")), posts)
        val card = card()
        val r = c.payWithCard(intent, secret, card, openChallenge = ChallengeOpener { error("no challenge expected") })
        assertEquals(IntentState.SETTLED, r.state)
        assertTrue(r.succeeded)
        assertEquals("1111", r.attempt?.card?.last4)
        assertEquals("", card.digits(), "card wiped after submit")

        val body = Json.parseToJsonElement((posts.single().body as TextContent).text).jsonObject
        assertEquals("4111111111111111", body["cardNumber"]!!.jsonPrimitive.content)
        assertEquals(secret, body["clientSecret"]!!.jsonPrimitive.content)
        assertEquals("https://checkout.test/c/$intent/card", posts.single().url.toString())
    }

    @Test
    fun deviceIdIsSentWithACardAndASavedCard() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("settled", "captured"), session("settled", "captured")), posts, deviceId = "install-1")
        c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { error("no challenge expected") })
        c.payWithSavedCard(intent, secret, "tok", openChallenge = ChallengeOpener { error("no challenge expected") })
        for (post in posts) {
            val body = Json.parseToJsonElement((post.body as TextContent).text).jsonObject
            assertEquals("install-1", body["deviceId"]!!.jsonPrimitive.content)
        }
        assertEquals(2, posts.size)
    }

    @Test
    fun deviceIdIsNotSentWhenFraudSignalsAreOff() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("settled", "captured")), posts, deviceId = "install-1", fraudSignals = false)
        c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { error("no challenge expected") })
        val body = Json.parseToJsonElement((posts.single().body as TextContent).text).jsonObject
        assertEquals(null, body["deviceId"])
    }

    @Test
    fun challengeIsOpenedOnceThenPollingContinues() = runTest {
        var opened = 0
        val c = client(mutableListOf(
            session("open", "pending"), session("open", "requires_3ds"), session("open", "requires_3ds"),
            session("open", "pending"), session("settled", "captured"),
        ))
        val r = c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { url ->
            opened++
            assertTrue(url.startsWith("https://checkout.test/c/$intent/challenge"))
        })
        assertEquals(1, opened)
        assertEquals(IntentState.SETTLED, r.state)
    }

    private class FakePresenter : ChallengePresenter {
        var opened = 0
        var closed = 0
        var cancel: (() -> Unit)? = null
        override suspend fun open(url: String, onCancelled: () -> Unit) {
            opened++
            cancel = onCancelled
        }
        override fun close() { closed++ }
    }

    @Test
    fun challengeIsClosedOnceTheAttemptSettles() = runTest {
        val presenter = FakePresenter()
        val c = client(mutableListOf(session("open", "requires_3ds"), session("open", "requires_3ds"), session("settled", "captured")))
        val r = c.payWithCard(intent, secret, card(), openChallenge = presenter)
        assertEquals(IntentState.SETTLED, r.state)
        assertEquals(1, presenter.opened)
        assertEquals(1, presenter.closed)
    }

    @Test
    fun challengeTheCardholderDismissesIsCancelled() = runTest {
        val presenter = object : ChallengePresenter {
            var closed = 0
            override suspend fun open(url: String, onCancelled: () -> Unit) = onCancelled()
            override fun close() { closed++ }
        }
        val c = client(mutableListOf(session("open", "requires_3ds"), session("open", "requires_3ds"), session("open", "requires_3ds")))
        val e = assertFailsWith<PesaCheckoutException> { c.payWithCard(intent, secret, card(), openChallenge = presenter) }
        assertEquals(PesaCheckoutException.Code.CHALLENGE_CANCELLED, e.code)
        assertEquals(1, presenter.closed)
    }

    @Test
    fun challengeIsClosedWhenThePollTimesOut() = runTest {
        val presenter = FakePresenter()
        val c = client(mutableListOf(session("open", "requires_3ds")))
        val e = assertFailsWith<PesaCheckoutException> { c.payWithCard(intent, secret, card(), openChallenge = presenter) }
        assertEquals(PesaCheckoutException.Code.TIMEOUT, e.code)
        assertEquals(1, presenter.closed)
    }

    @Test
    fun declineLeavesTheIntentOpen() = runTest {
        val c = client(mutableListOf(session("open", "pending"), session("open", "declined")))
        val r = c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { })
        assertEquals(IntentState.OPEN, r.state)
        assertEquals(AttemptState.DECLINED, r.attempt?.state)
        assertTrue(!r.succeeded)
    }

    @Test
    fun manualCaptureEndsAuthorized() = runTest {
        val c = client(mutableListOf(session("open", "pending"), session("authorized", "authorized")))
        val r = c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { })
        assertEquals(IntentState.AUTHORIZED, r.state)
        assertTrue(r.succeeded)
    }

    @Test
    fun pollingCeiling() = runTest {
        val script = MutableList(20) { session("open", "pending") }
        val c = client(script)
        val e = assertFailsWith<PesaCheckoutException> { c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { }) }
        assertEquals(PesaCheckoutException.Code.TIMEOUT, e.code)
        assertEquals(20 - 1 - 5, script.size, "one post, then maxPolls reads")
    }

    @Test
    fun invalidCardNeverLeavesTheDevice() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(), posts)
        val e = assertFailsWith<PesaCheckoutException> {
            c.payWithCard(intent, secret, CardDetails("4111111111111112", 12, 2028, "000", "A Cardholder"), openChallenge = ChallengeOpener { })
        }
        assertEquals(PesaCheckoutException.Code.INVALID_CARD, e.code)
        assertTrue(posts.isEmpty())
    }

    @Test
    fun errorMapping() = runTest {
        suspend fun codeFor(status: HttpStatusCode, body: String = """{"error":{"code":"x","message":"Nope."}}"""): PesaCheckoutException.Code {
            val c = client(mutableListOf(body)) { status }
            return assertFailsWith<PesaCheckoutException> { c.session(intent, secret) }.code
        }
        assertEquals(PesaCheckoutException.Code.NOT_FOUND, codeFor(HttpStatusCode.NotFound))
        assertEquals(PesaCheckoutException.Code.INTENT_CLOSED, codeFor(HttpStatusCode.Gone))
        assertEquals(PesaCheckoutException.Code.ATTEMPT_IN_PROGRESS, codeFor(HttpStatusCode.Conflict))
        assertEquals(PesaCheckoutException.Code.RATE_LIMITED, codeFor(HttpStatusCode.TooManyRequests))
        assertEquals(PesaCheckoutException.Code.SERVER, codeFor(HttpStatusCode.BadGateway, "upstream down"))
        assertEquals(PesaCheckoutException.Code.INVALID_REQUEST, codeFor(HttpStatusCode.BadRequest))
        assertEquals(PesaCheckoutException.Code.INVALID_CARD, codeFor(HttpStatusCode.BadRequest, """{"error":{"code":"invalid_request","message":"Bad card.","field":"cardNumber"}}"""))
    }

    @Test
    fun errorsAreInTheClientLanguage() = runTest {
        val refused = client(mutableListOf("""{"error":{"code":"invalid_request","message":"Bad card.","field":"cardNumber"}}"""), locale = "fr-BE") { HttpStatusCode.BadRequest }
        val e = assertFailsWith<PesaCheckoutException> { refused.session(intent, secret) }
        assertEquals(PesaCheckoutException.Code.INVALID_CARD, e.code)
        assertEquals(PesaStrings.fr.numberInvalid, e.message)
        assertEquals("Bad card.", e.gatewayMessage)

        val local = client(mutableListOf(), locale = "zh")
        val invalid = assertFailsWith<PesaCheckoutException> {
            local.payWithCard(intent, secret, CardDetails("", 12, 2028, "000", "A Cardholder"), openChallenge = ChallengeOpener { })
        }
        assertEquals("请输入卡号。", invalid.message)
    }

    @Test
    fun sessionReadsTheLocale() = runTest {
        val c = client(mutableListOf(session("open").dropLast(1) + ""","locale":"fr-CA"}"""))
        assertEquals("fr-CA", c.session(intent, secret).locale)
        assertNull(Json { ignoreUnknownKeys = true }.decodeFromString(CheckoutSession.serializer(), session("open")).locale)
    }

    @Test
    fun sessionReadsTheLatestAttempt() = runTest {
        val c = client(mutableListOf(session("open", "requires_3ds")))
        val s = c.session(intent, secret)
        assertEquals(AttemptState.REQUIRES_3DS, s.attempt?.state)
        assertTrue(!s.acceptsCard)
        val fresh = Json { ignoreUnknownKeys = true }.decodeFromString(CheckoutSession.serializer(), session("open"))
        assertTrue(fresh.acceptsCard)
    }

    private fun bodyOf(req: HttpRequestData) = Json.parseToJsonElement((req.body as TextContent).text).jsonObject

    @Test
    fun sessionDecodesSavedCards() = runTest {
        val json = """{"intentId":"$intent","state":"open","amount":"25.00","currency":"GBP","methods":["card"],"canSaveCard":true,""" +
            """"savedCards":[{"token":"tok_secret_1","brand":"visa","last4":"4242","expiry":"12/2028","holderName":"A Payer"}],"savedCardSecurityCode":"required"}"""
        val s = client(mutableListOf(json)).session(intent, secret)
        assertTrue(s.canSaveCard)
        assertEquals(SavedCardSecurityCode.REQUIRED, s.savedCardSecurityCode)
        val card = s.savedCards.single()
        assertEquals("tok_secret_1", card.token)
        assertEquals(CardBrand.VISA, card.cardBrand)
        assertEquals("4242", card.last4)
        assertEquals("12/2028", card.expiry)
        assertEquals("A Payer", card.holderName)
        assertFalse("tok_secret_1" in s.toString(), "token stays out of toString")
    }

    @Test
    fun sessionWithoutSavedCardsUsesDefaults() = runTest {
        val s = client(mutableListOf(session("open"))).session(intent, secret)
        assertFalse(s.canSaveCard)
        assertTrue(s.savedCards.isEmpty())
        assertEquals(SavedCardSecurityCode.NEVER, s.savedCardSecurityCode)
    }

    @Test
    fun unknownSavedCardSecurityCodeReadsAsNever() = runTest {
        val json = """{"intentId":"$intent","state":"open","amount":"25.00","currency":"GBP","savedCards":[{"token":"t","brand":"diners","last4":"0004","expiry":"01/2030","holderName":"A Payer"}],"savedCardSecurityCode":"sometimes"}"""
        val s = client(mutableListOf(json)).session(intent, secret)
        assertEquals(SavedCardSecurityCode.NEVER, s.savedCardSecurityCode)
        assertEquals(CardBrand.UNKNOWN, s.savedCards.single().cardBrand)
    }

    @Test
    fun savedCardBrandIsReadTolerantly() = runTest {
        val json = """{"intentId":"$intent","state":"open","amount":"25.00","currency":"GBP","savedCardSecurityCode":"optional",""" +
            """"savedCards":[{"token":"a","brand":"MC"},{"token":"b","brand":"American_Express"},{"token":"c","brand":"China UnionPay"}]}"""
        val s = client(mutableListOf(json)).session(intent, secret)
        assertEquals(SavedCardSecurityCode.OPTIONAL, s.savedCardSecurityCode)
        assertEquals(listOf(CardBrand.MASTERCARD, CardBrand.AMEX, CardBrand.UNIONPAY), s.savedCards.map { it.cardBrand })
    }

    @Test
    fun saveCardIsSentOnlyWhenAsked() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("settled", "captured"), session("settled", "captured")), posts)
        c.payWithCard(intent, secret, card(), saveCard = true, openChallenge = ChallengeOpener { })
        c.payWithCard(intent, secret, card(), openChallenge = ChallengeOpener { })
        assertEquals("true", bodyOf(posts[0])["saveCard"]!!.jsonPrimitive.content)
        assertNull(bodyOf(posts[1])["saveCard"])
    }

    @Test
    fun savedCardPostsTokenAndSecurityCode() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("open", "pending"), session("settled", "captured")), posts)
        val code = "123".toCharArray()
        val r = c.payWithSavedCard(intent, secret, "tok_secret_1", code, email = " a@b.co ", openChallenge = ChallengeOpener { error("no challenge expected") })
        assertEquals(IntentState.SETTLED, r.state)
        assertEquals("\u0000\u0000\u0000", code.concatToString(), "security code wiped after submit")

        val body = bodyOf(posts.single())
        assertEquals("https://checkout.test/c/$intent/card", posts.single().url.toString())
        assertEquals(setOf("clientSecret", "savedCard", "email"), body.keys)
        assertEquals("a@b.co", body["email"]!!.jsonPrimitive.content)
        val saved = body["savedCard"]!!.jsonObject
        assertEquals("tok_secret_1", saved["token"]!!.jsonPrimitive.content)
        assertEquals("123", saved["securityCode"]!!.jsonPrimitive.content)
        assertFalse("tok_secret_1" in posts.single().url.toString())
    }

    @Test
    fun savedCardWithoutSecurityCodeOmitsIt() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(session("settled", "captured")), posts)
        c.payWithSavedCard(intent, secret, "tok_secret_1", openChallenge = ChallengeOpener { })
        val body = bodyOf(posts.single())
        assertEquals(setOf("clientSecret", "savedCard"), body.keys)
        assertEquals(setOf("token"), body["savedCard"]!!.jsonObject.keys)
    }

    @Test
    fun savedCardFollowsTheChallenge() = runTest {
        var opened = 0
        val c = client(mutableListOf(session("open", "requires_3ds"), session("open", "requires_3ds"), session("settled", "captured")))
        val r = c.payWithSavedCard(intent, secret, "tok_secret_1", openChallenge = ChallengeOpener { opened++ })
        assertEquals(1, opened)
        assertEquals(IntentState.SETTLED, r.state)
    }

    @Test
    fun invalidSavedCardSecurityCodeNeverLeavesTheDevice() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(), posts)
        val e = assertFailsWith<PesaCheckoutException> { c.payWithSavedCard(intent, secret, "tok_secret_1", "12".toCharArray(), openChallenge = ChallengeOpener { }) }
        assertEquals(PesaCheckoutException.Code.INVALID_CARD, e.code)
        assertTrue(posts.isEmpty())
    }

    @Test
    fun refusedSavedCardIsAnInvalidCard() = runTest {
        val c = client(mutableListOf("""{"error":{"code":"invalid_request","message":"Choose another card.","field":"savedCard.token"}}""")) { HttpStatusCode.BadRequest }
        assertEquals(PesaCheckoutException.Code.INVALID_CARD, assertFailsWith<PesaCheckoutException> { c.session(intent, secret) }.code)
    }

    // Wallets

    private val walletToken = "eyJzaWduYXR1cmUiOiJzZWNyZXQifQ=="

    private fun walletSession(
        methods: String = """"card","apple_pay","google_pay"""",
        merchantId: String? = null,
        googlePay: Boolean = true,
    ): String {
        val mid = merchantId?.let { ""","merchantId":"$it"""" } ?: ""
        val google = if (googlePay) {
            ""","googlePay":{"environment":"TEST","countryCode":"GB"$mid,"merchantName":"Shop Ltd","gatewayId":"pesa","gatewayMerchantId":"ten_1","allowedCardNetworks":["VISA","MASTERCARD"]}"""
        } else ""
        return """{"intentId":"$intent","state":"open","amount":"25.00","currency":"GBP","methods":[$methods],"merchant":{"displayName":"Shop"},""" +
            """"wallets":{"applePay":{"countryCode":"GB","supportedNetworks":["visa","masterCard"],"merchantCapabilities":["supports3DS"]}$google}}"""
    }

    private fun authorization(name: String = "A Payer") =
        WalletAuthorization(token = walletToken, payerName = name, payerCountry = "GB", cardBrand = "visa", cardLast4 = "1111")

    private class FakeSheet(private val result: WalletAuthorization?, private val available: Boolean = true) : WalletSheet {
        var authorized = 0
        var entered: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun isAvailable(wallet: WalletKind, session: CheckoutSession) = available
        override suspend fun authorize(wallet: WalletKind, session: CheckoutSession): WalletAuthorization? {
            authorized++
            entered?.complete(Unit)
            gate?.await()
            return result
        }
    }

    private val lenient = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun decode(json: String) = lenient.decodeFromString(CheckoutSession.serializer(), json)

    @Test
    fun sessionDecodesWallets() = runTest {
        val s = client(mutableListOf(walletSession(merchantId = "BCR2DN4T"))).session(intent, secret)
        val apple = s.wallets.applePay!!
        assertEquals("GB", apple.countryCode)
        assertEquals(listOf("visa", "masterCard"), apple.supportedNetworks)
        assertEquals(listOf("supports3DS"), apple.merchantCapabilities)
        val google = s.wallets.googlePay!!
        assertEquals("TEST", google.environment)
        assertEquals("GB", google.countryCode)
        assertEquals("BCR2DN4T", google.merchantId)
        assertEquals("Shop Ltd", google.merchantName)
        assertEquals("pesa", google.gatewayId)
        assertEquals("ten_1", google.gatewayMerchantId)
        assertEquals(listOf("VISA", "MASTERCARD"), google.allowedCardNetworks)
        assertTrue(s.offers(WalletKind.ApplePay))
        assertTrue(s.offers(WalletKind.GooglePay))
        assertEquals("apple_pay", WalletKind.ApplePay.method)
        assertEquals("google_pay", WalletKind.GooglePay.method)
    }

    @Test
    fun offersNeedsTheMethodAndItsConfig() {
        assertFalse(decode(walletSession(methods = """"card","google_pay"""")).offers(WalletKind.ApplePay), "method missing")
        assertFalse(decode(walletSession(googlePay = false)).offers(WalletKind.GooglePay), "config missing")
        val plain = decode(session("open"))
        assertNull(plain.wallets.applePay)
        assertNull(plain.wallets.googlePay)
        assertFalse(plain.offers(WalletKind.ApplePay))
        assertFalse(plain.offers(WalletKind.GooglePay))
    }

    @Test
    fun googlePayRequestJsonCarriesTheGatewayAmountAndNetworks() {
        val req = Json.parseToJsonElement(googlePayRequestJson(decode(walletSession(merchantId = "BCR2DN4T")))).jsonObject
        assertEquals("2", req["apiVersion"]!!.jsonPrimitive.content)
        assertEquals("0", req["apiVersionMinor"]!!.jsonPrimitive.content)
        val method = req["allowedPaymentMethods"]!!.jsonArray.single().jsonObject
        assertEquals("CARD", method["type"]!!.jsonPrimitive.content)
        val params = method["parameters"]!!.jsonObject
        assertEquals(listOf("PAN_ONLY", "CRYPTOGRAM_3DS"), params["allowedAuthMethods"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("VISA", "MASTERCARD"), params["allowedCardNetworks"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("true", params["billingAddressRequired"]!!.jsonPrimitive.content)
        assertEquals("MIN", params["billingAddressParameters"]!!.jsonObject["format"]!!.jsonPrimitive.content)
        val tokenization = method["tokenizationSpecification"]!!.jsonObject
        assertEquals("PAYMENT_GATEWAY", tokenization["type"]!!.jsonPrimitive.content)
        assertEquals("pesa", tokenization["parameters"]!!.jsonObject["gateway"]!!.jsonPrimitive.content)
        assertEquals("ten_1", tokenization["parameters"]!!.jsonObject["gatewayMerchantId"]!!.jsonPrimitive.content)
        val merchant = req["merchantInfo"]!!.jsonObject
        assertEquals("Shop Ltd", merchant["merchantName"]!!.jsonPrimitive.content)
        assertEquals("BCR2DN4T", merchant["merchantId"]!!.jsonPrimitive.content)
        val tx = req["transactionInfo"]!!.jsonObject
        assertEquals("FINAL", tx["totalPriceStatus"]!!.jsonPrimitive.content)
        assertEquals("25.00", tx["totalPrice"]!!.jsonPrimitive.content)
        assertEquals("GBP", tx["currencyCode"]!!.jsonPrimitive.content)
        assertEquals("GB", tx["countryCode"]!!.jsonPrimitive.content)

        val test = Json.parseToJsonElement(googlePayRequestJson(decode(walletSession()))).jsonObject
        assertNull(test["merchantInfo"]!!.jsonObject["merchantId"], "no merchantId in TEST")
    }

    @Test
    fun googlePayPaymentDataBecomesAnAuthorization() {
        val paymentData = """{"apiVersion":2,"apiVersionMinor":0,"paymentMethodData":{"type":"CARD","description":"Visa •••• 1111",""" +
            """"info":{"cardNetwork":"VISA","cardDetails":"1111","billingAddress":{"name":"A  Payer","countryCode":"GB","postalCode":"SW1A 1AA"}},""" +
            """"tokenizationData":{"type":"PAYMENT_GATEWAY","token":"{\"signature\":\"secret\"}"}}}"""
        val a = googlePayAuthorization(paymentData)
        assertEquals(walletToken, a.token, "base64 of the UTF-8 token string")
        assertEquals("A  Payer", a.payerName)
        assertEquals("GB", a.payerCountry)
        assertEquals("visa", a.cardBrand)
        assertEquals("1111", a.cardLast4)
        assertFalse(walletToken in a.toString(), "token stays out of toString")
    }

    @Test
    fun payWithWalletPostsTheTokenPayerAndCardThenFollows() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val sheet = FakeSheet(authorization())
        val c = client(mutableListOf(walletSession(), session("open", "pending"), session("settled", "captured")), posts, deviceId = "install-1")
        val r = c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet, email = " a@b.co ")
        assertEquals(IntentState.SETTLED, r.state)
        assertEquals(1, sheet.authorized)

        val post = posts.single()
        assertEquals("https://checkout.test/c/$intent/wallet", post.url.toString())
        val body = bodyOf(post)
        assertEquals(setOf("clientSecret", "wallet", "token", "payer", "card", "deviceId"), body.keys)
        assertEquals(secret, body["clientSecret"]!!.jsonPrimitive.content)
        assertEquals("google_pay", body["wallet"]!!.jsonPrimitive.content)
        assertEquals(walletToken, body["token"]!!.jsonPrimitive.content)
        assertEquals("install-1", body["deviceId"]!!.jsonPrimitive.content)
        val payer = body["payer"]!!.jsonObject
        assertEquals("A Payer", payer["name"]!!.jsonPrimitive.content)
        assertEquals("GB", payer["country"]!!.jsonPrimitive.content)
        assertEquals("a@b.co", payer["email"]!!.jsonPrimitive.content)
        val card = body["card"]!!.jsonObject
        assertEquals("visa", card["brand"]!!.jsonPrimitive.content)
        assertEquals("1111", card["last4"]!!.jsonPrimitive.content)
    }

    @Test
    fun payWithWalletLeavesOutWhatItDoesNotHave() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val sheet = FakeSheet(authorization().copy(cardBrand = "", cardLast4 = ""))
        val c = client(mutableListOf(walletSession(), session("settled", "captured")), posts, fraudSignals = false)
        c.payWithWallet(intent, secret, WalletKind.ApplePay, sheet)
        val body = bodyOf(posts.single())
        assertEquals(setOf("clientSecret", "wallet", "token", "payer"), body.keys)
        assertEquals("apple_pay", body["wallet"]!!.jsonPrimitive.content)
        assertEquals(setOf("name", "country"), body["payer"]!!.jsonObject.keys)
    }

    @Test
    fun payWithWalletIsUnavailableWhenTheSessionDoesNotOfferIt() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val sheet = FakeSheet(authorization())
        val c = client(mutableListOf(walletSession(methods = """"card","google_pay"""")), posts)
        val e = assertFailsWith<PesaCheckoutException> { c.payWithWallet(intent, secret, WalletKind.ApplePay, sheet) }
        assertEquals(PesaCheckoutException.Code.WALLET_UNAVAILABLE, e.code)
        assertEquals(PesaStrings.en.errorWalletUnavailable, e.message)
        assertEquals(0, sheet.authorized, "sheet never opened")
        assertTrue(posts.isEmpty())
    }

    @Test
    fun payWithWalletIsCancelledWhenThePayerClosesTheSheet() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val sheet = FakeSheet(null)
        val c = client(mutableListOf(walletSession()), posts)
        val e = assertFailsWith<PesaCheckoutException> { c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet) }
        assertEquals(PesaCheckoutException.Code.WALLET_CANCELLED, e.code)
        assertEquals(PesaStrings.en.errorWalletCancelled, e.message)
        assertEquals(1, sheet.authorized)
        assertTrue(posts.isEmpty(), "nothing posted")
    }

    @Test
    fun payerNameIsCollapsedAndCutTo26() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val sheet = FakeSheet(authorization(name = "  Dr  Alexandria \n Montgomery-Featherstonehaugh "))
        val c = client(mutableListOf(walletSession(), session("settled", "captured")), posts)
        c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet)
        val name = bodyOf(posts.single())["payer"]!!.jsonObject["name"]!!.jsonPrimitive.content
        assertEquals("Dr Alexandria Montgomery-F", name)
        assertEquals(26, name.length)
    }

    @Test
    fun payerNameCutKeepsASurrogatePairWhole() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        // Units 26 and 27 are one emoji: a cut by UTF-16 unit would leave half of it.
        val sheet = FakeSheet(authorization(name = "Abcdefghijklmnopqrstuvwxy\uD83D\uDE00 Zed"))
        val c = client(mutableListOf(walletSession(), session("settled", "captured")), posts)
        c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet)
        val name = bodyOf(posts.single())["payer"]!!.jsonObject["name"]!!.jsonPrimitive.content
        assertEquals("Abcdefghijklmnopqrstuvwxy\uD83D\uDE00", name)
        name.forEachIndexed { i, ch ->
            if (ch.isHighSurrogate()) assertTrue(i + 1 < name.length && name[i + 1].isLowSurrogate(), "lone high surrogate at $i")
            if (ch.isLowSurrogate()) assertTrue(i > 0 && name[i - 1].isHighSurrogate(), "lone low surrogate at $i")
        }
    }

    @Test
    fun aShortNameSurfacesTheGatewayPayerNameError() = runTest {
        val sheet = FakeSheet(authorization(name = "Al"))
        val refused = """{"error":{"code":"invalid_request","message":"The payer's name is 3 to 26 characters.","field":"payer.name"}}"""
        val c = client(mutableListOf(walletSession(), refused), postStatus = HttpStatusCode.BadRequest)
        val e = assertFailsWith<PesaCheckoutException> { c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet) }
        assertEquals(PesaCheckoutException.Code.INVALID_REQUEST, e.code)
        assertEquals("payer.name", e.field)
        assertEquals("The payer's name is 3 to 26 characters.", e.gatewayMessage)
        assertEquals(PesaStrings.en.errorWalletPayerName, e.message)
        assertFalse(walletToken in e.toString() || walletToken in e.gatewayMessage, "token stays out of the exception")
    }

    @Test
    fun secondPayWithWalletWhileOneRunsOpensNoSecondSheet() = runTest {
        val sheet = FakeSheet(authorization()).apply {
            entered = kotlinx.coroutines.CompletableDeferred()
            gate = kotlinx.coroutines.CompletableDeferred()
        }
        val c = client(mutableListOf(walletSession(), session("settled", "captured")))
        val first = async { c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet) }
        sheet.entered!!.await()
        val e = assertFailsWith<PesaCheckoutException> { c.payWithWallet(intent, secret, WalletKind.GooglePay, sheet) }
        assertEquals(PesaCheckoutException.Code.WALLET_UNAVAILABLE, e.code)
        sheet.gate!!.complete(Unit)
        assertEquals(IntentState.SETTLED, first.await().state)
        assertEquals(1, sheet.authorized)
    }

    @Test
    fun canPayWithWalletNeedsTheOfferAndTheSheet() = runTest {
        val c = client(mutableListOf())
        val s = decode(walletSession(methods = """"card","google_pay""""))
        assertTrue(c.canPayWithWallet(s, WalletKind.GooglePay, FakeSheet(null, available = true)))
        assertFalse(c.canPayWithWallet(s, WalletKind.GooglePay, FakeSheet(null, available = false)))
        assertFalse(c.canPayWithWallet(s, WalletKind.ApplePay, FakeSheet(null, available = true)))
    }

    @Test
    fun aCancelledWalletPaymentReleasesTheLock() = runTest {
        val posts = mutableListOf<HttpRequestData>()
        val c = client(mutableListOf(walletSession(), walletSession(), session("settled", "captured")), posts)
        val cancelled = assertFailsWith<PesaCheckoutException> { c.payWithWallet(intent, secret, WalletKind.GooglePay, FakeSheet(null)) }
        assertEquals(PesaCheckoutException.Code.WALLET_CANCELLED, cancelled.code)
        val r = c.payWithWallet(intent, secret, WalletKind.GooglePay, FakeSheet(authorization()))
        assertEquals(IntentState.SETTLED, r.state)
        assertEquals(1, posts.size)
    }
}
