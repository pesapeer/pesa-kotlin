package co.pesa.checkout

/**
 * The random ID this install of the app sends with a payment. Pesa's fraud
 * checks count the cards tried from one device with it.
 *
 * The ID is made once and kept in the app's own storage. It names the
 * install: it is not a hardware ID or the advertising ID, and it says
 * nothing about the person. Removing the app removes it.
 *
 * Null where the ID cannot be kept, because an ID that changes at every
 * launch would count as a new device each time.
 */
internal expect fun loadDeviceId(): String?
