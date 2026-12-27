// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResilientDnsSecurityTest {
    private val alwaysFailDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
    }

    @Test
    fun ipv6SsrfMatrixBlocksTransitionReservedAndInternalPrefixesAndAllowsGlobalUnicast() {
        val blockedIpv6 = listOf(
            "::",
            "::1",
            "::127.0.0.1",
            "::10.0.0.1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::192.168.1.1",
            "64:ff9b:1::1",
            "::ffff:0:127.0.0.1",
            "::ffff:127.0.0.1",
            "::ffff:8.8.8.8",
            "2002:7f00:0001::",
            "2001::1",
            "2001:2::1",
            "2001:2:0:ffff::1",
            "2001:10::1",
            "2001:1f:ffff::1",
            "2001:20::1",
            "2001:2f:ffff::1",
            "2001:db8::1",
            "100::1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "ff02::1",
        )
        for (ip in blockedIpv6) {
            val raw = ResilientDns.parseIpv6Bytes(ip)
            assertNotNull("Expected valid IPv6 literal for $ip", raw)
            assertFalse("isPublicIpv6($ip) must be false", ResilientDns.isPublicIpv6(raw!!))
            if (ip != "::ffff:8.8.8.8") {
                val addr = InetAddress.getByAddress("example.com", raw)
                assertFalse("isPublicRoutableAddress($ip) must be false", ResilientDns.isPublicRoutableAddress(addr))
            }
        }

        val allowedIpv6 = listOf(
            "2400:da00::6666",
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "2001:30::1",
            "2001:2:1::1",
        )
        for (ip in allowedIpv6) {
            val raw = ResilientDns.parseIpv6Bytes(ip)
            assertNotNull("Expected valid IPv6 literal for $ip", raw)
            assertTrue("isPublicIpv6($ip) must be true", ResilientDns.isPublicIpv6(raw!!))
            val addr = InetAddress.getByAddress("example.com", raw)
            assertTrue("isPublicRoutableAddress($ip) must be true", ResilientDns.isPublicRoutableAddress(addr))
        }
    }

    @Test
    fun dohAaaaLookupRejectsSsrfTransitionAddressesAndKeepsValidGlobalUnicast() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = if (req.url.queryParameter("type") == "1") {
                """{"Status":0,"Answer":[]}"""
            } else {
                """{"Status":0,"Answer":[
                    {"type":28,"TTL":60,"data":"::127.0.0.1"},
                    {"type":28,"TTL":60,"data":"64:ff9b::127.0.0.1"},
                    {"type":28,"TTL":60,"data":"64:ff9b:1::1"},
                    {"type":28,"TTL":60,"data":"::ffff:0:127.0.0.1"},
                    {"type":28,"TTL":60,"data":"::ffff:8.8.8.8"},
                    {"type":28,"TTL":60,"data":"2002:7f00:0001::"},
                    {"type":28,"TTL":60,"data":"2001::1"},
                    {"type":28,"TTL":60,"data":"2001:2::1"},
                    {"type":28,"TTL":60,"data":"2001:10::1"},
                    {"type":28,"TTL":60,"data":"2001:20::1"},
                    {"type":28,"TTL":60,"data":"2001:db8::1"},
                    {"type":28,"TTL":60,"data":"100::1"},
                    {"type":28,"TTL":60,"data":"fc00::1"},
                    {"type":28,"TTL":60,"data":"fe80::1"},
                    {"type":28,"TTL":60,"data":"2400:da00::6666"}
                ]}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
        )
        val resolved = dns.lookup("ipv6.hongguoduanju.com")
        assertEquals(1, resolved.size)
        val expected = InetAddress.getByAddress("ipv6.hongguoduanju.com", ResilientDns.parseIpv6Bytes("2400:da00::6666")!!)
        assertEquals(expected, resolved.single())
    }

    @Test
    fun dohAaaaLookupFailsWhenOnlyBlockedIpv6AddressesAreReturned() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = if (req.url.queryParameter("type") == "1") {
                """{"Status":0,"Answer":[]}"""
            } else {
                """{"Status":0,"Answer":[
                    {"type":28,"TTL":60,"data":"::127.0.0.1"},
                    {"type":28,"TTL":60,"data":"64:ff9b::127.0.0.1"},
                    {"type":28,"TTL":60,"data":"64:ff9b:1::1"},
                    {"type":28,"TTL":60,"data":"::ffff:0:127.0.0.1"},
                    {"type":28,"TTL":60,"data":"::ffff:8.8.8.8"},
                    {"type":28,"TTL":60,"data":"2002:7f00:0001::"},
                    {"type":28,"TTL":60,"data":"2001:db8::1"},
                    {"type":28,"TTL":60,"data":"100::1"},
                    {"type":28,"TTL":60,"data":"fc00::1"}
                ]}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
        )
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("ssrf.hongguoduanju.com")
        }
    }

    @Test
    fun cacheEvictionBeyond128EntriesWorksViaIteratorLoop() {
        var now = 1_000L
        val hits = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            hits.incrementAndGet()
            val body = """{"Status":0,"Answer":[{"type":1,"TTL":30,"data":"175.12.101.58"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
            clockMs = { now },
        )
        for (i in 0 until 130) {
            val out = dns.lookup("host$i.example.com")
            assertEquals("175.12.101.58", out.single().hostAddress)
        }
        assertEquals(130, hits.get())

        // Expire all entries and trigger eviction loop on the next cache insert.
        now += 40_000L
        dns.lookup("fresh.example.com")
        assertEquals(131, hits.get())

        // Earlier expired host must miss cache and re-query DoH.
        dns.lookup("host0.example.com")
        assertEquals(132, hits.get())
    }
}
