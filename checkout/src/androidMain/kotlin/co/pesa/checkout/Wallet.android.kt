package co.pesa.checkout

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.tasks.Task
import com.google.android.gms.wallet.IsReadyToPayRequest
import com.google.android.gms.wallet.PaymentData
import com.google.android.gms.wallet.PaymentDataRequest
import com.google.android.gms.wallet.PaymentsClient
import com.google.android.gms.wallet.Wallet
import com.google.android.gms.wallet.WalletConstants
import com.google.android.gms.wallet.contract.ApiTaskResult
import com.google.android.gms.wallet.contract.TaskResultContracts
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/** [GooglePaySheet] on [context], which must be the `ComponentActivity`. Apple Pay is never available here. */
actual fun walletSheet(context: Any?, applePayMerchantId: String?): WalletSheet =
    GooglePaySheet(requireNotNull(context as? ComponentActivity) { "walletSheet needs the ComponentActivity on Android" })

/**
 * The Google Pay sheet, from Google Play services. Uses the `TEST`
 * environment when the session's Google Pay environment is `TEST`, else
 * `PRODUCTION`. The sheet's answer comes back through an Activity Result
 * launcher registered on [activity] for the one payment.
 *
 * The answer is tied to that activity instance. If it is destroyed while
 * the sheet is up (rotation without `configChanges`, process death, the
 * activity finishing), the answer is lost: [authorize] throws
 * [PesaCheckoutException.Code.WALLET_UNAVAILABLE] and the payer pays again.
 *
 * The app's manifest gets `com.google.android.gms.wallet.api.enabled` from
 * this library.
 */
class GooglePaySheet(activity: ComponentActivity) : WalletSheet {
    private val host = WeakReference(activity)

    override suspend fun isAvailable(wallet: WalletKind, session: CheckoutSession): Boolean {
        if (wallet != WalletKind.GooglePay || session.wallets.googlePay == null) return false
        val activity = host.get() ?: return false
        return try {
            client(activity, session).isReadyToPay(IsReadyToPayRequest.fromJson(googlePayIsReadyToPayJson(session))).await() == true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    override suspend fun authorize(wallet: WalletKind, session: CheckoutSession): WalletAuthorization? {
        val unavailable = { walletException(PesaCheckoutException.Code.WALLET_UNAVAILABLE, session) }
        if (wallet != WalletKind.GooglePay) throw unavailable()
        val activity = host.get() ?: throw unavailable()
        val request = PaymentDataRequest.fromJson(googlePayRequestJson(session))
        val client = client(activity, session)
        return suspendCancellableCoroutine { cont ->
            activity.runOnUiThread {
                if (!cont.isActive) return@runOnUiThread
                if (activity.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                    cont.resumeWithException(unavailable())
                    return@runOnUiThread
                }
                // Everything below runs on the main thread, so `done` needs no lock.
                var done = false
                var launcher: ActivityResultLauncher<Task<PaymentData>>? = null
                var observer: LifecycleEventObserver? = null
                fun end(answer: () -> Unit) {
                    if (done) return
                    done = true
                    launcher?.unregister()
                    observer?.let { activity.lifecycle.removeObserver(it) }
                    answer()
                }
                launcher = activity.activityResultRegistry.register(
                    "co.pesa.checkout.googlepay.${keys.incrementAndGet()}",
                    TaskResultContracts.GetPaymentDataResult(),
                ) { result: ApiTaskResult<PaymentData> ->
                    end {
                        when (result.status.statusCode) {
                            CommonStatusCodes.SUCCESS -> {
                                val authorization = runCatching { result.result?.toJson()?.let { googlePayAuthorization(it) } }.getOrNull()
                                if (authorization == null) cont.resumeWithException(unavailable()) else cont.resume(authorization)
                            }
                            CommonStatusCodes.CANCELED -> cont.resume(null)
                            else -> cont.resumeWithException(unavailable())
                        }
                    }
                }
                // The launcher belongs to this activity instance: once it is destroyed
                // (rotation, process death, finish) the answer can never arrive.
                observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_DESTROY) end { cont.resumeWithException(unavailable()) }
                }.also { activity.lifecycle.addObserver(it) }
                cont.invokeOnCancellation { activity.runOnUiThread { end {} } }
                try {
                    launcher.launch(client.loadPaymentData(request))
                } catch (e: Exception) {
                    end { cont.resumeWithException(unavailable()) }
                }
            }
        }
    }

    private fun client(activity: Activity, session: CheckoutSession): PaymentsClient {
        val environment = if (session.wallets.googlePay?.environment == "TEST") WalletConstants.ENVIRONMENT_TEST else WalletConstants.ENVIRONMENT_PRODUCTION
        return Wallet.getPaymentsClient(activity, Wallet.WalletOptions.Builder().setEnvironment(environment).build())
    }

    private companion object {
        val keys = AtomicInteger()
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        val error = task.exception
        when {
            error != null -> cont.resumeWithException(error)
            task.isCanceled -> cont.cancel()
            else -> cont.resume(task.result)
        }
    }
}
