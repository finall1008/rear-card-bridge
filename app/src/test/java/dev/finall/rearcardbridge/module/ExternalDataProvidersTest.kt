package dev.finall.rearcardbridge.module

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalDataProvidersTest {
    @Test
    fun `validates method names`() {
        assertEquals("get_snapshot", ExternalDataProviders.validateMethod(" get_snapshot "))
        assertEquals("v1.sync-all", ExternalDataProviders.validateMethod("v1.sync-all"))
        assertThrows(IllegalArgumentException::class.java) {
            ExternalDataProviders.validateMethod("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExternalDataProviders.validateMethod("bad method")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExternalDataProviders.validateMethod("a".repeat(65))
        }
    }

    @Test
    fun `parses success responses and empty payload`() {
        assertEquals(
            JSONObject.NULL,
            ExternalDataProviders.parseResponseFields(true, null, null, null),
        )
        val obj = ExternalDataProviders.parseResponseFields(
            ok = true,
            errorCode = null,
            errorMessage = null,
            payload = """{"schemaVersion":1,"items":[1,2]}""",
        ) as JSONObject
        assertEquals(1, obj.getInt("schemaVersion"))
        assertEquals(2, obj.getJSONArray("items").length())
    }

    @Test
    fun `maps error code and rejects invalid or oversized payloads`() {
        val denied = assertThrows(ExternalDataProviders.ProviderCallException::class.java) {
            ExternalDataProviders.parseResponseFields(false, "PERMISSION_REQUIRED", "请先开启开关", null)
        }
        assertEquals("PERMISSION_REQUIRED", denied.code)
        assertEquals("请先开启开关", denied.message)

        val invalid = assertThrows(ExternalDataProviders.ProviderCallException::class.java) {
            ExternalDataProviders.parseResponseFields(true, null, null, "{not-json")
        }
        assertEquals("INVALID_RESPONSE", invalid.code)

        assertThrows(IllegalArgumentException::class.java) {
            ExternalDataProviders.parsePayloadText("a".repeat(ExternalDataProviders.MAX_RESPONSE_CHARS + 1))
        }
    }

    @Test
    fun `encodes payload types consistently`() {
        assertEquals("\"hello\"", ExternalDataProviders.encodePayload("hello"))
        assertTrue(ExternalDataProviders.encodePayload(JSONArray().put(1)).contains("1"))
    }
}
