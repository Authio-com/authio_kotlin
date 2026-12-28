package com.authio

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.security.SecureRandom
import java.util.Base64

/**
 * A sign-in this device started. Email links and OAuth leave the app and come
 * back as a deep link carrying a one-time `code` and the nonce we sent out. A
 * link is only accepted when we remember starting it, so nobody can sign a
 * person into the wrong account by sending them a link.
 */
@Serializable
internal data class PendingSignIn(
    val nonce: String,
    val redirectUri: String,
    val expiresAt: Long,
)

/**
 * Where pending sign-ins are kept. Android may close the app while the browser
 * or mail app is open, so `:authio-android` backs this with encrypted storage.
 */
interface PendingStore {
    fun read(): String?

    /** `null` clears it. */
    fun write(value: String?)
}

internal class MemoryPendingStore : PendingStore {
    private var value: String? = null
    override fun read(): String? = value
    override fun write(value: String?) {
        this.value = value
    }
}

internal class PendingSignIns(private val store: PendingStore) {
    private val serializer = ListSerializer(PendingSignIn.serializer())

    @Synchronized
    fun start(redirectUri: String): PendingSignIn {
        val pending = PendingSignIn(
            nonce = newNonce(),
            redirectUri = canonicalRedirectUri(redirectUri),
            expiresAt = System.currentTimeMillis() + TTL_MS,
        )
        save((all() + pending).takeLast(MAX))
        return pending
    }

    @Synchronized
    fun find(nonce: String): PendingSignIn? = all().firstOrNull { it.nonce == nonce }

    @Synchronized
    fun finish(pending: PendingSignIn) = save(all().filter { it.nonce != pending.nonce })

    private fun all(): List<PendingSignIn> {
        val raw = store.read() ?: return emptyList()
        return runCatching { AuthioJson.decodeFromString(serializer, raw) }
            .getOrDefault(emptyList())
            .filter { it.expiresAt > System.currentTimeMillis() }
    }

    private fun save(rows: List<PendingSignIn>) =
        store.write(if (rows.isEmpty()) null else AuthioJson.encodeToString(serializer, rows))

    companion object {
        /** Links live 10 minutes on the server, and the code after them 90 seconds. */
        private const val TTL_MS = 15 * 60 * 1000L
        private const val MAX = 5
        private val REDIRECT = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://([^/?#]+)([^?#]*)")

        private fun newNonce(): String {
            val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        /**
         * The form of a redirect URI the server stores: no query or fragment,
         * scheme and host in lower case. A code is only redeemed on an exact match.
         */
        fun canonicalRedirectUri(uri: String): String {
            val (scheme, host, path) = REDIRECT.find(uri.trim())?.destructured
                ?: throw AuthioError.Config(
                    "redirectUri must look like \"myapp://auth\" (a name after the slashes): $uri",
                )
            return "${scheme.lowercase()}://${host.lowercase()}$path"
        }
    }
}
