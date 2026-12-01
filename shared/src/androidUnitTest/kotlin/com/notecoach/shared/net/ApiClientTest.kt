package com.notecoach.shared.net

import org.junit.Assert.assertEquals
import org.junit.Test

class NormalizeBaseUrlTest {

    @Test
    fun keeps_explicit_schemes() {
        assertEquals("https://api.example.com", normalizeBaseUrl("https://api.example.com"))
        assertEquals("http://192.168.1.113:8788", normalizeBaseUrl("http://192.168.1.113:8788/"))
    }

    @Test
    fun bare_lan_host_gets_http() {
        assertEquals("http://192.168.1.113:8788", normalizeBaseUrl("192.168.1.113:8788"))
        assertEquals("http://localhost:8788", normalizeBaseUrl("localhost:8788"))
        assertEquals("http://10.0.0.5:8788", normalizeBaseUrl("10.0.0.5:8788"))
        assertEquals("http://172.20.1.2:8788", normalizeBaseUrl("172.20.1.2:8788"))
    }

    @Test
    fun bare_public_host_gets_https() {
        assertEquals("https://api.example.com", normalizeBaseUrl("api.example.com"))
        assertEquals("https://api.example.com", normalizeBaseUrl("  api.example.com/  "))
    }

    @Test
    fun blank_stays_blank_and_is_not_configured() {
        assertEquals("", normalizeBaseUrl("   "))
        assertEquals(false, ApiClient("", "k").isConfigured)
        assertEquals(true, ApiClient("192.168.1.113:8788", "k").isConfigured)
    }
}
