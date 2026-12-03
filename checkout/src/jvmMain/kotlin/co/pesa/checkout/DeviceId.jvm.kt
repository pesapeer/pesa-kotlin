package co.pesa.checkout

/** A plain JVM has no app storage to keep an ID in. */
internal actual fun loadDeviceId(): String? = null
