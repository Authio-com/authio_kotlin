package com.authio.android

import android.app.Activity
import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import com.authio.AuthioError
import com.authio.AuthioSession
import com.authio.Client
import com.authio.MembershipWithOrg
import com.authio.OAuthProvider

/**
 * Android-flavored entry point. Wraps a pure-JVM [Client] and adds
 * platform-specific UX:
 *
 *  * Passkey ceremonies via AndroidX Credential Manager (the modern
 *    successor to FIDO2) — the host hands us an [Activity] and we
 *    drive the system UI.
 *  * OAuth via Chrome Custom Tabs — also Activity-bound.
 *  * Encrypted session storage via [AuthioStorage].
 *
 * Email links and OAuth leave the app and come back as a deep link. Pass that
 * link to [consumeCallback], which returns the session.
 *
 * Multi-org-first: [signInWithPasskey] / [consumeCallback] return a
 * session whose `activeOrganization` may be `null` if the user has more
 * than one membership and no `default_organization_id`. Apps should
 * inspect [AuthioSession.memberships] and call [switchOrganization] to
 * pick one before issuing org-scoped requests.
 */
class AuthioAndroid private constructor(
    val core: Client,
    private val passkeys: PasskeyCeremonies = PasskeyCeremonies(core),
) {

    /**
     * Sign in with an existing passkey. Pass an [Activity] because
     * Credential Manager's system UI needs it.
     *
     * If [email] is `null` we run a *discoverable* (a.k.a. usernameless)
     * ceremony — the device shows the user every passkey registered
     * with this RP. Pass an email to scope the prompt.
     *
     * @throws AuthioError.NoCredentialAvailable if the user has no
     *   passkeys registered for this RP.
     * @throws AuthioError.UserCancelled if the user dismisses the prompt.
     * @throws AuthioError.PasskeyCeremonyFailed for any other ceremony
     *   failure (device-bound key error, malformed challenge, etc.).
     */
    suspend fun signInWithPasskey(activity: Activity, email: String? = null): AuthioSession =
        passkeys.login(activity = activity, email = email)

    /**
     * Register a new passkey for [email] and return the resulting
     * session. The user must first prove email ownership — typically
     * via a magic link sent to [email]; auth-core's
     * `/v1/auth/passkey/register/options` endpoint enforces this.
     */
    suspend fun signUpWithPasskey(email: String, activity: Activity): AuthioSession =
        passkeys.register(activity = activity, email = email)

    /**
     * Send a magic link to [destination] (email or phone). Identical to
     * [Client.sendMagicLink]; exposed here for API symmetry.
     */
    suspend fun sendMagicLink(destination: String, redirectUri: String, organizationId: String? = null) {
        core.sendMagicLink(destination = destination, redirectUri = redirectUri, organizationId = organizationId)
    }

    /**
     * Open an OAuth sign-in in a Custom Tab. The person comes back to
     * [redirectUri]; pass that link to [consumeCallback].
     */
    fun startOAuth(
        provider: OAuthProvider,
        redirectUri: String,
        activity: Activity,
        organizationId: String? = null,
    ) {
        val url = core.startOAuth(provider, redirectUri, organizationId)
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(activity, Uri.parse(url))
    }

    /** True when [url] is a link that ends a sign-in, so you can chain other handlers. */
    fun isCallback(url: String): Boolean = core.isCallback(url)

    /**
     * Exchange the deep link that ends an email-link or OAuth sign-in for a
     * session. Call it from `onCreate` and `onNewIntent`: Android may have
     * closed your app while the browser was open.
     */
    suspend fun consumeCallback(url: String): AuthioSession = core.consumeCallback(url)

    /** Best-effort verification (`GET /v1/me`). */
    suspend fun verify(session: AuthioSession): Boolean = core.verify(session)

    suspend fun switchOrganization(session: AuthioSession, to: String): AuthioSession =
        core.switchOrganization(session = session, to = to)

    suspend fun listMyOrganizations(session: AuthioSession): List<MembershipWithOrg> =
        core.listMyOrganizations(session = session)

    suspend fun revokeSession(session: AuthioSession) = core.revokeSession(session)

    /** Construct an [AuthioStorage] backed by EncryptedSharedPreferences. */
    fun storage(context: Context): AuthioStorage = AuthioStorage(context)

    companion object {
        fun create(
            context: Context,
            publishableKey: String,
            projectId: String,
            apiUrl: String = Client.DEFAULT_API_URL,
            passkeyOrigin: String? = null,
        ): AuthioAndroid = AuthioAndroid(
            core = Client(
                publishableKey = publishableKey,
                projectId = projectId,
                apiUrl = apiUrl,
                passkeyOrigin = passkeyOrigin,
                pendingStore = EncryptedPendingStore(context.applicationContext),
            ),
        )
    }
}
