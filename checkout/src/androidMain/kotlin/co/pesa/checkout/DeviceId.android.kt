package co.pesa.checkout

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import java.util.UUID

private const val PREFERENCES = "co.pesa.checkout"
private const val KEY = "device_id"

internal actual fun loadDeviceId(): String? {
    val context = PesaCheckoutInitProvider.applicationContext ?: return null
    val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    preferences.getString(KEY, null)?.let { return it }
    val id = UUID.randomUUID().toString()
    return if (preferences.edit().putString(KEY, id).commit()) id else null
}

/**
 * Holds the application context for [loadDeviceId]. `PesaCheckout` is made
 * without a `Context`, so the SDK takes it here, when the process starts.
 * An app that removes this provider from its merged manifest sends no
 * device ID. The provider serves no data.
 */
class PesaCheckoutInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        applicationContext = context?.applicationContext
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    internal companion object {
        @Volatile
        var applicationContext: Context? = null
    }
}
