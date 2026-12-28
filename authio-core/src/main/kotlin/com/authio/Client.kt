package com.authio

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM Authio client — covers every flow that doesn't need an
 * Activity / system UI:
 *
 *  * Email links and OAuth: starting them, and redeeming the deep link they
 *    come back with
 *  * Session verification + refresh + revoke
 *  * Org switching + listing memberships
 *
 * For passkey ceremonies, instantiate [com.authio.android.AuthioAndroid]
 * from the Android module — it wraps this Client and adds the
 * Credential Manager bridge.
 */
class Client internal constructor(
    val publishableKey: String,
    val projectId: String,
    val apiUrl: String,
    private val passkeyOrigin: String?,
    private val transport: HttpTransport,
    pendingStore: PendingStore,
) {

    private val pending = PendingSignIns(pendingStore)

    /**
     * Public constructor. Builds an [OkHttpClient] with sensible
     * defaults: 10 s connect, 30 s read, follow redirects off. Pass your
     * own via [okHttp] if you need cookies / interceptors / TLS pinning.
     *
     * @param projectId the project's `proj_…` id. Every sign-in call is
     *   scoped by it.
     * @param passkeyOrigin the https origin your passkeys belong to, e.g.
     *   `https://example.com`. Apps send no Origin header.
     * @param pendingStore keeps started sign-ins. The default forgets them
     *   when the process ends; `AuthioAndroid` passes a lasting one.
     */
    constructor(
        publishableKey: String,
        projectId: String,
        apiUrl: String = DEFAULT_API_URL,
        passkeyOrigin: String? = null,
        okHttp: OkHttpClient? = null,
        pendingStore: PendingStore? = null,
    ) : this(
        publishableKey = require("publishableKey", publishableKey),
        projectId = require("projectId", projectId),
        apiUrl = sanitizeUrl(apiUrl),
        passkeyOrigin = passkeyOrigin,
        transport = HttpTransport(
            baseUrl = sanitizeUrl(apiUrl),
            publishableKey = publishableKey,
            projectId = projectId,
            ok = okHttp ?: defaultOk(),
        ),
        pendingStore = pendingStore ?: MemoryPendingStore(),
    )

    // -------------------------------------------------------------------
    //  Email link and OAuth
    // -------------------------------------------------------------------

    /**
     * Send a magic link to [destination] (email or phone-with-prefix). After
     * the person taps it they land on [redirectUri], your app's deep link
     * (e.g. `myapp://auth-callback`). Pass that link to [consumeCallback].
     */
    suspend fun sendMagicLink(
        destination: String,
        redirectUri: String,
        organizationId: String? = null,
    ) {
        val started = pending.start(redirectUri)
        val body = buildJsonObject {
            put("destination", destination)
            put("redirect_uri", started.redirectUri)
            put("client_state_nonce", started.nonce)
            if (organizationId != null) put("organization_id", organizationId)
        }
        try {
            transport.postNoResponse("/v1/auth/magic-link/send", body.toString())
        } catch (e: AuthioError) {
            pending.finish(started)
            throw e
        }
    }

    /**
     * Start an OAuth sign-in and return the URL to open in the person's
     * browser. They come back to [redirectUri]; pass that link to
     * [consumeCallback].
     */
    fun startOAuth(
        provider: OAuthProvider,
        redirectUri: String,
        organizationId: String? = null,
    ): String {
        val started = pending.start(redirectUri)
        return "$apiUrl/v1/auth/oauth/${provider.id}/authorize"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("redirect_uri", started.redirectUri)
            // The browser can't send our headers, so the project goes in the URL.
            .addQueryParameter("project_id", projectId)
            .addQueryParameter("client_state_nonce", started.nonce)
            .apply { if (organizationId != null) addQueryParameter("organization_id", organizationId) }
            .build()
            .toString()
    }

    /** True when [url] is a link that ends a sign-in, so you can chain other handlers. */
    fun isCallback(url: String): Boolean =
        parseQueryString(url)?.let {
            ("code" in it && "client_state_nonce" in it) || "error" in it
        } ?: false

    /**
     * Exchange the deep link that ends an email-link or OAuth sign-in for a
     * session. After a failed exchange the same link can be passed again.
     *
     * @throws AuthioError.InvalidCallbackUrl if this device did not start the
     *   sign-in, or it has expired.
     */
    suspend fun consumeCallback(url: String): AuthioSession {
        val params = parseQueryString(url)
            ?: throw AuthioError.InvalidCallbackUrl("the link has no parameters")
        params["error"]?.let {
            throw AuthioError.Api(
                message = params["error_description"] ?: it,
                code = "oauth.$it",
                status = 0,
            )
        }
        val code = params["code"]
        val started = params["client_state_nonce"]?.let(pending::find)
        if (code.isNullOrEmpty() || started == null) {
            throw AuthioError.InvalidCallbackUrl(
                "this sign-in was not started on this device, or it has expired",
            )
        }
        val body = buildJsonObject {
            put("code", code)
            put("redirect_uri", started.redirectUri)
            put("client_state_nonce", started.nonce)
        }
        // Kept until it succeeds: the code survives a failed exchange.
        return postForSession("/v1/auth/session-handoff/exchange", body.toString())
            .also { pending.finish(started) }
    }

    /** A risky sign-in is answered with a challenge instead of a session. */
    private suspend fun postForSession(
        path: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): AuthioSession {
        val json = transport.postRaw(path, body, JsonObject.serializer(), headers = headers)
        if ((json["decision"] as? JsonPrimitive)?.content == "step_up") {
            throw AuthioError.StepUpRequired()
        }
        return try {
            AuthioJson.decodeFromJsonElement(AuthioSession.serializer(), json)
        } catch (t: IllegalArgumentException) {
            throw AuthioError.Decode("the server returned no session: ${t.message}", t)
        }
    }

    // -------------------------------------------------------------------
    //  Session ops
    // -------------------------------------------------------------------

    /**
     * Best-effort verification: hit `/v1/me` with the session's bearer
     * token; success = still valid. A future revision should additionally
     * verify the access-token JWT against the JWKS locally to avoid the
     * round-trip (documented in the README).
     */
    suspend fun verify(session: AuthioSession): Boolean = try {
        transport.get("/v1/me", User.serializer(), bearer = session.accessToken)
        true
    } catch (e: AuthioError.Api) {
        if (e.status == 401 || e.status == 403) false else throw e
    }

    suspend fun me(session: AuthioSession): User =
        transport.get("/v1/me", User.serializer(), bearer = session.accessToken)

    suspend fun listMyOrganizations(session: AuthioSession): List<MembershipWithOrg> =
        transport.get(
            "/v1/me/organizations",
            ListSerializer(MembershipWithOrg.serializer()),
            bearer = session.accessToken,
        )

    /**
     * Switch the active organization on a session. Returns a *new*
     * envelope — store it and discard the previous one.
     */
    suspend fun switchOrganization(session: AuthioSession, to: String): AuthioSession {
        val body = buildJsonObject {
            put("organization_id", to)
        }
        return transport.postRaw(
            path = "/v1/sessions/switch-org",
            rawJsonBody = body.toString(),
            respSerializer = AuthioSession.serializer(),
            bearer = session.accessToken,
        )
    }

    /**
     * Pick an org during the post-auth selection step (when a user has
     * no `default_organization_id` and authenticated discoverably).
     */
    suspend fun selectOrganization(session: AuthioSession, organizationId: String): AuthioSession {
        val body = buildJsonObject {
            put("organization_id", organizationId)
        }
        return transport.postRaw(
            path = "/v1/sessions/select-org",
            rawJsonBody = body.toString(),
            respSerializer = AuthioSession.serializer(),
            bearer = session.accessToken,
        )
    }

    suspend fun revokeSession(session: AuthioSession) {
        val body = buildJsonObject { put("session_id", session.sessionId) }
        transport.postNoResponse(
            path = "/v1/sessions/revoke",
            rawJsonBody = body.toString(),
            bearer = session.accessToken,
        )
    }

    // -------------------------------------------------------------------
    //  Passkey wire helpers — used by the Android module
    // -------------------------------------------------------------------

    private val passkeyHeaders: Map<String, String> =
        passkeyOrigin?.let { mapOf("X-Authio-Origin" to it) } ?: emptyMap()

    /**
     * Fetch the WebAuthn registration options for [email], verbatim, as the
     * JSON string `CreatePublicKeyCredentialRequest(requestJson)` takes.
     */
    suspend fun fetchPasskeyRegistrationOptions(email: String): String =
        fetchPasskeyOptions("/v1/auth/passkey/register/options", email)

    /**
     * Same, for login. Pass `email = null` for a *discoverable* ceremony: the
     * device lists the passkeys it holds for this site.
     */
    suspend fun fetchPasskeyLoginOptions(email: String?): String =
        fetchPasskeyOptions("/v1/auth/passkey/login/options", email)

    private suspend fun fetchPasskeyOptions(path: String, email: String?): String =
        transport.postRaw(
            path = path,
            rawJsonBody = buildJsonObject { if (email != null) put("email", email) }.toString(),
            respSerializer = JsonObject.serializer(),
            headers = passkeyHeaders,
        ).toString()

    /**
     * Hand the `PublicKeyCredential` JSON returned by Credential Manager to
     * auth-core for verification, which answers with a session.
     */
    suspend fun verifyPasskeyRegistration(credentialJson: String, email: String): AuthioSession =
        postForSession(
            "/v1/auth/passkey/register/verify",
            """{"email":${quote(email)},"credential":$credentialJson}""",
            passkeyHeaders,
        )

    suspend fun verifyPasskeyLogin(credentialJson: String): AuthioSession =
        postForSession(
            "/v1/auth/passkey/login/verify",
            """{"credential":$credentialJson}""",
            passkeyHeaders,
        )

    private fun quote(s: String): String =
        AuthioJson.encodeToString(String.serializer(), s)

    companion object {
        const val DEFAULT_API_URL: String = "https://identity.authio.com"

        private fun require(name: String, value: String): String =
            value.ifBlank { throw AuthioError.Config("$name must not be blank") }

        internal fun sanitizeUrl(url: String): String {
            if (url.isBlank()) throw AuthioError.Config("apiUrl must not be blank")
            val trimmed = url.trim().trimEnd('/')
            // Validate parseability eagerly so we fail at construction
            // time, not deep inside the first request.
            runCatching { trimmed.toHttpUrl() }.getOrElse {
                throw AuthioError.Config("apiUrl is not a valid URL: $url")
            }
            return trimmed
        }

        private fun defaultOk(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

        /**
         * Pull the query parameters out of any URL — `https://`, `myapp://`,
         * `intent://`, whatever. Returns `null` if the input isn't a URI
         * at all. Decoded values are URL-decoded.
         */
        internal fun parseQueryString(url: String): Map<String, String>? {
            val raw = runCatching { java.net.URI(url) }.getOrNull()?.rawQuery
                ?: return null
            if (raw.isEmpty()) return emptyMap()
            return buildMap {
                for (pair in raw.split('&')) {
                    if (pair.isEmpty()) continue
                    val idx = pair.indexOf('=')
                    val name = if (idx < 0) pair else pair.substring(0, idx)
                    val value = if (idx < 0) "" else pair.substring(idx + 1)
                    // The Charset overload needs Android 13.
                    put(
                        java.net.URLDecoder.decode(name, "UTF-8"),
                        java.net.URLDecoder.decode(value, "UTF-8"),
                    )
                }
            }
        }
    }
}
