package com.authio

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal const val ENVELOPE = """{
  "session_id":"sess_1","access_token":"at_1","refresh_token":"rt_1",
  "expires_at":"2030-01-01T00:00:00.123456789Z",
  "user":{"id":"user_1","project_id":"p","email":"x@y.com","email_verified":true},
  "memberships":[],"session_policy":{"a_field":"this version does not know"}
}"""

/** The return leg of email-link and OAuth sign-in. */
class CallbackTest {

    private val server = MockWebServer()
    private val store = MemoryPendingStore()
    private lateinit var client: Client

    @BeforeTest
    fun setUp() {
        server.start()
        client = newClient()
    }

    @AfterTest
    fun tearDown() = server.shutdown()

    private fun newClient() = Client(
        publishableKey = "pk_test",
        projectId = "proj_test",
        apiUrl = server.url("").toString(),
        pendingStore = store,
    )

    private fun RecordedRequest.json() =
        AuthioJson.parseToJsonElement(body.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }

    /** Ask for a link; returns the one the browser opens after it is tapped. */
    private suspend fun requestLink(): String {
        server.enqueue(MockResponse().setResponseCode(202))
        client.sendMagicLink("x@y.com", redirectUri = "MyApp://Auth/Done?a=1")
        val sent = server.takeRequest().json()
        assertEquals("myapp://auth/Done", sent["redirect_uri"])
        return "myapp://auth/Done?code=c1&client_state_nonce=${sent["client_state_nonce"]}"
    }

    @Test
    fun email_link_signs_in_once_even_after_the_app_was_closed() = runTest {
        val link = requestLink()
        client = newClient()
        server.enqueue(MockResponse().setBody(ENVELOPE))

        assertEquals(true, client.isCallback(link))
        val session = client.consumeCallback(link)
        assertEquals("at_1", session.accessToken)
        assertEquals("user_1", session.userId)

        val sent = server.takeRequest()
        assertEquals("/v1/auth/session-handoff/exchange", sent.path)
        val body = sent.json()
        assertEquals("c1", body["code"])
        assertEquals("myapp://auth/Done", body["redirect_uri"])
        assertFailsWith<AuthioError.InvalidCallbackUrl> { client.consumeCallback(link) }
    }

    @Test
    fun oauth_names_the_project_in_the_url_and_signs_in() = runTest {
        val url = client.startOAuth(OAuthProvider.GOOGLE, "myapp://auth").toHttpUrl()
        assertEquals("/v1/auth/oauth/google/authorize", url.encodedPath)
        assertEquals("proj_test", url.queryParameter("project_id"))
        server.enqueue(MockResponse().setBody(ENVELOPE))
        val nonce = url.queryParameter("client_state_nonce")
        assertEquals("sess_1", client.consumeCallback("myapp://auth?code=c1&client_state_nonce=$nonce").sessionId)
    }

    @Test
    fun refuses_a_link_this_device_never_asked_for() = runTest {
        requestLink()
        for (query in listOf("code=c1&client_state_nonce=other", "code=c1", "")) {
            assertFailsWith<AuthioError.InvalidCallbackUrl> { client.consumeCallback("myapp://auth/Done?$query") }
        }
        val refused = assertFailsWith<AuthioError.Api> {
            client.consumeCallback("myapp://auth?error=access_denied&error_description=said+no")
        }
        assertEquals("oauth.access_denied", refused.code)
        assertEquals("said no", refused.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun the_same_link_can_be_retried_after_a_failure() = runTest {
        val link = requestLink()
        for (status in listOf(429, 503)) {
            server.enqueue(MockResponse().setResponseCode(status))
            assertEquals(status, assertFailsWith<AuthioError.Api> { client.consumeCallback(link) }.status)
        }
        server.enqueue(MockResponse().setBody(ENVELOPE))
        client.consumeCallback(link)
    }

    @Test
    fun an_extra_sign_in_step_is_reported() = runTest {
        val link = requestLink()
        server.enqueue(MockResponse().setBody("""{"decision":"step_up","challenge_id":"sup_1"}"""))
        assertFailsWith<AuthioError.StepUpRequired> { client.consumeCallback(link) }
    }

    @Test
    fun redirect_needs_a_name_after_the_slashes() {
        for (uri in listOf("myapp:///auth", "myapp", "://auth")) {
            assertFailsWith<AuthioError.Config> { client.startOAuth(OAuthProvider.GOOGLE, uri) }
        }
    }
}
