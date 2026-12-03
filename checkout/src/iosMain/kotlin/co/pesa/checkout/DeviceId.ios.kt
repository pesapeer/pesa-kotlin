package co.pesa.checkout

import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults

private const val KEY = "co.pesa.checkout.deviceId"

internal actual fun loadDeviceId(): String? {
    val defaults = NSUserDefaults.standardUserDefaults
    defaults.stringForKey(KEY)?.let { return it }
    val id = NSUUID().UUIDString.lowercase()
    defaults.setObject(id, forKey = KEY)
    return id
}
