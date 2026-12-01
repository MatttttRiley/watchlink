package com.philbert.watchlink.link

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

data class StoredLink(
    val watchId: String,
    val watchName: String,
    val watchPublicKeyB64: String,
    val linkKeyB64: String,
    val fingerprint: String,
    val bondedAddress: String?,
)

class LinkStore(context: Context) {
    private val prefs: SharedPreferences = open(context.applicationContext)

    fun load(): StoredLink? {
        val watchId = prefs.getString(KEY_WATCH_ID, null) ?: return null
        val linkKey = prefs.getString(KEY_LINK_KEY, null) ?: return null
        return StoredLink(
            watchId = watchId,
            watchName = prefs.getString(KEY_NAME, null) ?: "Watch",
            watchPublicKeyB64 = prefs.getString(KEY_PUBLIC, null) ?: "",
            linkKeyB64 = linkKey,
            fingerprint = prefs.getString(KEY_FP, null) ?: "",
            bondedAddress = prefs.getString(KEY_ADDRESS, null),
        )
    }

    fun save(link: StoredLink) {
        prefs.edit()
            .putString(KEY_WATCH_ID, link.watchId)
            .putString(KEY_NAME, link.watchName)
            .putString(KEY_PUBLIC, link.watchPublicKeyB64)
            .putString(KEY_LINK_KEY, link.linkKeyB64)
            .putString(KEY_FP, link.fingerprint)
            .putString(KEY_ADDRESS, link.bondedAddress)
            .apply()
    }

    fun updateAddress(address: String) {
        val current = load() ?: return
        if (current.bondedAddress == address) return
        save(current.copy(bondedAddress = address))
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val TAG = "WatchLink"
        const val KEY_WATCH_ID = "watch_id"
        const val KEY_NAME = "watch_name"
        const val KEY_PUBLIC = "watch_pk"
        const val KEY_LINK_KEY = "link_key"
        const val KEY_FP = "fingerprint"
        const val KEY_ADDRESS = "address"

        fun open(context: Context): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    "watchlink.link",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Keystore prefs unavailable; using app-private storage", t)
                context.getSharedPreferences("watchlink.link.fallback", Context.MODE_PRIVATE)
            }
        }
    }
}
