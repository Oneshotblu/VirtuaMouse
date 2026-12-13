package com.virtuamouse.android

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.PrivateKey
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PairedPc(
    val pcId: UUID,
    val pcName: String,
    val btAddress: String,
    val pcPublicKey: ByteArray,
    val pairedAt: Long,
    val lastConnected: Long,
    val revoked: Boolean = false,
    /** v1.6 (SpaceView): RFCOMM service UUID this PC publishes (from the QR `svc`); null = the standard one (VirtuaMouse PCs, pairings made before 1.0.17). */
    val serviceUuid: UUID? = null,
    /** SpaceView: loopback port of the USB link (from the QR `usb`); 0 = not known, [Protocol.USB_DEFAULT_PORT]. */
    val usbPort: Int = 0
)

class PhoneIdentity(
    val phoneId: UUID,
    var phoneName: String,
    val privateKey: PrivateKey,
    val publicKey: ByteArray
)

/**
 * Phone identity and paired PCs, encrypted with an AES-256-GCM key that never
 * leaves the Android Keystore. The ciphertext lives in SharedPreferences.
 */
class SecureStore private constructor(context: Context) {

    companion object {
        private const val PREFS = "virtuamouse_secure"
        private const val KEY_STATE = "state"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "virtuamouse_store"
        private const val READ_ATTEMPTS = 3
        private const val RETRY_PAUSE_MS = 150L

        @Volatile
        private var instance: SecureStore? = null

        fun get(context: Context): SecureStore =
            instance ?: synchronized(this) {
                instance ?: SecureStore(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs ->
        // 1.0.19 removed Wi-Fi Direct: the connection type stored for each PC is no longer used.
        val old = prefs.all.keys.filter { it.startsWith("link_mode_") }
        if (old.isNotEmpty()) prefs.edit().apply { old.forEach { remove(it) } }.apply()
    }

    private var identity: PhoneIdentity? = null
    private var pairs: MutableList<PairedPc> = mutableListOf()

    /** True while [identity] is a temporary one because the stored state could not be read (see [ensureLoaded]). */
    private var unreadable = false

    @Synchronized
    fun phoneIdentity(): PhoneIdentity {
        ensureLoaded()
        return identity!!
    }

    @Synchronized
    fun phoneName(): String = phoneIdentity().phoneName

    @Synchronized
    fun setPhoneName(name: String) {
        val clean = name.trim().take(64)
        if (clean.isEmpty()) return
        val current = phoneIdentity()
        identity = PhoneIdentity(current.phoneId, clean, current.privateKey, current.publicKey)
        persist()
    }

    @Synchronized
    fun pairedPcs(): List<PairedPc> {
        ensureLoaded()
        return pairs.sortedByDescending { it.lastConnected }
    }

    @Synchronized
    fun findPc(pcId: UUID): PairedPc? {
        ensureLoaded()
        return pairs.firstOrNull { it.pcId == pcId }
    }

    /**
     * Saves [pc] (a new pairing, or the update after a connection). With [replaceSameKind] (a new pairing from the QR) the other
     * PCs that run the same program ([PcKind]) are forgotten, so the phone keeps one VirtuaMouse PC and one SpaceView PC and a
     * new pairing of one kind never touches the other. Returns the PCs that were replaced.
     */
    @Synchronized
    fun savePairing(pc: PairedPc, replaceSameKind: Boolean = false): List<PairedPc> {
        ensureLoaded()
        val replaced = if (replaceSameKind) pairs.filter { it.pcId != pc.pcId && it.kind == pc.kind } else emptyList()
        pairs.removeAll { it.pcId == pc.pcId || replaced.any { old -> old.pcId == it.pcId } }
        pairs.add(pc)
        // A real new pairing is the one change that may replace an unreadable stored state.
        persist(replaceUnreadable = true)
        return replaced
    }

    @Synchronized
    fun markRevoked(pcId: UUID) {
        ensureLoaded()
        val index = pairs.indexOfFirst { it.pcId == pcId }
        if (index >= 0 && !pairs[index].revoked) {
            pairs[index] = pairs[index].copy(revoked = true)
            persist()
        }
    }

    @Synchronized
    fun removePc(pcId: UUID) {
        ensureLoaded()
        pairs.removeAll { it.pcId == pcId }
        persist()
    }

    /** How the state was found at startup, for the diagnostics log: "ok", "new" (first run) or "UNREADABLE (kept, not overwritten)". */
    @Volatile
    var loadNote: String = "not loaded yet"
        private set

    /**
     * Loads the stored state. A state that is there but cannot be read right now (the Keystore may answer late or with an
     * error just after an update or a boot) is retried a few times and then NEVER overwritten here: the phone works with a
     * temporary identity this time, the stored pairings stay on disk for the next start, and only an explicit change (a new
     * pairing, a new name) replaces them. The old code replaced the identity and every pairing on the first failed read,
     * which forced a new pairing.
     */
    private fun ensureLoaded() {
        if (identity != null) return
        val stored = preferences.getString(KEY_STATE, null)
        if (!stored.isNullOrBlank()) {
            for (attempt in 1..READ_ATTEMPTS) {
                val json = decryptState(stored)
                if (json != null) {
                    try {
                        loadFromJson(JSONObject(json))
                        loadNote = "ok"
                        return
                    } catch (ignored: Exception) {
                        break // the text itself is damaged: reading it again will not help
                    }
                }
                if (attempt < READ_ATTEMPTS) retrySleep(attempt)
            }
            createIdentity()
            pairs = mutableListOf()
            unreadable = true
            loadNote = "UNREADABLE (kept, not overwritten)"
            DiagLog.log("store", "the stored pairings could not be read: working with a temporary identity, the stored data is kept")
            return
        }
        createIdentity()
        pairs = mutableListOf()
        loadNote = "new"
        persist()
    }

    private fun retrySleep(attempt: Int) {
        try {
            Thread.sleep(RETRY_PAUSE_MS * attempt)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun createIdentity() {
        val keyPair = Protocol.generateP256KeyPair()
        val defaultName = Build.MODEL?.trim().orEmpty().ifEmpty { "Android phone" }.take(64)
        identity = PhoneIdentity(
            phoneId = Protocol.newUuid(),
            phoneName = defaultName,
            privateKey = keyPair.private,
            publicKey = Protocol.p256PublicBytes(keyPair.public)
        )
    }

    private fun loadFromJson(root: JSONObject) {
        val id = UUID.fromString(root.getString("phone_id"))
        val name = root.optString("phone_name", "Android phone").ifBlank { "Android phone" }
        val scalar = Protocol.base64UrlDecode(root.getString("phone_priv"))
        val pub = Protocol.base64UrlDecode(root.getString("phone_pub"))
        if (scalar.size != 32 || pub.size != 65) throw IllegalArgumentException("bad identity")
        identity = PhoneIdentity(id, name, Protocol.p256PrivateKey(scalar), pub)

        pairs = mutableListOf()
        val array = root.optJSONArray("pcs") ?: JSONArray()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val pc = PairedPc(
                pcId = UUID.fromString(item.getString("pc_id")),
                pcName = item.getString("pc_name"),
                btAddress = item.getString("bt"),
                pcPublicKey = Protocol.base64UrlDecode(item.getString("pk")),
                pairedAt = item.optLong("paired_at", 0L),
                lastConnected = item.optLong("last_connected", 0L),
                revoked = item.optBoolean("revoked", false),
                serviceUuid = item.optString("svc", "").takeIf { it.isNotBlank() }
                    ?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                usbPort = item.optInt("usb", 0).takeIf { it in 1..65535 } ?: 0
            )
            if (pc.pcPublicKey.size != 65) throw IllegalArgumentException("bad pc key")
            pairs.add(pc)
        }
    }

    private fun persist(replaceUnreadable: Boolean = false) {
        val current = identity ?: return
        if (unreadable && !replaceUnreadable) return // see ensureLoaded: the old state stays on disk
        unreadable = false
        val root = JSONObject()
        root.put("phone_id", current.phoneId.toString())
        root.put("phone_name", current.phoneName)
        root.put("phone_priv", Protocol.base64UrlEncode(Protocol.p256PrivateScalar(current.privateKey)))
        root.put("phone_pub", Protocol.base64UrlEncode(current.publicKey))
        val array = JSONArray()
        for (pc in pairs) {
            val item = JSONObject()
            item.put("pc_id", pc.pcId.toString())
            item.put("pc_name", pc.pcName)
            item.put("bt", pc.btAddress)
            item.put("pk", Protocol.base64UrlEncode(pc.pcPublicKey))
            item.put("paired_at", pc.pairedAt)
            item.put("last_connected", pc.lastConnected)
            item.put("revoked", pc.revoked)
            pc.serviceUuid?.let { item.put("svc", it.toString()) }
            if (pc.usbPort != 0) item.put("usb", pc.usbPort)
            array.put(item)
        }
        root.put("pcs", array)
        preferences.edit().putString(KEY_STATE, encryptState(root.toString())).apply()
    }

    /** The store key. [create] = false (reading): a missing key is an error, never a reason to make a new key that would orphan the stored state. */
    private fun keystoreKey(create: Boolean = true): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        if (!create) throw IllegalStateException("store key not found")
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encryptState(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + sealed, Base64.NO_WRAP)
    }

    private fun decryptState(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return try {
            val raw = Base64.decode(encoded, Base64.NO_WRAP)
            if (raw.size < 13) return null
            val iv = raw.copyOfRange(0, 12)
            val cipherText = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(create = false), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
