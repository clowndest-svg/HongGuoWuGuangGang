// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConcurrencyAndCryptoEdgeTest {
    @Test
    fun latestWriteQueueInvokesFailedOutsideLockResetsRetriesAndUsesDaemonThread() {
        val uiLock = Any()
        val uiLocked = CountDownLatch(1)
        val failedEntered = CountDownLatch(1)
        val failedDone = CountDownLatch(1)
        val writeThreadDaemon = AtomicBoolean(false)
        val failAttempts = AtomicInteger()
        var queueRef: LatestWriteQueue<String, Int>? = null

        val queue = LatestWriteQueue<String, Int>(
            name = "test-deadlock-free",
            delayMillis = 10,
            write = {
                writeThreadDaemon.set(Thread.currentThread().isDaemon)
                failAttempts.incrementAndGet() > 4
            },
            failed = {
                failedEntered.countDown()
                // 若 failed() 仍在 synchronized(queue) 内调用，此处获取 uiLock 将与主线程 submit() 形成 AB-BA 死锁。
                synchronized(uiLock) {
                    failedDone.countDown()
                }
            },
        )
        queueRef = queue

        val caller = Thread {
            synchronized(uiLock) {
                queueRef.submit(mapOf("k" to 1))
                queueRef.flush()
                uiLocked.countDown()
                assertTrue("failed() should run without deadlock", failedEntered.await(2, TimeUnit.SECONDS))
                // 持有 uiLock 期间重入 queue.submit()：若 failed() 持有 queue 锁则必死锁！
                queueRef.submit(mapOf("k" to 2))
            }
        }
        caller.start()
        assertTrue(uiLocked.await(2, TimeUnit.SECONDS))
        caller.join(3_000)
        assertFalse("Caller deadlocked with failed() callback", caller.isAlive)
        assertTrue(failedDone.await(2, TimeUnit.SECONDS))
        assertTrue("Worker thread must be daemon", writeThreadDaemon.get())

        queue.close()
        assertTrue(queue.awaitClosed(3, TimeUnit.SECONDS))
    }

    @Test
    fun rankBrowserStateSupportsConcurrentRefreshAndReadsWithoutCme() {
        val state = RankBrowserState()
        val pool = Executors.newFixedThreadPool(4)
        val stop = AtomicBoolean(false)
        try {
            val writers = listOf(RankBoard.ALL, RankBoard.REAL, RankBoard.COMIC, RankBoard.AI).map { board ->
                pool.submit {
                    repeat(200) { idx ->
                        if (state.beginRefresh(board)) {
                            val snap = RankSnapshot(board, listOf(Series("$idx", "剧$idx")), ComicRanking(emptyMap(), 1, ""))
                            state.endRefresh(board, snap)
                        }
                    }
                }
            }
            val reader = pool.submit {
                while (!stop.get()) {
                    for (board in RankBoard.entries) {
                        state.isRefreshing(board)
                        state.isFresh(board)
                        state.snapshots[board]?.items?.size
                        state.snapshot(board)?.board
                    }
                }
            }
            writers.forEach { it.get(5, TimeUnit.SECONDS) }
            stop.set(true)
            reader.get(5, TimeUnit.SECONDS)
        } finally {
            stop.set(true)
            pool.shutdownNow()
        }
    }

    @Test
    fun playbackDeviceSessionExistingNeverBlocksDuringSlowRegistration() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = PlaybackDeviceSession {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            DeviceRegister.Registered("333", "444")
        }
        val pool = Executors.newSingleThreadExecutor()
        try {
            val regFuture = pool.submit(Callable { session.profile(OkHttpClient()) })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            // 注册阻塞在网络 I/O 上，existing() 必须无锁立即返回 null
            val start = System.nanoTime()
            assertNull(session.existing())
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue("existing() must be lock-free, took ${elapsedMs}ms", elapsedMs < 200L)
            release.countDown()
            assertNotNull(regFuture.get(5, TimeUnit.SECONDS))
            assertNotNull(session.existing())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun remoteVideoReadBeforePrepareThrowsIllegalStateException() {
        val video = RemoteVideo(OkHttpClient(), StreamInfo("https://example.test/v.mp4", null, "720P"))
        assertThrows(IllegalStateException::class.java) { video.read(0L, 16) }
        video.close()
    }

    @Test
    fun requestScopeCancelsOffLockOnDaemonThreadAndForkPropagatesDeadlineAndCancellation() {
        val cancelThread = AtomicReference<Thread>()
        val cancelCalled = CountDownLatch(1)
        val holdCancel = CountDownLatch(1)
        val call = object : Call {
            @Volatile var canceled = false
            override fun request() = Request.Builder().url("https://example.test/a").build()
            override fun execute(): Response =
                Response.Builder().request(request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("ok".toResponseBody()).build()
            override fun enqueue(responseCallback: Callback) = error("unused")
            override fun cancel() {
                cancelThread.set(Thread.currentThread())
                canceled = true
                cancelCalled.countDown()
                holdCancel.await(2, TimeUnit.SECONDS)
            }
            override fun isExecuted() = true
            override fun isCanceled() = canceled
            override fun timeout() = Timeout.NONE
            override fun clone(): Call = this
        }

        val scope = RequestScope()
        val inConsume = CountDownLatch(1)
        val finishConsume = CountDownLatch(1)
        val worker = Thread {
            scope.run {
                RequestScope.execute(call) {
                    inConsume.countDown()
                    finishConsume.await(2, TimeUnit.SECONDS)
                }
            }
        }
        worker.start()
        try {
            assertTrue(inConsume.await(2, TimeUnit.SECONDS))
            val callerThread = Thread.currentThread()
            val startNs = System.nanoTime()
            // 即使 call.cancel() 内部阻塞 2s，scope.cancel() 也必须立即返回（零 UI 线程阻塞）
            scope.cancel()
            val returnMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue("scope.cancel() must return immediately, took ${returnMs}ms", returnMs < 300L)
            assertTrue(cancelCalled.await(2, TimeUnit.SECONDS))
            val executorThread = cancelThread.get()
            assertNotNull(executorThread)
            assertNotSame(callerThread, executorThread)
            assertTrue("Cancel executor thread must be daemon", executorThread.isDaemon)
        } finally {
            holdCancel.countDown()
            finishConsume.countDown()
            worker.join(2_000)
        }

        // 嵌套 withDeadline 不能延长外层截止时间，fork() 同步传播截止时间与取消状态
        val outer = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val extended = outer + TimeUnit.SECONDS.toNanos(60)
        val observed = AtomicReference<Long>()
        val childScope = RequestScope()
        val pool = Executors.newSingleThreadExecutor()
        try {
            childScope.run {
                RequestScope.withDeadline(outer) {
                    RequestScope.withDeadline(extended) {
                        val forked = RequestScope.fork {
                            observed.set(RequestScope.deadlineAtMost(Long.MAX_VALUE))
                        }
                        pool.submit(forked).get(2, TimeUnit.SECONDS)
                    }
                }
            }
            assertEquals(outer, observed.get())

            val cancelledTask = childScope.run { RequestScope.fork { "never" } }
            childScope.cancel()
            val execErr = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                pool.submit(Callable(cancelledTask)).get(2, TimeUnit.SECONDS)
            }
            assertTrue(execErr.cause is IOException)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun mediaCryptoChecksOverflowParses16ByteTencIvAndResetsThreadLocalOnError() {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv16 = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")

        // 1) Long.MAX_VALUE 溢出检查
        val emptyPrepared = MediaCrypto.Prepared(byteArrayOf(), emptyList())
        assertThrows(IllegalArgumentException::class.java) {
            MediaCrypto.decryptInPlace(ByteArray(16), 0, 10, Long.MAX_VALUE - 4L, key, emptyPrepared)
        }

        // 2) 解析 tenc(ivSize=16) 整样本与子样本加密布局
        fun box(type: String, body: ByteArray) = be32(body.size + 8) + type.toByteArray(Charsets.US_ASCII) + body
        fun build16ByteIvHeader(auxPayload: ByteArray, sampleLength: Int): ByteArray {
            val ftyp = box("ftyp", "isom0000".toByteArray(Charsets.US_ASCII))
            // tenc FullBox: version/flags(4) + reserved(1) + crypt/skip(1) + isProtected(1) + ivSize(1=16) + KID(16)
            val tencBody = byteArrayOf(0, 0, 0, 0, 0, 0, 1, 16) + ByteArray(16) { 0x11 }
            val sinf = box("sinf", box("frma", "avc1".toByteArray()) + box("schi", box("tenc", tencBody)))
            fun moov(auxOffset: Int): ByteArray {
                val entry = box("encv", ByteArray(78) + sinf)
                val stsd = box("stsd", ByteArray(4) + be32(1) + entry)
                val stsz = box("stsz", ByteArray(4) + be32(sampleLength) + be32(1))
                val stsc = box("stsc", ByteArray(4) + be32(1) + be32(1) + be32(1) + be32(1))
                val stco = box("stco", ByteArray(4) + be32(1) + be32(4096))
                val saiz = box("saiz", ByteArray(4) + byteArrayOf(auxPayload.size.toByte()) + be32(1))
                val saio = box("saio", ByteArray(4) + be32(1) + be32(auxOffset))
                return box(
                    "moov",
                    box("trak", box("mdia", box("minf", box("stbl", stsd + stsz + stsc + stco + saiz + saio)))) +
                        box("free", auxPayload),
                )
            }
            val probe = ftyp + moov(0)
            return ftyp + moov(probe.size - auxPayload.size)
        }

        // 2a) 全样本 16B IV（auxSize == 16，不得误判为 8B IV + 子样本）
        val plain = ByteArray(32) { (it + 1).toByte() }
        val encCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
        }
        val cipherBytes = encCipher.doFinal(plain)
        val prepFull = MediaCrypto.prepare(build16ByteIvHeader(iv16, 32), key)
        assertEquals(1, prepFull.samples.size)
        assertArrayEquals(iv16, prepFull.samples.single().iv)
        assertArrayEquals(plain, MediaCrypto.decrypt(cipherBytes, 4096L, key, prepFull))

        // 2b) 子样本 16B IV（auxSize == 16 + 2 + 6 = 24：明文 4B + 密文 28B）
        val subAux = iv16 + byteArrayOf(0, 1, 0, 4) + be32(28)
        val prepSub = MediaCrypto.prepare(build16ByteIvHeader(subAux, 32), key)
        assertEquals(1, prepSub.samples.size)
        assertEquals(4100L, prepSub.samples.single().start)
        assertEquals(4128L, prepSub.samples.single().end)

        // 3) 异常密钥触发 Cipher 异常后清理 ThreadLocal，同线程后续合法解密正常恢复
        val badKey = ByteArray(7) { 1 } // 无效 AES 密钥长度 -> InvalidKeyException
        assertThrows(Exception::class.java) {
            MediaCrypto.decrypt(cipherBytes, 4096L, badKey, prepFull)
        }
        assertArrayEquals(plain, MediaCrypto.decrypt(cipherBytes, 4096L, key, prepFull))
    }

    @Test
    fun resilientDnsSingleFlightCoalescesAndFallsBackOnPoisonedLoopbackOrZero() {
        val dohHits = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            dohHits.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            val body = """{"Status":0,"Answer":[{"type":1,"TTL":60,"data":"175.12.101.58"}]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

        val failingSystemDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException(hostname)
        }
        val dns = ResilientDns(
            systemDns = failingSystemDns,
            dohHttp = http,
            endpoints = listOf("https://223.5.5.5/resolve"),
        )
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..8).map { pool.submit(Callable { dns.lookup("coalesce.hongguoduanju.com") }) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            Thread.sleep(50)
            release.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS).single().hostAddress }
            assertEquals(List(8) { "175.12.101.58" }, results)
            assertEquals("Concurrent misses for same host must coalesce into 1 DoH query", 1, dohHits.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }

        // 系统 DNS 对公网域名返回 0.0.0.0 或 127.0.0.1（劫持/污染）时自动回退至 DoH
        for (poisoned in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(127, 0, 0, 1))) {
            val hits = AtomicInteger()
            val dohClient = OkHttpClient.Builder().addInterceptor { chain ->
                hits.incrementAndGet()
                val body = """{"Status":0,"Answer":[{"type":1,"TTL":60,"data":"118.253.201.40"}]}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            val poisonedSystem = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, poisoned))
            }
            val resilient = ResilientDns(
                systemDns = poisonedSystem,
                dohHttp = dohClient,
                endpoints = listOf("https://223.5.5.5/resolve"),
            )
            val resolved = resilient.lookup("hongguoduanju.com")
            assertEquals(listOf("118.253.201.40"), resolved.map { it.hostAddress })
            assertEquals(1, hits.get())

            // localhost 绝不触发 DoH，保留本地环回
            val local = resilient.lookup("localhost")
            assertEquals(1, local.size)
            assertEquals(1, hits.get())
        }
    }
}
