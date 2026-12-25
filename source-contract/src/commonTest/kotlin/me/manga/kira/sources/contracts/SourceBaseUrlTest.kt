package me.manga.kira.source.contracts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceBaseUrlTest {
    @Test
    fun acceptsHttpOriginsWithPathsAndPorts() {
        assertEquals("example.com", sourceBaseUrlHost("https://Example.COM:8443/api/v1"))
        assertTrue(isValidSourceBaseUrl("http://127.0.0.1:8080/source"))
        assertEquals("::1", sourceBaseUrlHost("https://[::1]:8443/api"))
        assertEquals("2001:db8::1", sourceBaseUrlHost("https://[2001:DB8::1]/api"))
        assertEquals("::ffff:192.0.2.1", sourceBaseUrlHost("http://[::ffff:192.0.2.1]:8080"))
    }

    @Test
    fun rejectsNonNetworkAndCredentialBearingValues() {
        assertNull(sourceBaseUrlHost("about:about"))
        assertNull(sourceBaseUrlHost("javascript:alert(1)"))
        assertNull(sourceBaseUrlHost("https://user:password@example.com"))
        assertFalse(isValidSourceBaseUrl(""))
    }

    @Test
    fun rejectsMalformedPortsIpv6ControlsBackslashesAndEncodedAuthorities() {
        val invalid = listOf(
            "https://example.com:+443",
            "https://example.com:-1",
            "https://example.com:0",
            "https://example.com:65536",
            "https://example.com:",
            "https://example.com:４４３",
            "https://[::1]80",
            "https://[::1]:+80",
            "https://[::1]:0",
            "https://[not-ipv6]",
            "https://[1::2::3]",
            "https://[1:2:3:4:5:6:7]",
            "https://[fe80::1%25en0]",
            "https://[::1",
            "https://example.com]",
            "https://%65xample.com",
            "https://example%2ecom",
            "https://example.com\\@evil.com",
            "https://example.com/a\\b",
            " https://example.com",
            "https://example.com ",
            "https://example.com\n",
            "https://example.com\r\n",
            "https://example.com/\u0000",
            "https://example.com/\u001F",
            "https://example.com/\u007F",
            "https://example.com/\u0085",
            "https://example.com/\u009F",
            "https://example.com/\"quote\"",
            "https://example.com/<tag>",
            "https://example.com/a^b",
            "https://example.com/a`b",
            "https://example.com/{id}",
            "https://example.com/a|b",
            "https://example.com/%",
            "https://example.com/%2",
            "https://example.com/%GG",
            "https://example.com/a#b#c",
            "https://.",
            "https://..",
            "https://.example.com",
            "https://example..com",
            "https://example.com.",
            "https://${"a".repeat(64)}.test",
            "https://${List(4) { "a".repeat(63) }.joinToString(".")}",
            "https://127.1",
            "https://2130706433",
            "https://0177.0.0.1",
            "https://127.00.0.1",
            "https://0x7f000001",
            "https://0x7f.0.0.1",
            "https://127.0.0.0x1",
            "https://256.0.0.1",
            "https://example.123",
        )
        for (url in invalid) {
            assertNull(sourceBaseUrlHost(url), "Expected null for $url")
            assertFalse(isValidSourceBaseUrl(url), "Expected invalid for $url")
        }
    }

    @Test
    fun baseUrlValidationRejectsQueryAndFragmentWhileHostExtractionStillParsesThem() {
        assertEquals("example.com", sourceBaseUrlHost("https://example.com/api?v=1"))
        assertEquals("example.com", sourceBaseUrlHost("https://example.com/api#section"))
        assertFalse(isValidSourceBaseUrl("https://example.com/api?v=1"))
        assertFalse(isValidSourceBaseUrl("https://example.com/api#section"))
        assertTrue(isValidSourceBaseUrl("https://example.com/api/a%20b"))
    }
}
