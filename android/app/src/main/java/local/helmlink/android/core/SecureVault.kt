package local.helmlink.android.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}

/**
 * Android Keystore-backed encrypted local vault (AES256-SIV keys + AES256-GCM values).
 * Holds auth tokens, device token, Ed25519 private seed, local host policy, and pinned peer keys.
 */
class SecureVault(context: Context) : KeyValueStore {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "helmlink_secure_vault",
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }
}
