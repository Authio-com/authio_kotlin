package com.authio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClientUrlTest {

    @Test
    fun trims_trailing_slashes_on_api_url() {
        val c = Client(publishableKey = "pk_test_x", projectId = "proj_test", apiUrl = "https://api.authio.com/")
        assertEquals("https://api.authio.com", c.apiUrl)
    }

    @Test
    fun rejects_blank_publishable_key() {
        assertFailsWith<AuthioError.Config> {
            Client(publishableKey = "", projectId = "proj_test", apiUrl = "https://api.authio.com")
        }
    }

    @Test
    fun rejects_blank_project_id() {
        assertFailsWith<AuthioError.Config> { Client(publishableKey = "pk_test_x", projectId = " ") }
    }

    @Test
    fun defaults_to_the_sign_in_host() {
        assertEquals("https://identity.authio.com", Client("pk_test_x", "proj_test").apiUrl)
    }

    @Test
    fun rejects_invalid_api_url() {
        assertFailsWith<AuthioError.Config> {
            Client(publishableKey = "pk_test_x", projectId = "proj_test", apiUrl = "not-a-url")
        }
    }

    @Test
    fun custom_api_url_is_preserved() {
        val c = Client(
            publishableKey = "pk_test_x",
            projectId = "proj_test",
            apiUrl = "https://staging.example.com/v2",
        )
        assertEquals("https://staging.example.com/v2", c.apiUrl)
    }
}
