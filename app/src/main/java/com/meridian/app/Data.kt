package com.meridian.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.meridian.core.*
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** commit() is deliberate: the "order already sent" markers must be on disk before the order goes out. */
class PrefStore(context: Context, name: String) : Store {
    private val p = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    override fun get(key: String): String? = p.getString(key, null)
    override fun put(key: String, value: String?) { p.edit().putString(key, value).commit() }
}

/** API secrets encrypted with a key that never leaves the Android Keystore. */
object Vault {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("meridian", null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("meridian", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun save(store: Store, name: String, value: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        store.put(name, Base64.encodeToString(c.iv + c.doFinal(value.toByteArray()), Base64.NO_WRAP))
    }
    fun load(store: Store, name: String): String {
        val raw = store.get(name) ?: return ""
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12)) }
        return String(c.doFinal(bytes, 12, bytes.size - 12))
    }
}

class Settings(private val context: Context) {
    val store = PrefStore(context, "settings")
    var live: Boolean
        get() = store.get("live") == "true"
        set(v) = store.put("live", "$v")
    var running: Boolean
        get() = store.get("running") == "true"
        set(v) = store.put("running", "$v")
    val symbols get() = (store.get("symbols") ?: "BTCUSDT,ETHUSDT").split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
    val risk get() = Risk(riskPerTrade = (store.get("risk")?.toDouble() ?: 0.5) / 100, maxLeverage = store.get("lev")?.toDouble() ?: 2.0)
    private val mode get() = if (live) "live" else "test"
    fun state() = PrefStore(context, "state_$mode")

    fun params(symbol: String): Params = store.get("params.$symbol")?.split(",")?.let {
        Params(entryLen = it[0].toInt(), stopAtr = it[1].toDouble(), trailAtr = it[2].toDouble()) } ?: Params()

    /** Live trading needs a passing walk-forward from the last 7 days on every symbol, at the same risk settings. */
    fun passKey() = "${risk.riskPerTrade}/${risk.maxLeverage}"
    fun passed(symbol: String): Boolean {
        val (at, settings) = store.get("passed.$symbol")?.split("|") ?: return false
        return settings == passKey() && System.currentTimeMillis() - at.toLong() < 7 * 86_400_000L
    }

    fun client() = Binance(Vault.load(store, "key_$mode"), Vault.load(store, "secret_$mode"), testnet = !live)
    fun saveKeys(key: String, secret: String) { Vault.save(store, "key_$mode", key); Vault.save(store, "secret_$mode", secret) }
    fun engine(log: (String) -> Unit) = Engine(client(), state(), Config(symbols, params = symbols.associateWith { params(it) }, risk = risk), log)

    @Synchronized
    fun log(line: String) {
        val t = SimpleDateFormat("dd MMM HH:mm:ss", Locale.US).format(Date())
        store.put("log", (listOf("$t  $line") + (store.get("log") ?: "").lines()).take(150).joinToString("\n"))
    }
}
