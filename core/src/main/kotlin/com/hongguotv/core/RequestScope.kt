// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

// 请求生命周期管理：跟踪当前任务的网络请求，在任务取消时释放对应请求。

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Response

/** Cancels only the work owned by one navigation/playback intent, including body reads. */
class RequestScope {
    private var cancelled = false
    private val calls = mutableSetOf<Call>()

    fun cancel() {
        val snapshot = synchronized(this) {
            cancelled = true
            if (calls.isEmpty()) return
            calls.toList().also { calls.clear() }
        }
        cancelExecutor.execute {
            for (call in snapshot) {
                runCatching { call.cancel() }
            }
        }
    }

    private fun attach(call: Call) {
        val rejected = synchronized(this) {
            if (cancelled || Thread.currentThread().isInterrupted) {
                true
            } else {
                calls += call
                false
            }
        }
        if (rejected) {
            cancelExecutor.execute { runCatching { call.cancel() } }
            throw IOException("请求已取消")
        }
    }

    @Synchronized
    private fun detach(call: Call) {
        calls -= call
    }

    fun <T> run(action: () -> T): T {
        val previous = current.get()
        current.set(this)
        try {
            synchronized(this) { if (cancelled) throw IOException("请求已取消") }
            return action()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    companion object {
        private val cancelThreadId = AtomicInteger(0)
        private val cancelExecutor = ThreadPoolExecutor(
            2,
            4,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { task ->
            Thread(task, "hg-request-cancel-${cancelThreadId.incrementAndGet()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

        private val current = ThreadLocal<RequestScope>()
        private val deadline = ThreadLocal<Long>()

        fun deadlineAtMost(endNanos: Long): Long = minOf(deadline.get() ?: endNanos, endNanos)

        /** 同一轮内的注册、签名请求和正文读取共享绝对截止时间，嵌套调用不能延长预算。 */
        fun <T> withDeadline(endNanos: Long, action: () -> T): T {
            val previous = deadline.get()
            deadline.set(deadlineAtMost(endNanos))
            try {
                return action()
            } finally {
                if (previous == null) deadline.remove() else deadline.set(previous)
            }
        }

        /** 在签名、状态提交和重试前检查取消，避免旧任务污染下一次播放。 */
        fun ensureActive() {
            val owner = current.get()
            if (Thread.currentThread().isInterrupted || owner != null && synchronized(owner) { owner.cancelled })
                throw java.io.InterruptedIOException("请求已取消")
        }

        fun <T> execute(call: Call, consume: (Response) -> T): T {
            val owner = current.get()
            owner?.attach(call)
            try {
                deadline.get()?.let { end ->
                    val timeout = call.timeout()
                    timeout.deadlineNanoTime(if (timeout.hasDeadline()) minOf(timeout.deadlineNanoTime(), end) else end)
                }
                return call.execute().use(consume)
            } finally {
                owner?.detach(call)
            }
        }

        /** 将当前线程的 [RequestScope] 与绝对截止时间传播到子线程执行体，并在完成后清理 ThreadLocal。 */
        internal fun <T> fork(action: () -> T): () -> T {
            val capturedOwner = current.get()
            val capturedDeadline = deadline.get()
            return {
                val prevOwner = current.get()
                val prevDeadline = deadline.get()
                if (capturedOwner == null) current.remove() else current.set(capturedOwner)
                if (capturedDeadline == null) deadline.remove() else deadline.set(capturedDeadline)
                try {
                    ensureActive()
                    action()
                } finally {
                    if (prevOwner == null) current.remove() else current.set(prevOwner)
                    if (prevDeadline == null) deadline.remove() else deadline.set(prevDeadline)
                }
            }
        }
    }
}
