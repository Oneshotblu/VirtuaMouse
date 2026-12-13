package com.virtuamouse.android

import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Robolectric has no "AndroidKeyStore" provider, but SecureStore keeps its AES key there. This installs an
 * in-memory stand-in (AES keys only) so MainActivity / ConnectionManager code paths can run on the JVM.
 * The provider is re-installed before every test because each Robolectric sandbox has its own classes.
 */
object FakeAndroidKeyStore {

    private val keys = HashMap<String, SecretKey>()

    fun install() {
        synchronized(keys) { keys.clear() }
        Security.removeProvider("AndroidKeyStore")
        Security.addProvider(FakeProvider())
    }

    private class FakeProvider : Provider("AndroidKeyStore", 1.0, "In-memory AndroidKeyStore for tests") {
        init {
            put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name)
            put("KeyGenerator.AES", FakeKeyGeneratorSpi::class.java.name)
        }
    }

    class FakeKeyGeneratorSpi : KeyGeneratorSpi() {
        private var alias: String = "default"

        override fun engineInit(random: SecureRandom?) = Unit

        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            // KeyGenParameterSpec.getKeystoreAlias(), read by reflection (the class lives in the sandbox loader).
            alias = params?.javaClass?.getMethod("getKeystoreAlias")?.invoke(params) as? String ?: "default"
        }

        override fun engineInit(keysize: Int, random: SecureRandom?) = Unit

        override fun engineGenerateKey(): SecretKey {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            val key = SecretKeySpec(bytes, "AES")
            synchronized(keys) { keys[alias] = key }
            return key
        }
    }

    class FakeKeyStoreSpi : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? =
            synchronized(keys) { keys[alias] }

        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCreationDate(alias: String?): Date? = null

        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) {
            if (alias != null && key is SecretKey) synchronized(keys) { keys[alias] = key }
        }

        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineDeleteEntry(alias: String?) {
            synchronized(keys) { keys.remove(alias) }
        }

        override fun engineAliases(): Enumeration<String> =
            Collections.enumeration(synchronized(keys) { keys.keys.toList() })

        override fun engineContainsAlias(alias: String?): Boolean = synchronized(keys) { keys.containsKey(alias) }
        override fun engineSize(): Int = synchronized(keys) { keys.size }
        override fun engineIsKeyEntry(alias: String?): Boolean = engineContainsAlias(alias)
        override fun engineIsCertificateEntry(alias: String?): Boolean = false
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    /** Sanity check used by the tests: the fake behaves like a KeyStore. */
    fun isInstalled(): Boolean = try {
        KeyStore.getInstance("AndroidKeyStore").load(null)
        true
    } catch (e: Exception) {
        false
    }
}
