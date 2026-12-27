// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import com.hongguotv.core.CatalogPage
import com.hongguotv.core.FeedStartupSnapshot
import java.util.WeakHashMap
import java.util.concurrent.Executors

/** One account scope, three sources; feed workers read pages, selected-work snapshots update memory immediately and persist off the UI thread. */
internal class FeedStartupCache(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val app = context.applicationContext ?: context
    private val prefs by lazy {
        app.getSharedPreferences("native-feed-startup-v1", Context.MODE_PRIVATE)
    }
    private val cursorPrefs by lazy {
        app.getSharedPreferences("native-feed-cursor-v1", Context.MODE_PRIVATE)
    }

    private class CursorStore {
        val lock = Any()
        val diskLock = Any()
        val writer = Executors.newSingleThreadExecutor { task ->
            Thread(task, "hongguotv-feed-cursor").apply { isDaemon = true }
        }
        var owner: String? = null
        var hydrated = false
        var dirtyVersion = 0L
        val cursors = HashMap<String, String>()
    }

    companion object {
        private val pageLock = Any()
        private val stores = WeakHashMap<Context, CursorStore>()

        private fun cursorStore(app: Context): CursorStore =
            synchronized(stores) { stores.getOrPut(app) { CursorStore() } }
    }

    private fun scheduleCursorPersist(
        store: CursorStore,
        owner: String,
        snapshot: Map<String, String>,
        targetVersion: Long,
    ) {
        store.writer.execute {
            runCatching {
                synchronized(store.diskLock) {
                    val currentVersion = synchronized(store.lock) { store.dirtyVersion }
                    if (currentVersion != targetVersion) return@synchronized
                    val edit = cursorPrefs.edit().clear().putString("owner", owner)
                    snapshot.forEach { (source, value) -> edit.putString("cursor:$source", value) }
                    if (!edit.commit()) {
                        android.util.Log.w("HongguoTV", "Feed cursor commit failed")
                    }
                }
            }
        }
    }

    private fun resetCursorMemoryIfOwnerChanged(identity: String) {
        val store = cursorStore(app)
        val clearedVersion =
            synchronized(store.lock) {
                if (store.owner != null && store.owner != identity) {
                    store.owner = identity
                    store.cursors.clear()
                    store.hydrated = true
                    ++store.dirtyVersion
                } else {
                    null
                }
            }
        if (clearedVersion != null) {
            scheduleCursorPersist(store, identity, emptyMap(), clearedVersion)
        }
    }

    private fun ownerLocked(identity: String) {
        if (prefs.getString("owner", null) != identity) {
            if (!prefs.edit().clear().putString("owner", identity).commit()) {
                android.util.Log.w("HongguoTV", "Feed startup owner switch commit failed")
            }
            resetCursorMemoryIfOwnerChanged(identity)
        }
    }

    fun load(identity: String, source: String): CatalogPage? =
        runCatching {
                synchronized(pageLock) {
                    ownerLocked(identity)
                    val raw = prefs.getString(source, null) ?: return@synchronized null
                    FeedStartupSnapshot.decode(raw, clock()).also {
                        if (it == null) {
                            if (!prefs.edit().remove(source).commit()) {
                                android.util.Log.w("HongguoTV", "Feed startup expired remove failed")
                            }
                        }
                    }
                }
            }
            .getOrNull()

    /** 首页「接着上次刷」的游标快照；独立轻量持久化，避免与 200KB 首屏快照争锁或触发 onPause fsync。 */
    fun loadCursor(identity: String, source: String): String? =
        runCatching {
                val store = cursorStore(app)
                synchronized(store.lock) {
                    if (store.hydrated) {
                        if (store.owner != identity) {
                            store.owner = identity
                            store.cursors.clear()
                            val version = ++store.dirtyVersion
                            scheduleCursorPersist(store, identity, emptyMap(), version)
                            return@synchronized null
                        }
                        return@synchronized store.cursors[source]?.takeIf { it.length <= 64_000 }
                    }
                }
                synchronized(store.diskLock) {
                    val loaded = HashMap<String, String>()
                    if (cursorPrefs.getString("owner", null) == identity) {
                        cursorPrefs.all.forEach { (key, value) ->
                            if (key.startsWith("cursor:") && value is String && value.length <= 64_000) {
                                loaded[key.removePrefix("cursor:")] = value
                            }
                        }
                    } else {
                        synchronized(pageLock) {
                            if (prefs.getString("owner", null) == identity) {
                                prefs.all.forEach { (key, value) ->
                                    if (key.startsWith("cursor:") && value is String && value.length <= 64_000) {
                                        loaded[key.removePrefix("cursor:")] = value
                                    }
                                }
                            }
                        }
                    }
                    synchronized(store.lock) {
                        if (!store.hydrated) {
                            store.owner = identity
                            store.cursors.clear()
                            store.cursors.putAll(loaded)
                            store.hydrated = true
                        } else if (store.owner != identity) {
                            store.owner = identity
                            store.cursors.clear()
                            val version = ++store.dirtyVersion
                            scheduleCursorPersist(store, identity, emptyMap(), version)
                            return@synchronized null
                        }
                        store.cursors[source]?.takeIf { it.length <= 64_000 }
                    }
                }
            }
            .getOrNull()

    fun saveCursor(identity: String, source: String, snapshot: String) {
        if (snapshot.length > 64_000) return
        runCatching {
            val store = cursorStore(app)
            val pendingMap: Map<String, String>
            val targetVersion: Long
            synchronized(store.lock) {
                if (store.owner != identity) {
                    store.owner = identity
                    store.cursors.clear()
                    store.hydrated = true
                }
                store.cursors[source] = snapshot
                pendingMap = HashMap(store.cursors)
                targetVersion = ++store.dirtyVersion
            }
            // Off-UI persistence: memory snapshot updates immediately, disk commit coalesces on daemon worker.
            scheduleCursorPersist(store, identity, pendingMap, targetVersion)
        }
    }

    /** 用户主动重建当前来源时同时移除游标和首屏，避免下一次读取又恢复旧状态。 */
    fun clearSource(identity: String, source: String) {
        val store = cursorStore(app)
        val remainingCursors: Map<String, String>
        val targetVersion: Long
        synchronized(store.lock) {
            if (store.owner != identity) {
                store.owner = identity
                store.cursors.clear()
            } else {
                store.cursors.remove(source)
            }
            store.hydrated = true
            remainingCursors = HashMap(store.cursors)
            targetVersion = ++store.dirtyVersion
        }
        synchronized(store.diskLock) {
            val edit = cursorPrefs.edit().clear().putString("owner", identity)
            remainingCursors.forEach { (k, v) -> edit.putString("cursor:$k", v) }
            if (!edit.commit()) {
                throw java.io.IOException("推荐游标重置失败，请重试")
            }
        }
        synchronized(pageLock) {
            ownerLocked(identity)
            if (!prefs.edit().remove(source).remove("cursor:$source").commit())
                throw java.io.IOException("推荐记录重置失败，请重试")
        }
        // Record the already-committed version cleanly without spawning extra I/O.
        synchronized(store.lock) {
            if (store.dirtyVersion < targetVersion) store.dirtyVersion = targetVersion
        }
    }

    fun save(identity: String, source: String, page: CatalogPage) {
        runCatching {
            val value = FeedStartupSnapshot.encode(page, clock())
            if (value.length > 200_000) return@runCatching
            synchronized(pageLock) {
                ownerLocked(identity)
                if (!prefs.edit().putString(source, value).commit()) {
                    android.util.Log.w("HongguoTV", "Feed startup save commit failed")
                }
            }
        }
    }

    /** 仅刷新首屏条目里的 trialHints，保留原页面保存时间戳，不延长缓存过期时间。 */
    fun savePreservingTimestamp(identity: String, source: String, page: CatalogPage) {
        runCatching {
            val existingSavedAt =
                synchronized(pageLock) {
                    ownerLocked(identity)
                    prefs.getString(source, null)?.let { raw ->
                        runCatching { org.json.JSONObject(raw).optLong("savedAt", 0L) }.getOrNull()
                    }
                }?.takeIf { it > 0L } ?: clock()
            val value = FeedStartupSnapshot.encode(page, existingSavedAt)
            if (value.length > 200_000) return@runCatching
            synchronized(pageLock) {
                ownerLocked(identity)
                if (!prefs.edit().putString(source, value).commit()) {
                    android.util.Log.w("HongguoTV", "Feed startup refresh commit failed")
                }
            }
        }
    }
}
