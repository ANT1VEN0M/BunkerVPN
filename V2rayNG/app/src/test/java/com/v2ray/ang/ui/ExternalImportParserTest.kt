package com.v2ray.ang.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExternalImportParserTest {

    private fun send(text: String?, type: String? = "text/plain") =
        ExternalImportParser.parse(
            ExternalImportInput(
                action = "android.intent.action.SEND",
                type = type,
                text = text,
                data = null
            )
        )

    private fun view(data: String?) =
        ExternalImportParser.parse(
            ExternalImportInput(
                action = "android.intent.action.VIEW",
                type = null,
                text = null,
                data = data
            )
        )

    private fun assertValid(expected: String, result: ExternalImportResult) {
        assertEquals(ExternalImportResult.Valid(expected), result)
    }

    private fun assertInvalid(result: ExternalImportResult) {
        assertEquals(ExternalImportResult.Invalid, result)
    }

    @Test
    fun sendAcceptsPlainSubscriptionUrlAndPreservesPlus() {
        assertValid(
            "https://example.com/sub?token=abc&plus=a+b",
            send(" https://example.com/sub?token=abc&plus=a+b ")
        )
    }

    @Test
    fun sendAcceptsPercentEncodedConfigUrl() {
        assertValid(
            "https://example.com/sub?token=abc",
            send("https%3A%2F%2Fexample.com%2Fsub%3Ftoken%3Dabc")
        )
        assertValid("vmess://BASE64-PAYLOAD", send("vmess%3A%2F%2FBASE64-PAYLOAD"))
        assertValid("vless://uuid@host:443?security=reality", send("vless://uuid@host:443?security=reality"))
    }

    @Test
    fun sendRejectsWrongMimeEmptyOversizedAndMalformedInput() {
        assertInvalid(send("https://example.com/sub", type = "text/html"))
        assertInvalid(send("https://example.com/sub", type = null))
        assertInvalid(send(""))
        assertInvalid(send("   "))
        assertInvalid(send("https://example.com/%ZZ"))
        assertInvalid(send("https://example.com/%"))
        assertInvalid(send("https://example.com/%C3%28"))
        assertInvalid(send("https://example.com/" + "a".repeat(ExternalImportParser.MAX_INPUT_LENGTH)))
        assertInvalid(send("https://example.com/sub%0Atoken"))
    }

    @Test
    fun sendRejectsDangerousSchemesAndNonUrlPayloads() {
        listOf(
            "file:///etc/passwd",
            "content://com.example.provider/secret",
            "javascript:alert(1)",
            "intent://example.com#Intent;scheme=https;end",
            "https:example.com/no-slashes",
            "example.com/no-scheme",
            "data:text/plain,hello"
        ).forEach { payload ->
            assertInvalid(send(payload))
        }
    }

    @Test
    fun viewAcceptsInstallConfigAndInstallSubWithFragment() {
        assertValid(
            "https://example.com/sub?token=abc#fragment",
            view("v2rayng://install-config?url=https%3A%2F%2Fexample.com%2Fsub%3Ftoken%3Dabc#fragment")
        )
        assertValid(
            "https://example.com/sub?a=1+2",
            view("v2rayng://install-sub?url=https%3A%2F%2Fexample.com%2Fsub%3Fa%3D1%2B2")
        )
        assertValid(
            "vmess://PAYLOAD#existing",
            view("v2rayng://install-config?url=vmess%3A%2F%2FPAYLOAD%23existing#ignored")
        )
    }

    @Test
    fun viewRejectsUntrustedOuterUriAndBadParameters() {
        listOf(
            null,
            "",
            "https://example.com/?url=https%3A%2F%2Fexample.com%2Fsub",
            "v2rayng://other?url=https%3A%2F%2Fexample.com%2Fsub",
            "v2rayng://user@install-config?url=https%3A%2F%2Fexample.com%2Fsub",
            "v2rayng://install-config?url=",
            "v2rayng://install-config?other=https%3A%2F%2Fexample.com%2Fsub",
            "v2rayng://install-config?url=https%3A%2F%2Fexample.com%2F%ZZ",
            "v2rayng://install-config?url=file%3A%2F%2F%2Fetc%2Fpasswd",
            "v2rayng://install-config?url=https%3A%2F%2Fexample.com%2Fsub#%ZZ"
        ).forEach { uri ->
            assertInvalid(view(uri))
        }
    }

    @Test
    fun strictDecoderPreservesPlusAndRejectsInvalidUtf8AndOversize() {
        assertEquals("a+b c", StrictPercentDecoder.decode("a+b%20c"))
        assertEquals("Привет", StrictPercentDecoder.decode("%D0%9F%D1%80%D0%B8%D0%B2%D0%B5%D1%82"))
        assertEquals(null, StrictPercentDecoder.decode("%ZZ"))
        assertEquals(null, StrictPercentDecoder.decode("%E2%28%A1"))
        assertEquals(null, StrictPercentDecoder.decode("%"))
        assertEquals(null, StrictPercentDecoder.decode("a".repeat(ExternalImportParser.MAX_INPUT_LENGTH + 1)))
        assertEquals(null, StrictPercentDecoder.decode("%41".repeat(ExternalImportParser.MAX_DECODED_BYTES)))
        assertEquals(null, StrictPercentDecoder.decode("я".repeat(ExternalImportParser.MAX_DECODED_BYTES / 2 + 1)))
    }

    @Test
    fun parserRejectsUnsupportedAction() {
        val result = ExternalImportParser.parse(
            ExternalImportInput("android.intent.action.OTHER", "text/plain", "https://example.com", null)
        )
        assertInvalid(result)
        assertTrue(result is ExternalImportResult.Invalid)
    }
}
