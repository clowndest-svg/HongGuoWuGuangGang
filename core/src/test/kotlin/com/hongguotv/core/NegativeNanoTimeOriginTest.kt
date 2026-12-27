// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NegativeNanoTimeOriginTest {
    @Test
    fun phoneLoginRetryGateDoesNotFalseLockoutWithNegativeMonotonicClockAndCrossesZero() {
        var now = -50_000L
        val gate = PhoneLogin.RetryGate { now }
        assertEquals(0, gate.remainingSeconds())
        gate.check() // 首次检查绝不能误报错误码 7

        val calls = AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"message":"error","data":{"error_code":7,"retry_time":60}}""".toResponseBody())
                .build()
        }.build()

        val failure = assertThrows(PhoneLogin.Failure::class.java) {
            PhoneLogin(http, gate).send("13800000000")
        }
        assertEquals(7, failure.errorCode)
        assertEquals(60, failure.retrySeconds)
        assertEquals(1, calls.get())

        // 跨越 0 毫秒原点期间仍准确倒计时
        now = -1_000L
        assertEquals(11, gate.remainingSeconds())
        now = 0L
        assertEquals(10, gate.remainingSeconds())
        now = 9_999L
        assertEquals(1, gate.remainingSeconds())
        assertThrows(PhoneLogin.Failure::class.java) { gate.check() }

        // 到达截止时间后自动解锁
        now = 10_000L
        assertEquals(0, gate.remainingSeconds())
        gate.check()
    }

    @Test
    fun playerDeviceSourceDoesNotFalseLockoutWithNegativeNanoTimeAndHandlesZeroCrossing() {
        var nowNanos = -50_000_000_000L
        val regCount = AtomicInteger()
        var failNext = false
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = if (req.url.encodedPath == "/service/2/device_register/") {
                val n = regCount.incrementAndGet()
                if (failNext) "" else """{"device_id":"${7000 + n}","install_id":"${8000 + n}"}"""
            } else {
                "{}"
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()

        val source = PlayerDeviceSource(
            http = http,
            store = { null },
            nowNanos = { nowNanos },
        )

        // 负原点下首次 obtain() 必须立即成功，绝不误触发 30s 冷却。
        val first = source.obtain()
        assertEquals("7001", first.deviceId)
        assertEquals(1, regCount.get())

        // 负原点下首次 refreshEmpty() 也必须成功，随后 30s 内冷却（跨越 0ns），30s 后恢复。
        nowNanos = -10_000_000_000L
        val rotated = source.refreshEmpty(first)
        assertNotNull(rotated)
        assertEquals("7002", rotated!!.deviceId)

        nowNanos = -1L
        assertNull(source.refreshEmpty(rotated))
        nowNanos = 0L
        assertNull(source.refreshEmpty(rotated))
        nowNanos = TimeUnit.SECONDS.toNanos(19)
        assertNull(source.refreshEmpty(rotated))

        nowNanos = TimeUnit.SECONDS.toNanos(20)
        val rotatedAgain = source.refreshEmpty(rotated)
        assertNotNull(rotatedAgain)
        assertEquals("7003", rotatedAgain!!.deviceId)

        // refreshRejected 失败后进入 30s 冷却，同样正确跨越负值与 0 原点。
        nowNanos = -5_000_000_000L
        failNext = true
        assertThrows(IOException::class.java) { source.refreshRejected(rotatedAgain) }
        failNext = false
        nowNanos = 0L
        val blocked = assertThrows(IOException::class.java) { source.obtain() }
        assertTrue(blocked.message.orEmpty().contains("恢复失败"))
        nowNanos = TimeUnit.SECONDS.toNanos(25)
        val recovered = source.obtain()
        assertEquals("7005", recovered.deviceId)
    }
}
