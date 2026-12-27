// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * 规范化预约 ID（去除首尾空白、剥离 `reservation:` 前缀并再次去空白），
 * 确保 TV、移动端、桌面端与桥接层对预约键的归一化完全一致。
 */
fun normalizeReservationKey(rawId: String): String =
    rawId.trim().removePrefix("reservation:").trim()

/** 取消预约后的双分组回读结果。仅当已上线与待上线两组均成功回读且均不含目标条目时，[confirmed] 才为 true。 */
data class ReservationUnreserveResult(
    val confirmed: Boolean,
    val online: ReservationPage?,
    val pending: ReservationPage?,
)

/**
 * 取消预约后的防回弹守卫（线程安全，Android API 21 兼容）。
 *
 * 记录近期取消的规范化键（含 `series.id` 与 `itemId`），在服务端最终一致性延迟窗口内屏蔽回弹条目；
 * 在对双分组快照执行清理时，严格先从**未过滤**的原始服务端行计算 `rawReturnedKeys`，
 * 避免刚被过滤掉的条目被误判为「服务端已消失」而提前擦除 15 秒保护期。
 */
class ReservationSuppressionGuard(
    private val ttlMs: Long = 15_000L,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val suppressedUntil = linkedMapOf<String, Long>()

    /** 记录一个或多个已取消预约的原始或规范化 ID，进入保护期。 */
    fun markUnreserved(vararg rawIds: String) {
        val now = clockMs()
        val expireAt = now + ttlMs.coerceAtLeast(0L)
        synchronized(lock) {
            pruneExpiredLocked(now)
            for (raw in rawIds) {
                val key = normalizeReservationKey(raw)
                if (key.isNotEmpty()) suppressedUntil[key] = expireAt
            }
        }
    }

    /** 重新预约某剧集时立即解除其防回弹保护。 */
    fun clear(vararg rawIds: String) {
        synchronized(lock) {
            for (raw in rawIds) {
                val key = normalizeReservationKey(raw)
                if (key.isNotEmpty()) suppressedUntil.remove(key)
            }
        }
    }

    /** 退出或切换账号时清空全部保护期状态。 */
    fun clearAll() {
        synchronized(lock) { suppressedUntil.clear() }
    }

    /** 检查给定 ID 当前是否仍处于取消防回弹保护期。 */
    fun isSuppressed(rawId: String): Boolean {
        val key = normalizeReservationKey(rawId)
        if (key.isEmpty()) return false
        val now = clockMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            val until = suppressedUntil[key] ?: return false
            return until > now
        }
    }

    /** 检查某条预约记录是否命中取消防回弹保护期（同时比对 `series.id` 与 `itemId`）。 */
    fun isSuppressed(row: CloudReservation): Boolean {
        val now = clockMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            return isRowSuppressedLocked(row, now)
        }
    }

    /**
     * 过滤原始服务端双分组列表中的回弹条目；当 [confirmedFullSnapshot] 为 true 时，
     * 依据**过滤前**的原始返回键集合 `rawReturnedKeys` 提前清理已确认在服务端彻底消失的键。
     *
     * @return `Pair(filteredOnline, filteredPending)`
     */
    fun filterAndReconcile(
        onlineRows: List<CloudReservation>,
        pendingRows: List<CloudReservation>,
        confirmedFullSnapshot: Boolean = true,
    ): Pair<List<CloudReservation>, List<CloudReservation>> {
        val now = clockMs()
        // 必须先基于未过滤的原始服务端行收集所有返回键，绝不能基于过滤后的结果反推服务端已删除。
        val rawReturnedKeys = HashSet<String>((onlineRows.size + pendingRows.size) * 2)
        for (row in onlineRows) addRowKeys(rawReturnedKeys, row)
        for (row in pendingRows) addRowKeys(rawReturnedKeys, row)

        synchronized(lock) {
            pruneExpiredLocked(now)
            val filteredOnline = onlineRows.filterNot { isRowSuppressedLocked(it, now) }
            val filteredPending = pendingRows.filterNot { isRowSuppressedLocked(it, now) }
            if (confirmedFullSnapshot) {
                val iter = suppressedUntil.entries.iterator()
                while (iter.hasNext()) {
                    if (iter.next().key !in rawReturnedKeys) iter.remove()
                }
            }
            return filteredOnline to filteredPending
        }
    }

    /** 仅过滤单组行，不执行基于完整快照的提前清理。 */
    fun filterRows(rows: List<CloudReservation>): List<CloudReservation> {
        val now = clockMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            return rows.filterNot { isRowSuppressedLocked(it, now) }
        }
    }

    /** 返回当前仍处于保护期内的规范化键快照（用于诊断与测试）。 */
    fun activeKeys(): Set<String> {
        val now = clockMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            return suppressedUntil.keys.toSet()
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iter = suppressedUntil.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value <= now) iter.remove()
        }
    }

    private fun isRowSuppressedLocked(row: CloudReservation, now: Long): Boolean {
        val seriesKey = normalizeReservationKey(row.series.id)
        if (seriesKey.isNotEmpty()) {
            val exp = suppressedUntil[seriesKey]
            if (exp != null && exp > now) return true
        }
        val itemKey = normalizeReservationKey(row.itemId)
        if (itemKey.isNotEmpty()) {
            val exp = suppressedUntil[itemKey]
            if (exp != null && exp > now) return true
        }
        return false
    }

    private fun addRowKeys(target: MutableSet<String>, row: CloudReservation) {
        val seriesKey = normalizeReservationKey(row.series.id)
        if (seriesKey.isNotEmpty()) target.add(seriesKey)
        val itemKey = normalizeReservationKey(row.itemId)
        if (itemKey.isNotEmpty()) target.add(itemKey)
    }
}
