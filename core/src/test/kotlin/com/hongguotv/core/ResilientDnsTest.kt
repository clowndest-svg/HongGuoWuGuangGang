package com.hongguotv.core

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ResilientDnsTest {
    private val alwaysFailDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
    }

    @Test
    fun healthySystemDnsBypassesDohAndCache() {
        val dohHits = AtomicInteger()
        val expected = listOf(InetAddress.getByAddress("hongguoduanju.com", byteArrayOf(175.toByte(), 12, 101, 58)))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            dohHits.incrementAndGet()
            throw IOException("DoH should not be called when system DNS succeeds: ${chain.request().url}")
        }.build()
        val dns = ResilientDns(
            systemDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = expected
            },
            dohHttp = http,
        )
        assertEquals(expected, dns.lookup("hongguoduanju.com"))
        assertEquals(0, dohHits.get())
    }

    @Test
    fun systemDnsFailureResolvesViaDohAndReusesTtlCache() {
        var now = 10_000L
        val dohHits = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("application/dns-json", req.header("Accept"))
            dohHits.incrementAndGet()
            val body = """{"Status":0,"Answer":[{"type":1,"TTL":45,"data":"175.12.101.58"}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
            clockMs = { now },
        )
        val first = dns.lookup("hongguoduanju.com")
        assertEquals(listOf("175.12.101.58"), first.map { it.hostAddress })
        assertEquals("hongguoduanju.com", first.first().hostName)
        assertEquals(1, dohHits.get())

        now += 20_000L
        val second = dns.lookup("hongguoduanju.com")
        assertEquals(first, second)
        assertEquals(1, dohHits.get())

        now += 30_000L
        dns.lookup("hongguoduanju.com")
        assertEquals(2, dohHits.get())
    }

    @Test
    fun switchesToSecondaryDohEndpointWhenPrimaryFails() {
        val seenHosts = mutableListOf<String>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seenHosts += req.url.host
            if (req.url.host == "223.5.5.5") throw IOException("simulated timeout")
            val body = """{"Status":0,"Answer":[{"type":1,"TTL":60,"data":"118.253.201.40"}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve", "https://1.12.12.12/resolve"),
        )
        val out = dns.lookup("api5-normal-sinfonlinea.fqnovel.com")
        assertEquals(listOf("118.253.201.40"), out.map { it.hostAddress })
        assertEquals(listOf("223.5.5.5", "1.12.12.12"), seenHosts)
    }

    @Test
    fun rejectsPrivateLoopbackCgnatAndReservedAddressesFromDoh() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"Status":0,"Answer":[
                {"type":1,"TTL":60,"data":"127.0.0.1"},
                {"type":1,"TTL":60,"data":"192.168.1.1"},
                {"type":1,"TTL":60,"data":"10.0.0.1"},
                {"type":1,"TTL":60,"data":"100.64.0.1"},
                {"type":1,"TTL":60,"data":"172.16.5.4"},
                {"type":1,"TTL":60,"data":"169.254.1.2"}
            ]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
        )
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("hongguoduanju.com")
        }
    }

    @Test
    fun localTestAndLiteralHostsNeverTriggerPublicDoh() {
        val dohHits = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor {
            dohHits.incrementAndGet()
            throw IOException("should never leak local names")
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
        )
        for (host in listOf("localhost", "tv.local", "nas.lan", "api.example.test", "192.168.1.8", "::1", "")) {
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        }
        assertEquals(0, dohHits.get())
    }

    @Test
    fun rethrowsUnknownHostWhenAllDohEndpointsFail() {
        val http = OkHttpClient.Builder().addInterceptor {
            throw IOException("offline")
        }.build()
        val dns = ResilientDns(
            systemDns = alwaysFailDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve", "https://1.12.12.12/resolve"),
        )
        val ex = assertThrows(UnknownHostException::class.java) { dns.lookup("hongguoduanju.com") }
        assertEquals("hongguoduanju.com", ex.message)
        assertTrue(ex.suppressed.isNotEmpty())
    }
}
