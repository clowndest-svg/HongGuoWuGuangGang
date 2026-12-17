<template>
  <div class="shell">
    <!-- 顶部无边框拖拽标题栏 -->
    <header class="topbar drag-region">
      <div class="brand no-drag" @click="nav = 'feed'">
        <span class="brand-dot">▶</span>
        <span class="brand-name">红果短剧</span>
      </div>

      <div class="search-box no-drag">
        <input
          maxlength="80" v-model="searchText"
          type="text"
          placeholder="搜索短剧、主角或题材…"
          @input="onSearchInput"
          @keydown.enter="runSearch(searchText, 1)"
        />
        <button class="btn btn-primary" @click="runSearch(searchText, 1)">搜索</button>
        <div v-if="suggestions.length" class="suggest-dropdown card">
          <div
            v-for="word in suggestions"
            :key="word"
            class="suggest-item"
            @click="runSearch(word, 1)"
          >
            {{ word }}
          </div>
        </div>
      </div>

      <select class="compact-nav no-drag btn" :value="nav" aria-label="页面" @change="selectNav(($event.target as HTMLSelectElement).value as NavKey)">
        <option v-for="item in navItems" :key="item.id" :value="item.id">{{ item.label }}</option>
      </select>
      <div class="top-tools no-drag">
        <button class="btn" :class="{ 'btn-primary': updateStatus.status === 'available' }" @click="onUpdatePillClick">
          {{ updatePillText }}
        </button>
        <button class="btn" @click="nav = 'relay'">
          伴机 {{ relayInfo.running ? '已开启' : '未开启' }}
        </button>
        <button class="btn" :class="{ 'btn-primary': miniMode }" @click="toggleMini">
          {{ miniMode ? '还原窗口' : '置顶小窗' }}
        </button>
        <button class="btn" @click="account.signedIn ? (nav = 'profile') : (showLoginModal = true)">
          {{ account.signedIn ? account.nickname : '登录' }}
        </button>
        <button class="win-btn" @click="winMin">—</button>
        <button class="win-btn" @click="winMax">□</button>
        <button class="win-btn close" @click="winClose">✕</button>
      </div>
    </header>

    <div class="workspace">
      <!-- 左侧窄导航 -->
      <nav class="rail">
        <button
          v-for="item in navItems"
          :key="item.id"
          class="rail-btn"
          :class="{ active: nav === item.id }"
          @click="selectNav(item.id)"
        >
          <span class="rail-glyph">{{ item.glyph }}</span>
          <span class="rail-label">{{ item.label }}</span>
        </button>
      </nav>

      <!-- 主内容区 -->
      <main class="stage">
        <!-- 1. 随心看与正在观看影院 -->
        <div v-if="nav === 'feed'" class="theatre-layout">
          <div class="theatre-main">
            <div class="subbar">
              <button
                v-for="src in feedSources"
                :key="src.id"
                class="chip"
                :class="{ active: feedSource === src.id }"
                @click="switchFeedSource(src.id)"
              >
                {{ src.label }}
              </button>
              <button class="btn" @click="loadFeed(true)">换一批</button>
              <button class="btn" :disabled="feedIndex <= 0" @click="stepFeed(-1)">上一部</button>
              <button class="btn" @click="stepFeed(1)">下一部</button>
            </div>

            <div ref="playerStageRef" class="player-stage" :class="{ fullscreen: isFullscreen }">
              <VideoTheatre
                v-if="playSession && currentSeries"
                :key="playSession.streamId"
                :stream-id="playSession.streamId"
                :subtitles="playSession.subtitles"
                :blocked="showLoginModal || showUpdateModal || producerModal.visible"
                :series-title="currentSeries.title"
                :episode-index="episodeIndex"
                :total-episodes="currentEpisodes.length"
                :play-url="playSession.playUrl"
                :transcoded="playSession.transcoded"
                :duration-ms="playSession.durationMs ?? 0"
                :active-tier-label="playSession.activeTier.label"
                :active-tier-url="playSession.activeTier.url"
                :tiers="playSession.tiers"
                :opening="opening"
                :thumbs="playSession.thumbs"
                :danmaku="danmakuItems"
                :danmaku-enabled="danmakuEnabled"
                :cas-level="casLevel"
                :audio-level="audioLevel"
                :skip-intro-seconds="activeOverride.skipIntroSeconds ?? 0"
                :skip-outro-seconds="activeOverride.skipOutroSeconds ?? 0"
                :speed-override="activeOverride.speed ?? 1"
                :initial-position-ms="pendingSeekMs"
                :resume="resuming"
                :key-episode="playSession.episodeId"
                :next-upcoming-title="nextUpcomingSeason?.series.title ?? null"
                :next-upcoming-reserved="Boolean(nextUpcomingSeason && isSeriesReserved(nextUpcomingSeason.series.id))"
                :next-upcoming-busy="Boolean(nextUpcomingSeason && busy.has('reserve:' + normalizeReservationId(nextUpcomingSeason.series.id)))"
                :is-fullscreen="isFullscreen"
                v-model:locked="screenLocked"
                :has-alternative-tier="hasAlternativeTier"
                @ended="onEpisodeEnded"
                @prev-episode="playEpisode(episodeIndex - 1)"
                @next-episode="playEpisode(episodeIndex + 1)"
                @select-episode="playEpisode($event)"
                @select-tier="switchQualityTier($event)"
                @toggle-fullscreen="togglePlayerFullscreen"
                @update:danmaku-enabled="danmakuEnabled = $event"
                @update:cas-level="casLevel = $event"
                @update:audio-level="audioLevel = $event"
                @update:speed="onSpeedChange"
                @progress="onPlayProgress"
                @add-bookmark="addCurrentBookmark"
                @cast-to-tv="castCurrentToTv"
                @reserve-upcoming="nextUpcomingSeason && reserveWork(nextUpcomingSeason)"
                @playback-error="onTheatrePlaybackError"
                @retry-playback="onTheatreRetry"
                @switch-compatible="switchNextCompatibleTier"
              />
              <div v-else class="player-placeholder">
                <span>{{ playerLoadingMsg || '正在加载精彩短剧…' }}</span>
                <button v-if="openFailed" class="btn btn-primary" @click="retryOpen">重试</button>
                <button v-if="openFailed && currentEpisodes.length" class="btn" @click="playEpisode(episodeIndex, lastPosition, undefined, true)">兼容转码</button>
                <button v-if="isFullscreen" class="btn" @click="togglePlayerFullscreen">退出全屏</button>
              </div>
            </div>
          </div>

          <RightInspector
            v-if="currentSeries && !miniMode"
            :key="currentSeries.id"
            :related-error="relatedError"
            :busy="busy"
            :opening="opening"
            @retry-related="loadRelated"
            :series="currentSeries"
            :cover-src="coverSrc(currentSeries.cover)"
            :episodes="currentEpisodes"
            :episode-index="episodeIndex"
            :is-favorite="isCurrentFavorite"
            :related="relatedWorks"
            :next-upcoming="nextUpcomingSeason"
            :reserved-ids="reservedIds"
            :comments="commentsList"
            :reviews="reviewsList"
            :series-rating="seriesRating"
            :series-rating-count="seriesRatingCount"
            :danmaku-enabled="danmakuEnabled"
            :tiers="playSession?.tiers ?? []"
            :active-tier-url="playSession?.activeTier.url ?? ''"
            :cas-level="casLevel"
            :audio-level="audioLevel"
            :override="activeOverride"
            @toggle-favorite="toggleCurrentFavorite"
            @open-producer="openProducerForCurrent"
            @hide-series="hideCurrentSeries"
            @select-episode="playEpisode($event)"
            @update:danmaku-enabled="danmakuEnabled = $event"
            @refresh-comments="loadCommentsAndDanmaku"
            @reserve-work="reserveWork($event)"
            @switch-series="openSeries($event)"
            @select-tier="switchQualityTier($event)"
            @update:cas-level="casLevel = $event"
            @update:audio-level="audioLevel = $event"
            @save-override="saveCurrentOverride"
          />
        </div>

        <!-- 2. 剧场（筛选发现 + 搜索） -->
        <div v-else-if="nav === 'theater'" class="page-scroll">
          <div class="section-head">
            <h2>{{ theaterMode === 'search' ? `搜索「${searchKeyword}」` : '分类筛选剧库' }}</h2>
            <div class="row-actions">
              <span v-if="theaterLoading" class="loading-tag">加载中…</span>
              <button v-if="theaterMode === 'search'" class="btn" @click="theaterMode = 'discovery'; !discoveryItems.length && loadDiscovery(true)" >返回筛选片库</button>
            </div>
          </div>
          <div v-if="theaterMode === 'discovery' && discoveryGroups.length" class="filters-box card">
            <div v-for="g in discoveryGroups.slice(0, 4)" :key="g.type" class="filter-row">
              <span class="filter-name">{{ g.label }}：</span>
              <button
                v-for="opt in g.options.slice(0, 14)"
                :key="opt.id"
                class="chip"
                :class="{ active: discoveryParams[g.type] === opt.id }"
                @click="chooseDiscoveryFilter(g.type, opt.id)"
              >
                {{ opt.label }}
              </button>
            </div>
          </div>
          <div
            v-if="!theaterLoading && !(theaterMode === 'search' ? searchItems : discoveryItems).length"
            class="hint-card card"
          >
            {{ theaterMode === 'search' ? '未找到相关短剧，换个关键词试试' : '暂无匹配剧集，点击上方筛选或稍后重试' }}
          </div>
          <div class="poster-grid">
            <div
              v-for="item in theaterMode === 'search' ? searchItems : discoveryItems"
              :key="item.id"
              class="poster-card card"
              @click="openSeries(item)"
            >
              <img
                v-if="coverSrc(item.cover)"
                :src="coverSrc(item.cover)"
                class="poster-img"
                alt=""
                loading="lazy"
                decoding="async"
                referrerpolicy="no-referrer"
                @error="onCoverError(item.cover)"
              />
              <div v-else class="poster-img poster-placeholder"><span>{{ item.title }}</span></div>
              <div class="poster-title" :title="item.title">{{ item.title }}</div>
              <div class="poster-sub">{{ item.badge || item.tags || '短剧作品' }}</div>
            </div>
          </div>
          <div class="load-more">
            <button
              v-if="theaterMode === 'discovery' && discoveryNext"
              class="btn"
              @click="loadDiscovery(false)"
            >
              加载更多
            </button>
            <button
              v-if="theaterMode === 'search' && searchHasMore"
              class="btn"
              @click="runSearch(searchKeyword, searchPage + 1)"
            >
              下一页结果
            </button>
          </div>
        </div>

        <!-- 3. 热播榜单 -->
        <div v-else-if="nav === 'ranking'" class="page-scroll">
          <div class="section-head">
            <h2>红果热播风云榜</h2>
            <div class="subbar">
              <span v-if="rankLoading" class="loading-tag">加载中…</span>
              <button
                v-for="b in rankBoards"
                :key="b.id"
                class="chip"
                :class="{ active: rankBoard === b.id }"
                @click="loadRanking(b.id)"
              >
                {{ b.label }}
              </button>
            </div>
          </div>
          <div v-if="rankTopics.length" class="filter-row" style="margin-bottom: 12px">
            <button class="chip" :class="{ active: rankTopic === '' }" @click="rankTopic = ''">全部题材</button>
            <button
              v-for="t in rankTopics.slice(0, 14)"
              :key="t"
              class="chip"
              :class="{ active: rankTopic === t }"
              @click="rankTopic = t"
            >
              {{ t }}
            </button>
          </div>
          <div class="poster-grid">
            <div
              v-for="item in filteredRankItems"
              :key="item.id"
              class="poster-card card"
              @click="openSeries(item)"
            >
              <img
                v-if="coverSrc(item.cover)"
                :src="coverSrc(item.cover)"
                class="poster-img"
                alt=""
                loading="lazy"
                decoding="async"
                referrerpolicy="no-referrer"
                @error="onCoverError(item.cover)"
              />
              <div v-else class="poster-img poster-placeholder"><span>{{ item.title }}</span></div>
              <div class="poster-title" :title="item.title">{{ item.title }}</div>
              <div class="poster-sub">
                TOP {{ rankPositions[item.id]?.rank ?? '-' }} · {{ rankPositions[item.id]?.heat || item.badge || '热播中' }}
              </div>
            </div>
          </div>
        </div>

        <!-- 4. 我的收藏（追剧） -->
        <div v-else-if="nav === 'favorites'" class="page-scroll">
          <div class="section-head">
            <h2>我的收藏（{{ activeFavorites.length }}）</h2>
            <div class="row-actions">
              <span v-if="cloudLoading" class="loading-tag">同步中…</span>
              <button v-if="account.signedIn" class="btn" @click="refreshAllAccountAndExtras(true)">刷新云端同步</button>
              <button v-else class="btn btn-primary" @click="showLoginModal = true">登录同步云端收藏</button>
            </div>
          </div>
          <div v-if="!activeFavorites.length" class="hint-card card">
            <p class="row-title">暂无收藏短剧</p>
            <p class="row-sub">在观看详情栏点击「+ 加入追剧」，即可将喜欢的作品收藏到此处（未登录保存在本机，登录后自动同步云端）。</p>
            <div class="row-actions" style="margin-top: 10px">
              <button class="btn btn-primary" @click="selectNav('theater')">去剧场挑选</button>
            </div>
          </div>
          <div v-else class="poster-grid">
            <div
              v-for="item in activeFavorites"
              :key="item.id"
              class="poster-card card"
              @click="openSeries(item)"
            >
              <div class="poster-wrap">
                <img
                  v-if="coverSrc(item.cover)"
                  :src="coverSrc(item.cover)"
                  class="poster-img"
                  alt=""
                  loading="lazy"
                  decoding="async"
                  referrerpolicy="no-referrer"
                  @error="onCoverError(item.cover)"
                />
                <div v-else class="poster-img poster-placeholder"><span>{{ item.title }}</span></div>
                <button
                  type="button"
                  class="card-corner-btn"
                  title="取消收藏"
                  :disabled="busy.has('favorite:' + item.id)"
                  @click.stop="removeFavoriteItem(item)"
                >
                  取消
                </button>
              </div>
              <div class="poster-title" :title="item.title">{{ item.title }}</div>
              <div class="poster-sub">{{ item.badge || item.tags || '点击继续观看' }}</div>
            </div>
          </div>
        </div>

        <!-- 5. 观看历史 -->
        <div v-else-if="nav === 'history'" class="page-scroll">
          <div class="section-head">
            <h2>观看历史（{{ activeHistory.length }}）</h2>
            <div class="row-actions">
              <span v-if="cloudLoading" class="loading-tag">同步中…</span>
              <button v-if="localHistory.length" class="btn" @click="clearLocalHistoryItems">清空本机历史</button>
              <button v-if="account.signedIn" class="btn" @click="refreshAllAccountAndExtras(true)">刷新云端历史</button>
              <button v-else class="btn btn-primary" @click="showLoginModal = true">登录同步云端历史</button>
            </div>
          </div>
          <div v-if="!activeHistory.length" class="hint-card card">
            <p class="row-title">暂无观看历史记录</p>
            <p class="row-sub">开始观看短剧后，会自动记录您观看到的集数和精确时间点，支持一键断点续播。</p>
            <div class="row-actions" style="margin-top: 10px">
              <button class="btn btn-primary" @click="selectNav('feed')">去随心看</button>
            </div>
          </div>
          <div v-else class="row-list">
            <div
              v-for="h in activeHistory"
              :key="h.series.id"
              class="row-card card history-row"
              @click="openSeries(h.series, h.episodeIndex, h.positionMs)"
            >
              <div class="row-media">
                <img
                  v-if="coverSrc(h.series.cover)"
                  :src="coverSrc(h.series.cover)"
                  class="row-thumb"
                  alt=""
                  loading="lazy"
                  decoding="async"
                  referrerpolicy="no-referrer"
                  @error="onCoverError(h.series.cover)"
                />
                <div v-else class="row-thumb row-thumb-placeholder">剧</div>
                <div>
                  <div class="row-title">
                    {{ h.series.title }}
                    <span class="source-pill">{{ h.source === 'cloud' ? '云端' : '本机' }}</span>
                  </div>
                  <div class="row-sub">
                    看到第 {{ h.episodeIndex + 1 }} 集 · {{ formatProgressTime(h.positionMs) }} · {{ formatHistoryTime(h.updatedAt) }}
                  </div>
                </div>
              </div>
              <div class="row-actions" @click.stop>
                <button class="btn btn-primary" @click="openSeries(h.series, h.episodeIndex, h.positionMs)">继续观看</button>
                <button
                  v-if="hasLocalHistory(h.series.id)"
                  class="btn"
                  :disabled="busy.has('history:' + h.series.id)"
                  @click="deleteHistoryItem(h.series.id)"
                >
                  删除本机
                </button>
              </div>
            </div>
          </div>
        </div>

        <!-- 6. 新季预约 -->
        <div v-else-if="nav === 'reservations'" class="page-scroll">
          <div class="section-head">
            <h2>新季预约（{{ cloudReservations.length }}）</h2>
            <div class="row-actions">
              <span v-if="cloudLoading" class="loading-tag">同步中…</span>
              <button v-if="account.signedIn" class="btn" @click="refreshAllAccountAndExtras(true)">刷新云端预约</button>
            </div>
          </div>
          <div v-if="!account.signedIn" class="hint-card card">
            <p class="row-title">登录后查看新季预约</p>
            <p class="row-sub">新季预约及上线提醒保存在您的红果账号云端。登录即可查看待上线剧集、管理预约并在上线后一键开播。</p>
            <div class="row-actions" style="margin-top: 10px">
              <button class="btn btn-primary" @click="showLoginModal = true">立即登录红果账号</button>
            </div>
          </div>
          <div v-else-if="!cloudReservations.length" class="hint-card card">
            <p class="row-title">暂无已预约的待上线新季</p>
            <p class="row-sub">在看剧时，若某部作品存在下一季计划，播放器顶部或右侧「系列季」栏会展示一键预约入口。</p>
          </div>
          <div v-else class="row-list">
            <div v-for="r in cloudReservations" :key="r.series.id" class="row-card card">
              <div class="row-media">
                <img
                  v-if="coverSrc(r.series.cover)"
                  :src="coverSrc(r.series.cover)"
                  class="row-thumb"
                  alt=""
                  loading="lazy"
                  decoding="async"
                  referrerpolicy="no-referrer"
                  @error="onCoverError(r.series.cover)"
                />
                <div v-else class="row-thumb row-thumb-placeholder">季</div>
                <div>
                  <div class="row-title">
                    {{ r.series.title }}
                    <span class="source-pill" :class="{ online: r.online }">{{ r.online ? '已上线' : '待上线' }}</span>
                  </div>
                  <div class="row-sub">{{ r.online ? '已上线 · 可立即观看' : r.publishText || '待上线 · 已预约' }}</div>
                </div>
              </div>
              <div class="row-actions">
                <button v-if="r.online" class="btn btn-primary" @click="openSeries(r.series, 0, 0)">立即观看</button>
                <button
                  class="btn"
                  :disabled="busy.has('reserve:' + normalizeReservationId(r.series.id))"
                  @click="cancelReservation(r)"
                >
                  {{ busy.has('reserve:' + normalizeReservationId(r.series.id)) ? '取消中…' : '取消预约' }}
                </button>
              </div>
            </div>
            <button v-if="reservationsHasMore" class="btn" @click="loadMoreRes">加载更多预约</button>
          </div>
        </div>

        <!-- 7. 书签与隐藏恢复 -->
        <div v-else-if="nav === 'extras'" class="page-scroll">
          <h2 style="margin-bottom: 12px">场景书签与隐藏管理</h2>
          <h3 class="sub-head">精彩场景书签（{{ bookmarks.length }}）</h3>
          <div v-if="!bookmarks.length" class="hint-card card" style="margin-bottom: 12px">
            <div class="row-sub">观看时点击播放器右下角「书签」或按 B 键，即可收藏高能名场面并一键空降回放。</div>
          </div>
          <div v-else class="row-list">
            <div v-for="b in bookmarks" :key="`${b.episodeId}-${b.createdAt}`" class="row-card card">
              <div>
                <div class="row-title">{{ b.series.title }} · 第 {{ b.episodeIndex + 1 }} 集</div>
                <div class="row-sub">定位时刻：{{ formatProgressTime(b.positionMs) }}</div>
              </div>
              <div class="row-actions">
                <button class="btn btn-primary" @click="openSeries(b.series, b.episodeIndex, b.positionMs)">空降播放</button>
                <button class="btn" :disabled="busy.has('bookmark:' + b.episodeId + '-' + b.createdAt)" @click="deleteBookmark(b)">删除</button>
              </div>
            </div>
          </div>
          <h3 class="sub-head" style="margin-top: 16px">已隐藏作品恢复（{{ hiddenList.length }}）</h3>
          <div v-if="!hiddenList.length" class="hint-card card">
            <div class="row-sub">暂无隐藏作品。</div>
          </div>
          <div v-else class="row-list">
            <div v-for="s in hiddenList" :key="s.id" class="row-card card">
              <div class="row-title">{{ s.title }}</div>
              <button class="btn" :disabled="busy.has('unhide:' + s.id)" @click="restoreHidden(s.id)">恢复显示</button>
            </div>
          </div>
        </div>

        <!-- 6. 电视伴机与投屏 -->
        <div v-else-if="nav === 'relay'" class="page-scroll">
          <h2 style="margin-bottom: 12px">电视画质伴机 &amp; 局域网投屏</h2>
          <div class="card panel-card">
            <h3>电脑伴机转码服务（助力老旧电视播 ByteVC2 / 高码率流）</h3>
            <p class="row-sub">
              状态：{{ relayInfo.running ? `运行中 · 端口 ${relayInfo.port}` : '已停止' }} · FFmpeg 8 VVC：{{
                health.ffmpegOk ? '已就绪' : '未检测到'
              }}
            </p>
            <p v-if="relayInfo.running && relayInfo.host" class="row-sub">
              电视端「果映伴机」可填写地址：{{ relayInfo.host + ':' + relayInfo.port }}
            </p>
            <div class="row-actions" style="margin-top: 8px">
              <span class="row-sub" style="margin: 0">伴机认证令牌：</span>
              <input
                v-model="relayToken"
                class="text-input"
                style="max-width: 240px"
                :disabled="relayInfo.running"
                placeholder="默认 16 位随机安全令牌"
              />
            </div>
            <div class="row-actions" style="margin-top: 10px">
              <input v-model.number="relayPort" type="number" min="1024" max="65535" class="text-input" style="max-width: 140px" aria-label="伴机端口" :disabled="relayInfo.running" />
              <button class="btn btn-primary" @click="toggleRelay">
                {{ relayInfo.running ? '停止伴机服务' : '启动伴机服务' }}
              </button>
            </div>
          </div>
          <div class="card panel-card" style="margin-top: 12px">
            <h3>一键投屏到局域网电视</h3>
            <p class="row-sub">填写电视端「手机控制台」显示的完整 URL（http://IP:端口/令牌）</p>
            <div class="row-actions" style="margin-top: 8px">
              <input type="password" v-model="tvConsoleUrl" class="text-input" placeholder="http://192.168.1.25:38910/..." />
              <button class="btn btn-primary" @click="saveTvUrl">保存地址</button>
            </div>
          </div>
        </div>

        <!-- 9. 设置、账号与更新 -->
        <div v-else class="page-scroll">
          <h2 style="margin-bottom: 12px">系统设置与版本更新</h2>
          <div class="card panel-card" style="margin-bottom: 12px">
            <h3>红果账号与云端数据</h3>
            <p class="row-sub">
              {{ account.signedIn ? `当前已登录：${account.nickname || '红果用户'}（收藏、观看历史与预约已开启云端同步）` : '当前未登录红果账号，收藏和观看历史将保存在本机' }}
            </p>
            <div class="row-actions" style="margin-top: 10px">
              <button v-if="!account.signedIn" class="btn btn-primary" @click="showLoginModal = true">扫码 / 短信登录</button>
              <template v-else>
                <button class="btn btn-primary" @click="refreshAllAccountAndExtras(true)">立即同步云端数据</button>
                <button class="btn" @click="logoutAccount">退出登录</button>
              </template>
            </div>
          </div>
          <div class="card panel-card">
            <h3>客户端与转码引擎状态</h3>
            <p class="row-sub">软件版本：红果短剧电脑版 v{{ appVersion }}（com.hongguotv.desktop）</p>
            <p class="row-sub">内置转码：{{ health.ffmpegOk ? `FFmpeg 已就绪 (${health.ffmpegVersion})` : '直连播放模式' }}</p>
            <p class="row-sub">更新通道：HTTPS 安全直连（RSA-2048 签名校验）</p>
            <div class="row-actions" style="margin-top: 10px">
              <button class="btn btn-primary" @click="checkUpdateManual">检查服务器最新版本</button>
              <button v-if="updateStatus.status === 'available'" class="btn" @click="showUpdateModal = true">
                立即更新 v{{ updateStatus.update?.versionName }}
              </button>
            </div>
          </div>
        </div>
      </main>
    </div>

    <div v-if="toastMsg" class="global-toast" role="alert">{{ toastMsg }}</div>
    <button v-if="bridgeFailed" class="global-toast btn" style="top:110px" @click="initialize">重连本地服务</button>
    <!-- 登录弹窗（三端统一红果暗色设计系统） -->
    <div v-if="showLoginModal" role="dialog" class="modal-mask" @click.self="showLoginModal = false">
      <div class="modal modal-login card">
        <div class="modal-head">
          <div class="modal-title-group">
            <span class="modal-brand-badge">红果</span>
            <div>
              <h3>登录红果账号</h3>
              <p class="modal-subtitle">云端同步追剧收藏、观看历史与新季上线提醒</p>
            </div>
          </div>
          <button type="button" class="win-btn" aria-label="关闭登录弹窗" @click="showLoginModal = false">✕</button>
        </div>

        <div class="segmented-tabs" role="tablist">
          <button
            type="button"
            class="seg-tab"
            :class="{ active: loginTab === 'sms' }"
            @click="switchLoginTab('sms')"
          >
            手机验证码登录
          </button>
          <button
            type="button"
            class="seg-tab"
            :class="{ active: loginTab === 'qr' }"
            @click="switchLoginTab('qr')"
          >
            红果 App 扫码登录
          </button>
        </div>

        <div v-if="loginTab === 'sms'" class="login-pane">
          <div class="field-group">
            <label class="field-label">手机号码</label>
            <div class="phone-compose">
              <select v-model="smsCountry" class="country-select" aria-label="国家或地区区号">
                <option v-for="c in countryCodeOptions" :key="c.code" :value="c.code">
                  +{{ c.code }} {{ c.name }}
                </option>
              </select>
              <input
                v-model="smsPhone"
                class="text-input phone-input"
                type="tel"
                maxlength="24"
                placeholder="输入手机号（大陆 11 位）"
                @keydown.enter="sendSmsCode"
              />
            </div>
          </div>

          <div class="field-group">
            <label class="field-label">短信验证码</label>
            <div class="code-compose">
              <input
                v-model="smsCode"
                class="text-input code-input"
                type="text"
                inputmode="numeric"
                maxlength="8"
                placeholder="输入 4~8 位短信验证码"
                @keydown.enter="verifySmsCode"
              />
              <button
                type="button"
                class="btn sms-send-btn"
                :disabled="smsSending || smsCooldown > 0"
                @click="sendSmsCode"
              >
                {{ smsSending ? '发送中…' : smsCooldown > 0 ? `${smsCooldown}s 后重发` : '获取验证码' }}
              </button>
            </div>
          </div>

          <button
            type="button"
            class="btn btn-primary login-submit-btn"
            :disabled="smsVerifying || smsSending"
            @click="verifySmsCode"
          >
            {{ smsVerifying ? '正在验证登录…' : '立即验证登录' }}
          </button>
        </div>

        <div v-else class="login-pane qr-pane">
          <div class="qr-stage">
            <div v-if="qrImg" class="qr-frame">
              <img :src="qrImg" class="qr-img" alt="红果登录二维码" />
            </div>
            <div v-else class="qr-placeholder">
              <span>{{ qrLoading ? '正在生成授权二维码…' : '点击下方按钮获取二维码' }}</span>
            </div>
          </div>
          <p class="qr-guide">打开手机红果 App：我的 → 右上角菜单 → 扫一扫，确认后自动登录</p>
          <button type="button" class="btn btn-primary login-submit-btn" :disabled="qrLoading" @click="startQrLogin">
            {{ qrLoading ? '正在刷新…' : qrImg ? '刷新二维码' : '获取登录二维码' }}
          </button>
        </div>

        <div
          v-if="loginHint"
          class="status-banner"
          :class="`is-${loginHintTone}`"
        >
          <span>{{ loginHint }}</span>
          <button
            v-if="loginTab === 'sms' && loginHint.includes('扫码')"
            type="button"
            class="banner-link"
            @click="switchLoginTab('qr')"
          >
            切换扫码登录 →
          </button>
        </div>
      </div>
    </div>

    <!-- 更新弹窗 -->
    <div v-if="showUpdateModal" class="modal-mask" @click.self="showUpdateModal = false">
      <div class="modal card">
        <div class="modal-head">
          <h3>{{ updateStatus.status === 'error' ? '更新失败' : updateStatus.status === 'checking' ? '正在检查更新' : updateStatus.status === 'downloading' ? '正在下载更新' : `发现新版本 v${updateStatus.update?.versionName ?? ''}` }}</h3>
          <button type="button" class="win-btn" @click="showUpdateModal = false">✕</button>
        </div>
        <p class="row-sub" style="margin: 10px 0; white-space: pre-wrap; line-height: 1.6">{{ updateStatus.update?.notes || updateStatus.message }}</p>
        <div v-if="updateStatus.status === 'downloading'" class="progress-track">
          <div class="progress-fill" :style="{ width: `${updateStatus.progress ?? 0}%` }" />
        </div>
        <div class="modal-foot">
          <button
            v-if="updateStatus.status === 'available' && updateStatus.update"
            class="btn btn-primary"
            @click="installNow"
          >
            立即下载并安装
          </button>
          <button v-if="updateStatus.status === 'error'" class="btn" @click="checkUpdateManual">重新检查更新</button>
          <button class="btn" @click="showUpdateModal = false">稍后</button>
        </div>
      </div>
    </div>

    <!-- 出品方弹窗 -->
    <div v-if="producerModal.visible" class="modal-mask" @click.self="producerModal.visible = false">
      <div class="modal card">
        <div class="modal-head">
          <h3>出品方：{{ producerModal.name }}</h3>
          <button type="button" class="win-btn" @click="producerModal.visible = false">✕</button>
        </div>
        <div class="row-list" style="max-height: 360px; overflow-y: auto; margin: 10px 0">
          <div
            v-for="w in producerModal.works"
            :key="w.id"
            class="row-card card"
            style="cursor: pointer"
            @click="producerModal.visible = false; openSeries(w)"
          >
            <div class="row-title">{{ w.title }}</div>
            <div class="row-sub">{{ w.badge }}</div>
          </div>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="producerModal.visible = false">关闭</button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import {
  BookmarkRecord,
  bridgeApi, BridgeError, visibleRelated, mergeSeries, mergeHistory, resolveCoverUrl,
  CloudReservationItem,
  CommentItem,
  DanmakuItem,
  HistoryRecord,
  OpenedPlaySession,
  RelatedWorkItem,
  RenditionTier,
  SeriesItem,
  SeriesOverrideConfig,
} from './api/bridge';
import RightInspector from './components/RightInspector.vue';
import VideoTheatre from './components/VideoTheatre.vue';
import type { AudioBoostLevel, CasLevel } from './composables/useWebGlCas';
import { normalizeReservationId } from './utils/emoji';

type NavKey = 'feed' | 'theater' | 'ranking' | 'favorites' | 'history' | 'reservations' | 'extras' | 'relay' | 'profile';

const appVersion = typeof __APP_VERSION__ !== 'undefined' ? __APP_VERSION__ : '1.0.9';
const nav = ref<NavKey>('feed');
const navItems: Array<{ id: NavKey; glyph: string; label: string }> = [
  { id: 'feed', glyph: '▶', label: '随心看' },
  { id: 'theater', glyph: '⌘', label: '剧场' },
  { id: 'ranking', glyph: '★', label: '榜单' },
  { id: 'favorites', glyph: '♥', label: '收藏' },
  { id: 'history', glyph: '⏱', label: '历史' },
  { id: 'reservations', glyph: '🔔', label: '预约' },
  { id: 'extras', glyph: '⚑', label: '书签' },
  { id: 'relay', glyph: '◈', label: '伴机' },
  { id: 'profile', glyph: '⚙', label: '设置' },
];

const playerStageRef = ref<HTMLDivElement | null>(null);
const isFullscreen = ref(false);
const screenLocked = ref(false);
const miniMode = ref(false);
const toastMsg = ref('');
const health = reactive({ ok: false, ffmpegOk: false, ffmpegVersion: '', relayRunning: false, relayPort: 46521, coverToken: '' });
const coverProxy = reactive({ baseUrl: '', token: '' });
const failedCovers = reactive(new Set<string>());
const theaterLoading = ref(false);
const rankLoading = ref(false);
const cloudLoading = ref(false);
const relayInfo = reactive({ running: false, port: 46521, host: '', hosts: [] as string[] });
const relayPort = ref(46521);
const relayToken = ref(
  Array.from(crypto.getRandomValues(new Uint8Array(8)), (b) => b.toString(16).padStart(2, '0')).join(''),
);

const updateStatus = reactive({
  status: 'latest' as 'checking' | 'available' | 'latest' | 'downloading' | 'ready' | 'error',
  message: '',
  progress: 0,
  update: undefined as { versionCode: number; versionName: string; notes: string; size: number } | undefined,
});
const showUpdateModal = ref(false);
const promptedUpdateCode = ref(0);
const manualCheckPending = ref(false);

const account = reactive({ signedIn: false, nickname: '' });
const showLoginModal = ref(false);
const loginTab = ref<'sms' | 'qr'>('sms');
const countryCodeOptions = [
  { code: '86', name: '中国大陆' },
  { code: '852', name: '中国香港' },
  { code: '853', name: '中国澳门' },
  { code: '886', name: '中国台湾' },
  { code: '65', name: '新加坡' },
  { code: '60', name: '马来西亚' },
  { code: '81', name: '日本' },
  { code: '82', name: '韩国' },
  { code: '1', name: '美国/加拿大' },
  { code: '44', name: '英国' },
  { code: '61', name: '澳大利亚' },
];
const smsCountry = ref('86');
const qrImg = ref('');
const qrLoading = ref(false);
const smsPhone = ref('');
const smsCode = ref('');
const smsSending = ref(false);
const smsVerifying = ref(false);
const smsCooldown = ref(0);
const loginHint = ref('');
const loginHintTone = ref<'info' | 'success' | 'error'>('info');
let qrTimer: number | null = null;

// 随心看与播放器状态
const feedSources: Array<{ id: 'recommend' | 'real-drama' | 'comic-drama'; label: string }> = [
  { id: 'recommend', label: '精选推荐' },
  { id: 'real-drama', label: '真人短剧' },
  { id: 'comic-drama', label: '精品漫剧' },
];
const feedSource = ref<'recommend' | 'real-drama' | 'comic-drama'>('recommend');
const feedItems = ref<SeriesItem[]>([]);
const feedIndex = ref(-1);

const currentSeries = ref<SeriesItem | null>(null);
const currentEpisodes = ref<string[]>([]);
const episodeIndex = ref(0);
const pendingSeekMs = ref(0);
const resuming = ref(false);
const playSession = ref<OpenedPlaySession | null>(null);
const playerLoadingMsg = ref('');
const relatedWorks = ref<RelatedWorkItem[]>([]);
const nextUpcomingSeason = ref<RelatedWorkItem | null>(null);
const commentsList = ref<CommentItem[]>([]);
const reviewsList = ref<CommentItem[]>([]);
const seriesRating = ref(0);
const seriesRatingCount = ref(0);
const danmakuItems = ref<DanmakuItem[]>([]);
const danmakuEnabled = ref(true);
const casLevel = ref<CasLevel>('off');
const audioLevel = ref<AudioBoostLevel>('off');
const allowDirectHevc = ref(detectDirectHevcSupport());
const preferredMaxQuality = ref(1080);
let fallbackAttemptedEpKey = '';
let seriesRequestSeq = 0;
let playRequestSeq = 0;

// 剧场筛选与搜索
const theaterMode = ref<'discovery' | 'search'>('discovery');
const searchText = ref('');
const searchKeyword = ref('');
const searchPage = ref(1);
const searchItems = ref<SeriesItem[]>([]);
const searchHasMore = ref(false);
const suggestions = ref<string[]>([]);
const discoveryParams = reactive<Record<string, string>>({});
const discoveryGroups = ref<Array<{ type: string; label: string; options: Array<{ id: string; label: string }> }>>([]);
const discoveryItems = ref<SeriesItem[]>([]);
const discoveryNext = ref<{ offset: number; session: string; page: number } | null>(null);

// 榜单
const rankBoards: Array<{ id: 'ALL' | 'REAL' | 'COMIC' | 'AI'; label: string }> = [
  { id: 'ALL', label: '综合榜' },
  { id: 'REAL', label: '真人榜' },
  { id: 'COMIC', label: '漫剧榜' },
  { id: 'AI', label: 'AI 榜' },
];
const rankBoard = ref<'ALL' | 'REAL' | 'COMIC' | 'AI'>('ALL');
const rankItems = ref<SeriesItem[]>([]);
const rankTopics = ref<string[]>([]);
const rankTopic = ref('');
const rankPositions = ref<Record<string, { rank: number | null; heat: string; metrics: string }>>({});

// 云端与本地扩展
const cloudFavorites = ref<SeriesItem[]>([]);
const cloudHistory = ref<HistoryRecord[]>([]);
const cloudReservations = ref<CloudReservationItem[]>([]);
const optimisticReservations = reactive(new Map<string, CloudReservationItem>());
const recentUnreservedUntil = new Map<string, number>();
const reservationsHasMore = ref(false);
const localFavorites = ref<SeriesItem[]>([]);
const localHistory = ref<HistoryRecord[]>([]);
const bookmarks = ref<BookmarkRecord[]>([]);
const hiddenList = ref<SeriesItem[]>([]);
const overridesMap = ref<Record<string, SeriesOverrideConfig>>({});
const tvConsoleUrl = ref('');

const producerModal = reactive({ visible: false, name: '', works: [] as SeriesItem[] });

const updatePillText = computed(() => {
  if (updateStatus.status === 'available' && updateStatus.update) return `发现新版 v${updateStatus.update.versionName}`;
  if (updateStatus.status === 'downloading') return `下载中 ${updateStatus.progress}%`;
  return `v${appVersion} · 检查更新`;
});

const activeFavorites = computed(() =>
  (account.signedIn ? cloudFavorites.value : localFavorites.value).filter(s => !hiddenIds.value.has(s.id)));
const reservedIds = computed(() => {
  const set = new Set<string>();
  if (!account.signedIn) return set;
  for (const r of cloudReservations.value) {
    const k1 = normalizeReservationId(r.series.id);
    if (k1) set.add(k1);
    const k2 = normalizeReservationId(r.itemId ?? '');
    if (k2) set.add(k2);
  }
  for (const [k, r] of optimisticReservations.entries()) {
    if (k) set.add(k);
    const k1 = normalizeReservationId(r.series.id);
    if (k1) set.add(k1);
  }
  return set;
});
function isSeriesReserved(seriesId: string): boolean {
  const key = normalizeReservationId(seriesId);
  return Boolean(key && reservedIds.value.has(key));
}
function mergeCloudReservations(rows: CloudReservationItem[]): CloudReservationItem[] {
  const now = Date.now();
  for (const [k, until] of recentUnreservedUntil.entries()) {
    if (until <= now) recentUnreservedUntil.delete(k);
  }
  const returnedKeys = new Set<string>();
  for (const row of rows) {
    const k1 = normalizeReservationId(row.series.id);
    const k2 = normalizeReservationId(row.itemId ?? '');
    if (k1) returnedKeys.add(k1);
    if (k2) returnedKeys.add(k2);
  }
  for (const k of Array.from(optimisticReservations.keys())) {
    if (returnedKeys.has(k)) optimisticReservations.delete(k);
  }
  for (const k of Array.from(recentUnreservedUntil.keys())) {
    if (!returnedKeys.has(k)) recentUnreservedUntil.delete(k);
  }
  const filteredServer = rows.filter((row) => {
    const k1 = normalizeReservationId(row.series.id);
    const k2 = normalizeReservationId(row.itemId ?? '');
    return !(k1 && (recentUnreservedUntil.get(k1) ?? 0) > now) && !(k2 && (recentUnreservedUntil.get(k2) ?? 0) > now);
  });
  const merged: CloudReservationItem[] = [];
  const seen = new Set<string>();
  for (const row of filteredServer) {
    const key = normalizeReservationId(row.series.id);
    if (!key || seen.has(key)) continue;
    seen.add(key);
    merged.push(row);
  }
  for (const [key, row] of optimisticReservations.entries()) {
    if (!key || seen.has(key) || (recentUnreservedUntil.get(key) ?? 0) > now) continue;
    seen.add(key);
    merged.unshift(row);
  }
  return merged;
}
const activeHistory = computed(() =>
  mergeHistory(cloudHistory.value, localHistory.value, hiddenIds.value, account.signedIn));
const isCurrentFavorite = computed(() =>
  Boolean(currentSeries.value && activeFavorites.value.some((f) => f.id === currentSeries.value?.id)),
);
const activeOverride = computed<SeriesOverrideConfig>(() =>
  currentSeries.value ? overridesMap.value[currentSeries.value.id] ?? {} : {},
);
const filteredRankItems = computed(() =>
  rankTopic.value ? rankItems.value.filter((i) => i.tags.includes(rankTopic.value)) : rankItems.value,
);

function notifyToast(msg: string) {
  msg = msg.replace(/https?:\/\/\S+/gi, '[地址]').replace(/(token|cookie|authorization)[=:]\S+/gi, '[已隐藏]');
  toastMsg.value = msg;
  window.setTimeout(() => {
    if (toastMsg.value === msg) toastMsg.value = '';
  }, 2600);
}

function closeOverlay(ev: KeyboardEvent) {
  if (ev.key !== 'Escape') return;
  if (producerModal.visible) producerModal.visible = false;
  else if (showUpdateModal.value) showUpdateModal.value = false;
  else if (showLoginModal.value) showLoginModal.value = false;
  else clearSuggestions();
}
function reportError(event: Event) { notifyToast(message((event as CustomEvent).detail)); }
function winMin() { window.hongguoDesktop?.windowMinimize(); }
function winMax() { window.hongguoDesktop?.windowToggleMaximize(); }
function winClose() { window.hongguoDesktop?.windowClose(); }
async function toggleMini() {
  if (!window.hongguoDesktop) return;
  miniMode.value = await window.hongguoDesktop.toggleAlwaysOnTop();
}

function onUpdatePillClick() {
  if (updateStatus.status === 'available' || updateStatus.status === 'downloading') {
    showUpdateModal.value = true;
  } else {
    checkUpdateManual();
  }
}

function checkUpdateManual() {
  manualCheckPending.value = true;
  window.hongguoDesktop?.checkUpdate(true);
}

function installNow() {
  if ((updateStatus.status === 'available' || updateStatus.status === 'error') && updateStatus.update) window.hongguoDesktop?.installUpdate();
}

function selectNav(id: NavKey) {
  nav.value = id;
  if (id === 'theater' && !discoveryItems.value.length) void loadDiscovery(true);
  if (id === 'ranking' && !rankItems.value.length) void loadRanking(rankBoard.value);
  if (['favorites', 'history', 'reservations', 'extras', 'profile'].includes(id)) void refreshAllAccountAndExtras(false);
}

function coverSrc(rawUrl?: string): string {
  if (!rawUrl || failedCovers.has(rawUrl)) return '';
  return resolveCoverUrl(rawUrl, coverProxy.baseUrl, coverProxy.token);
}

function onCoverError(rawUrl?: string) {
  if (rawUrl) failedCovers.add(rawUrl);
}

function formatProgressTime(ms: number): string {
  const sec = Math.max(0, Math.floor((ms || 0) / 1000));
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function formatHistoryTime(ts: number): string {
  if (!ts || ts <= 0) return '最近观看';
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec < 60) return '刚刚';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)} 分钟前`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)} 小时前`;
  const d = new Date(ts);
  return `${d.getMonth() + 1}-${String(d.getDate()).padStart(2, '0')} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}

function hasLocalHistory(seriesId: string): boolean {
  return localHistory.value.some(h => h.series.id === seriesId);
}

function onFullscreenChange() {
  isFullscreen.value = document.fullscreenElement === playerStageRef.value;
}

function togglePlayerFullscreen() {
  const el = playerStageRef.value;
  if (!el) return;
  if (!document.fullscreenElement) void el.requestFullscreen();
  else void document.exitFullscreen();
}

const busy = reactive(new Set<string>());
const hiddenIds = computed(() => new Set(hiddenList.value.map(s => s.id)));
const openFailed = ref(false);
const opening = ref(false);
const relatedError = ref('');
const bridgeFailed = ref(false);
let feedSeq = 0, feedMore = true, feedLoading = false;
let lastPosition = 0;
let intended: SeriesItem | null = null;
let intendedIndex = 0;

function message(err: unknown) {
  return err instanceof Error ? err.message.replace(/https?:\/\/\S+/gi, '[地址]') : '请求失败，请重试';
}

async function loadFeed(reset = false) {
  if (!reset && (feedLoading || !feedMore)) return;
  const seq = ++feedSeq;
  const source = feedSource.value;
  feedLoading = true;
  if (reset) {
    feedItems.value = [];
    feedIndex.value = -1;
    feedMore = true;
    openFailed.value = false;
  }
  const next = feedIndex.value + 1;
  try {
    // 连续空页或重复页最多追三次，保留下一页入口。
    for (let i = 0; i < 3 && feedMore; i++) {
      const res = await bridgeApi.getFeed(source, reset && !i);
      if (seq !== feedSeq || nav.value !== 'feed') return;
      feedMore = res.hasMore;
      feedItems.value = mergeSeries(feedItems.value, res.items, hiddenIds.value);
      const item = feedItems.value[next];
      if (item) {
        feedIndex.value = next;
        void openSeries(item, 0, 0);
        return;
      }
    }
    throw new Error(feedMore ? '暂未找到新作品，请继续翻页' : '没有更多推荐');
  } catch (err) {
    if (seq !== feedSeq) return;
    if (playSession.value) notifyToast(message(err));
    else {
      playerLoadingMsg.value = message(err);
      openFailed.value = true;
      intended = null;
    }
  } finally {
    if (seq === feedSeq) feedLoading = false;
  }
}

function switchFeedSource(src: typeof feedSource.value) {
  if (feedLoading && feedSource.value === src) return;
  feedSource.value = src;
  void loadFeed(true);
}

function stepFeed(delta: number) {
  const next = feedIndex.value + delta;
  if (next < 0 || feedLoading) return;
  if (next < feedItems.value.length) {
    feedIndex.value = next;
    void openSeries(feedItems.value[next], 0, 0);
  } else if (feedMore) void loadFeed(false);
  else notifyToast('没有更多推荐');
}

function upsertLocalHistoryMemory(series: SeriesItem, epId: string, epIdx: number, posMs: number) {
  const updatedAt = Date.now();
  const next = localHistory.value.filter(h => h.series.id !== series.id);
  next.unshift({ series, episodeId: epId, episodeIndex: epIdx, positionMs: posMs, updatedAt, source: 'local' });
  localHistory.value = next;
}

function flushCurrentProgress() {
  const series = currentSeries.value, session = playSession.value;
  const epId = currentEpisodes.value[episodeIndex.value];
  if (!series || !session || !epId || lastPosition <= 0) return;
  upsertLocalHistoryMemory(series, epId, episodeIndex.value, lastPosition);
  void bridgeApi.uploadProgress(series, epId, episodeIndex.value, lastPosition, session.durationMs ?? 0, currentEpisodes.value.length)
    .catch(() => undefined);
}

function retire(session: OpenedPlaySession | null) {
  if (session) void bridgeApi.closePlay(session.streamId).catch(() => undefined);
}

function clearEpisode() {
  flushCurrentProgress();
  playRequestSeq++;
  retire(playSession.value);
  playSession.value = null;
  commentsList.value = [];
  reviewsList.value = [];
  seriesRating.value = 0;
  seriesRatingCount.value = 0;
  resetDanmaku();
  opening.value = false;
  fallbackAttemptedEpKey = '';
  lastProgressSyncAt = 0;
}

function invalidateSeries() {
  screenLocked.value = false;
  ++feedSeq;
  feedLoading = false;
  ++seriesRequestSeq;
  clearEpisode();
  currentSeries.value = null;
  currentEpisodes.value = [];
  episodeIndex.value = 0;
  relatedWorks.value = [];
  nextUpcomingSeason.value = null;
  relatedError.value = '';
  producerModal.visible = false;
  openFailed.value = false;
}

watch(nav, (page, previous) => {
  if (previous === 'feed') {
    if (document.fullscreenElement) void document.exitFullscreen();
    invalidateSeries();
  }
  clearSuggestions();
  if (page === 'feed') queueMicrotask(() => {
    if (nav.value === 'feed' && !currentSeries.value && !opening.value && !feedLoading) retryOpen();
  });
}, { flush: 'sync' });

function retryOpen() {
  if (intended) void openSeries(intended, intendedIndex, lastPosition);
  else void loadFeed(true);
}

async function openSeries(series: SeriesItem, epIdx?: number, seekMs?: number) {
  if (hiddenIds.value.has(series.id)) return notifyToast('此剧已隐藏');
  let targetEp = epIdx ?? 0;
  let targetSeek = seekMs ?? 0;
  let autoResumed = false;
  if (epIdx === undefined && seekMs === undefined) {
    const hist = activeHistory.value.find(h => h.series.id === series.id);
    if (hist && (hist.episodeIndex > 0 || hist.positionMs > 3000)) {
      targetEp = hist.episodeIndex;
      targetSeek = hist.positionMs;
      autoResumed = true;
    }
  }
  nav.value = 'feed';
  invalidateSeries();
  const seq = seriesRequestSeq;
  intended = series;
  intendedIndex = targetEp;
  lastPosition = targetSeek;
  opening.value = true;
  playerLoadingMsg.value = '正在获取《' + series.title + '》剧集列表…';
  try {
    const detail = await bridgeApi.getDetail(series.id);
    if (seq !== seriesRequestSeq) return;
    if (detail.series.id !== series.id || !detail.episodes.length) throw new Error('未取得匹配的可播放剧集');
    currentSeries.value = detail.series;
    currentEpisodes.value = detail.episodes;
    const boundedEp = Math.max(0, Math.min(targetEp, detail.episodes.length - 1));
    if (autoResumed) notifyToast(`已自动续播至第 ${boundedEp + 1} 集`);
    void playEpisode(boundedEp, targetSeek);
    void loadRelated();
  } catch (err) {
    if (seq !== seriesRequestSeq) return;
    opening.value = false;
    openFailed.value = true;
    playerLoadingMsg.value = message(err);
  }
}

let relatedSeq = 0;
async function loadRelated() {
  const id = currentSeries.value?.id;
  if (!id) return;
  const seq = seriesRequestSeq, request = ++relatedSeq;
  relatedError.value = '';
  try {
    const res = await bridgeApi.getRelated(id);
    if (seq !== seriesRequestSeq || request !== relatedSeq || res.seriesId !== id) return;
    const visible = visibleRelated(res.related, res.nextUpcomingSeason, hiddenIds.value);
    relatedWorks.value = visible.rows;
    nextUpcomingSeason.value = visible.next;
  } catch (err) {
    if (seq === seriesRequestSeq && request === relatedSeq) relatedError.value = message(err);
  }
}

function detectDirectHevcSupport(): boolean {
  try {
    const v = document.createElement('video');
    return v.canPlayType('video/mp4; codecs="hvc1.1.6.L93.B0"') !== '' ||
      v.canPlayType('video/mp4; codecs="hev1.1.6.L93.B0"') !== '';
  } catch {
    return false;
  }
}

const failedProfiles = new Set<string>();
const failedTierUrls = reactive(new Set<string>());
const avoidVvcSeriesIds = reactive(new Set<string>());
let activeEpisodeKey = '';

function isVvcCodec(codec?: string): boolean {
  return /^(vvc|bvc2|bytevc2|vvc1|vvi1)$/i.test((codec || '').trim());
}

function pickNextCompatibleTier(tiers: RenditionTier[], excludeUrls: Set<string>, excludeActiveUrl?: string): RenditionTier | undefined {
  return [...tiers]
    .filter(t => t.url && t.url !== excludeActiveUrl && !excludeUrls.has(t.url))
    .sort((a, b) => {
      const aVvc = isVvcCodec(a.codec) ? 1 : 0;
      const bVvc = isVvcCodec(b.codec) ? 1 : 0;
      if (aVvc !== bVvc) return aVvc - bVvc;
      if (b.quality !== a.quality) return b.quality - a.quality;
      if (a.requiresTranscode !== b.requiresTranscode) return Number(a.requiresTranscode) - Number(b.requiresTranscode);
      return b.bitrate - a.bitrate;
    })[0];
}

const hasAlternativeTier = computed(() => {
  const session = playSession.value;
  if (!session) return false;
  return Boolean(pickNextCompatibleTier(session.tiers, failedTierUrls, session.activeTier?.url));
});

function hevcTracks(session: OpenedPlaySession) {
  return session.tracks.filter(t => /^(hvc1|hev1|hevc|h265|bytevc1)$/i.test(t.fourcc));
}

// 同集换源时保留旧流，只有已验证归属的替代流才能接管。
async function playEpisode(idx: number, seekMs = 0, tier?: RenditionTier, force = false) {
  const series = currentSeries.value;
  const episodeId = currentEpisodes.value[idx];
  if (!series || !episodeId || hiddenIds.value.has(series.id)) return;
  if (episodeId !== activeEpisodeKey) {
    failedTierUrls.clear();
    activeEpisodeKey = episodeId;
  }
  const previous = playSession.value;
  const replacing = previous?.episodeId === episodeId && idx === episodeIndex.value;
  if (!replacing) {
    clearEpisode();
    lastPosition = seekMs;
    episodeIndex.value = intendedIndex = idx;
  }
  const seq = ++playRequestSeq, owner = seriesRequestSeq;
  const current = () => seq === playRequestSeq && owner === seriesRequestSeq &&
    currentSeries.value?.id === series.id && currentEpisodes.value[episodeIndex.value] === episodeId;
  opening.value = true;
  openFailed.value = false;
  playerLoadingMsg.value = '正在协商第 ' + (idx + 1) + ' 集播放流…';
  const request = {
    episodeId,
    maxQuality: tier?.quality || preferredMaxQuality.value,
    exactUrl: tier?.url,
    codec: tier?.codec,
    bitrate: tier?.bitrate,
    forceTranscode: force,
    allowDirectHevc: !force && allowDirectHevc.value,
    avoidVvc: !tier && avoidVvcSeriesIds.has(series.id),
    nextEpisodeIds: currentEpisodes.value.slice(idx + 1, idx + 3),
  };
  try {
    const opened = await bridgeApi.openPlay(request).catch(err => {
      if (!current() || !(err instanceof BridgeError) || err.failure.code !== 'SOURCE_EXPIRED') throw err;
      return bridgeApi.openPlay({ ...request, exactUrl: undefined });
    });
    if (!current() || opened.episodeId !== episodeId) {
      retire(opened);
      if (current()) throw new Error('播放流与选集不匹配');
      return;
    }
    if (!force && opened.mode === 'direct' && hevcTracks(opened).some(t =>
      failedProfiles.has(t.codecs || t.fourcc) || (t.codecs && !document.createElement('video').canPlayType('video/mp4; codecs="' + t.codecs + '"')))) {
      retire(opened);
      void playEpisode(idx, lastPosition, opened.activeTier, true);
      return;
    }
    resuming.value = replacing || lastPosition > 0;
    pendingSeekMs.value = lastPosition;
    playSession.value = opened;
    if (replacing) retire(previous);
    playerLoadingMsg.value = '';
    void loadCommentsAndDanmaku();
  } catch (err) {
    if (!current()) return;
    if (replacing) notifyToast('换源失败，已保留原播放流。' + message(err));
    else {
      openFailed.value = true;
      playerLoadingMsg.value = message(err);
    }
  } finally {
    if (current()) opening.value = false;
  }
}

function ownsStream(id: string) {
  const session = playSession.value;
  return session?.streamId === id && session.episodeId === currentEpisodes.value[episodeIndex.value];
}

function onTheatrePlaybackError(pos: number, id: string, _detail?: string) {
  const session = playSession.value;
  if (!session || !ownsStream(id)) return;
  if (!session.transcoded) {
    for (const track of hevcTracks(session)) failedProfiles.add(track.codecs || track.fourcc);
    if (fallbackAttemptedEpKey !== session.episodeId) {
      fallbackAttemptedEpKey = session.episodeId;
      lastPosition = pos;
      notifyToast('直出解码异常，正在切换兼容转码…');
      void playEpisode(episodeIndex.value, pos, session.activeTier, true);
      return;
    }
  }
  const activeUrl = session.activeTier?.url;
  if (activeUrl) failedTierUrls.add(activeUrl);
  if (currentSeries.value && (isVvcCodec(session.activeTier?.codec) || isVvcCodec(session.sourceCodec))) {
    avoidVvcSeriesIds.add(currentSeries.value.id);
  }
  const nextTier = pickNextCompatibleTier(session.tiers, failedTierUrls, activeUrl);
  if (!nextTier) return;
  lastPosition = pos;
  notifyToast(`当前片源解码异常，已自动切换至 ${nextTier.label}`);
  void playEpisode(episodeIndex.value, pos, nextTier, nextTier.requiresTranscode);
}

function switchNextCompatibleTier() {
  const session = playSession.value;
  if (!session || opening.value) return;
  const activeUrl = session.activeTier?.url;
  if (activeUrl) failedTierUrls.add(activeUrl);
  const nextTier = pickNextCompatibleTier(session.tiers, failedTierUrls, activeUrl);
  if (!nextTier) {
    notifyToast('暂无更多可切换的兼容片源');
    return;
  }
  void playEpisode(episodeIndex.value, lastPosition, nextTier, nextTier.requiresTranscode);
}

function onTheatreRetry(force: boolean, id: string) {
  if (!ownsStream(id) || opening.value) return;
  void playEpisode(episodeIndex.value, lastPosition, playSession.value?.activeTier, force);
}

function switchQualityTier(tier: RenditionTier) {
  if (opening.value || !playSession.value?.tiers.includes(tier)) return;
  if (tier.url === playSession.value.activeTier?.url) return;
  if (tier.quality > 0) preferredMaxQuality.value = tier.quality;
  notifyToast(`正在切换清晰度：${tier.label}…`);
  void playEpisode(episodeIndex.value, lastPosition, tier);
}

function onEpisodeEnded(id: string) {
  if (!ownsStream(id) || opening.value) return;
  if (episodeIndex.value + 1 < currentEpisodes.value.length) {
    void playEpisode(episodeIndex.value + 1);
  } else {
    notifyToast(`《${currentSeries.value?.title ?? '本剧'}》共 ${currentEpisodes.value.length} 集已全部播完`);
  }
}

let lastProgressSyncAt = 0;
function onPlayProgress(posMs: number, durMs: number, id: string) {
  if (!currentSeries.value || !ownsStream(id)) return;
  lastPosition = posMs;
  void loadDanmakuWindow();
  if (Date.now() - lastProgressSyncAt < 8000) return;
  lastProgressSyncAt = Date.now();
  const epId = currentEpisodes.value[episodeIndex.value];
  if (epId) upsertLocalHistoryMemory(currentSeries.value, epId, episodeIndex.value, posMs);
  void bridgeApi.uploadProgress(currentSeries.value, epId, episodeIndex.value,
    posMs, durMs, currentEpisodes.value.length).catch(() => undefined);
}

let windowSeq = 0, nextMs = 0, cursor = '', loadingWindow = false;
function resetDanmaku() {
  windowSeq++;
  bridgeApi.cancel('/api/danmaku');
  nextMs = 0;
  cursor = '';
  loadingWindow = false;
  danmakuItems.value = [];
}

async function loadDanmakuWindow() {
  const session = playSession.value, series = currentSeries.value;
  const end = Math.min(7200000, session?.durationMs && session.durationMs > 0 ? session.durationMs : 600000);
  if (!danmakuEnabled.value || !session || !series || loadingWindow || nextMs >= end || nextMs > lastPosition + 10000) return;
  const seq = windowSeq;
  loadingWindow = true;
  try {
    const res = await bridgeApi.getDanmaku(series.id, session.episodeId, nextMs, end, cursor);
    if (seq !== windowSeq || !ownsStream(session.streamId) || !danmakuEnabled.value) return;
    const seen = new Set(danmakuItems.value.map(d => d.id));
    danmakuItems.value.push(...res.items.filter(d => !seen.has(d.id)));
    cursor = res.hasMore ? res.nextCursor : '';
    nextMs = res.nextMS > nextMs ? res.nextMS : end;
  } catch (err) {
    if (seq === windowSeq) {
      nextMs = Infinity;
      notifyToast('弹幕加载失败，可刷新评论重试');
    }
  } finally {
    if (seq === windowSeq) loadingWindow = false;
  }
}

watch(danmakuEnabled, () => { resetDanmaku(); void loadDanmakuWindow(); });
async function loadCommentsAndDanmaku() {
  const session = playSession.value, series = currentSeries.value;
  if (!session || !series) return;
  resetDanmaku();
  void loadDanmakuWindow();
  try {
    const res = await bridgeApi.getComments(series.id, session.episodeId);
    if (ownsStream(session.streamId)) {
      commentsList.value = res.comments?.items ?? [];
      reviewsList.value = res.reviews?.items ?? [];
      seriesRating.value = res.rating ?? 0;
      seriesRatingCount.value = res.ratingCount ?? 0;
    }
  } catch (err) {
    if (ownsStream(session.streamId) && (err as Error).name !== 'AbortError') notifyToast('评论加载失败');
  }
}

let suggestTimer = 0, searchSeq = 0, discoverySeq = 0, rankSeq = 0;
let searching = false, discovering = false;
function clearSuggestions() {
  clearTimeout(suggestTimer);
  bridgeApi.cancel('/api/suggest');
  suggestions.value = [];
}
function onSearchInput() {
  clearSuggestions();
  const kw = searchText.value.trim();
  if (kw) suggestTimer = window.setTimeout(() => {
    void bridgeApi.suggest(kw).then(res => {
      if (searchText.value.trim() === kw) suggestions.value = res.items.slice(0, 8);
    }).catch(() => undefined);
  }, 180);
}

async function runSearch(kw: string, page: number) {
  const q = kw.trim().slice(0, 80);
  if (!q || (searching && (page > 1 || q === searchKeyword.value))) return;
  const seq = ++searchSeq;
  clearSuggestions();
  searching = true;
  theaterLoading.value = true;
  searchText.value = searchKeyword.value = q;
  nav.value = 'theater';
  theaterMode.value = 'search';
  if (page === 1) { searchItems.value = []; searchHasMore.value = false; }
  try {
    const res = await bridgeApi.search(q, page);
    if (seq !== searchSeq) return;
    searchPage.value = page;
    searchItems.value = mergeSeries(searchItems.value, res.items, hiddenIds.value);
    searchHasMore.value = res.hasMore && page < 100;
  } catch (err) {
    if (seq === searchSeq) notifyToast(message(err) + '，点击搜索刷新首页');
  } finally {
    if (seq === searchSeq) {
      searching = false;
      theaterLoading.value = false;
    }
  }
}

async function loadDiscovery(reset: boolean) {
  if (!reset && (discovering || !discoveryNext.value)) return;
  const seq = ++discoverySeq;
  discovering = true;
  theaterLoading.value = true;
  if (reset) { discoveryItems.value = []; discoveryNext.value = null; }
  try {
    const res = await bridgeApi.getDiscovery({ ...discoveryParams, ...discoveryNext.value });
    if (seq !== discoverySeq) return;
    if (res.groups.length) discoveryGroups.value = res.groups;
    discoveryItems.value = mergeSeries(discoveryItems.value, res.items, hiddenIds.value);
    discoveryNext.value = res.nextCursor;
  } catch (err) {
    if (seq === discoverySeq) notifyToast(message(err));
  } finally {
    if (seq === discoverySeq) {
      discovering = false;
      theaterLoading.value = false;
    }
  }
}

function chooseDiscoveryFilter(type: string, id: string) {
  if (type === 'genre') {
    Object.keys(discoveryParams).forEach((k) => delete discoveryParams[k]);
  }
  if (discoveryParams[type] === id) delete discoveryParams[type];
  else discoveryParams[type] = id;
  void loadDiscovery(true);
}

async function loadRanking(board: 'ALL' | 'REAL' | 'COMIC' | 'AI') {
  rankBoard.value = board;
  rankTopic.value = '';
  const seq = ++rankSeq;
  rankLoading.value = true;
  rankTopics.value = [];
  rankItems.value = [];
  const res = await bridgeApi.getRanking(board).catch(err => {
    if (seq === rankSeq) notifyToast(message(err));
  });
  if (seq === rankSeq) rankLoading.value = false;
  if (!res || seq !== rankSeq) return;
  rankItems.value = mergeSeries([], res.items, hiddenIds.value);
  rankTopics.value = res.topics;
  rankPositions.value = res.positions;
}

let accountSeq = 0, onlineOffset = 0, pendingOffset = 0, lastAccountSyncAt = 0;
const saveQueues = new Map<string, Promise<void>>();
let overrideRevision = 0;
async function refreshAllAccountAndExtras(force = true) {
  if (!force && lastAccountSyncAt > 0 && Date.now() - lastAccountSyncAt < 15000) return;
  const seq = ++accountSeq, revision = overrideRevision;
  cloudLoading.value = true;
  try {
    const [st, ex] = await Promise.all([bridgeApi.accountStatus(), bridgeApi.getExtrasState()]);
    if (seq !== accountSeq) return;
    account.signedIn = st.signedIn;
    account.nickname = st.profile?.nickname ?? '';
    localFavorites.value = ex.localFavorites;
    localHistory.value = ex.localHistory;
    bookmarks.value = ex.bookmarks;
    hiddenList.value = ex.hidden;
    if (revision === overrideRevision && !saveQueues.size) overridesMap.value = ex.overrides;
    tvConsoleUrl.value = ex.tvConsoleUrl;
    if (!st.signedIn) {
      cloudFavorites.value = [];
      cloudHistory.value = [];
      cloudReservations.value = [];
      optimisticReservations.clear();
      recentUnreservedUntil.clear();
      reservationsHasMore.value = false;
      lastAccountSyncAt = Date.now();
      return;
    }
    const cloud = await bridgeApi.getCloud();
    if (seq !== accountSeq) return;
    if (cloud.partial) notifyToast('部分云端数据未同步，请稍后刷新');
    if (cloud.favoritesOk !== false) cloudFavorites.value = cloud.favorites;
    if (cloud.historyOk !== false) cloudHistory.value = cloud.history;
    if (cloud.onlineReservationsOk !== false || cloud.pendingReservationsOk !== false) {
      cloudReservations.value = mergeCloudReservations(cloud.reservations);
      onlineOffset = cloud.onlineOffset;
      pendingOffset = cloud.pendingOffset;
      reservationsHasMore.value = cloud.reservationsHasMore;
    }
    lastAccountSyncAt = Date.now();
  } catch (err) {
    if (seq === accountSeq) notifyToast(message(err));
  } finally {
    if (seq === accountSeq) cloudLoading.value = false;
  }
}

async function logoutAccount() {
  await guarded('logout', async () => {
    await bridgeApi.logout();
    lastAccountSyncAt = 0;
    await refreshAllAccountAndExtras(true);
    notifyToast('已退出红果账号');
  });
}

function removeFavoriteItem(series: SeriesItem) {
  void guarded('favorite:' + series.id, async () => {
    const res = await bridgeApi.toggleFavorite(series, false);
    if (account.signedIn) {
      if (res.confirmed && res.favorites) cloudFavorites.value = res.favorites;
      else cloudFavorites.value = cloudFavorites.value.filter(f => f.id !== series.id);
    } else {
      localFavorites.value = localFavorites.value.filter(f => f.id !== series.id);
    }
    notifyToast(`已取消收藏《${series.title}》`);
  });
}

function deleteHistoryItem(seriesId: string) {
  void guarded('history:' + seriesId, async () => {
    await bridgeApi.removeLocalHistory(seriesId);
    localHistory.value = localHistory.value.filter(h => h.series.id !== seriesId);
    notifyToast('已删除该条本机观看记录');
  });
}

function clearLocalHistoryItems() {
  void guarded('history:clear', async () => {
    await bridgeApi.clearLocalHistory();
    localHistory.value = [];
    notifyToast('已清空本机观看历史');
  });
}

async function guarded(key: string, action: () => Promise<void>) {
  if (busy.has(key)) return;
  busy.add(key);
  try { await action(); }
  catch (err) { notifyToast(message(err)); }
  finally { busy.delete(key); }
}

function toggleCurrentFavorite(id: string) {
  const series = currentSeries.value, add = !isCurrentFavorite.value;
  if (!series || series.id !== id || hiddenIds.value.has(id)) return;
  void guarded('favorite:' + id, async () => {
    const res = await bridgeApi.toggleFavorite(series, add);
    if (account.signedIn) {
      if (res.confirmed && res.favorites) {
        cloudFavorites.value = res.favorites;
      } else if (add) {
        cloudFavorites.value = mergeSeries([series], cloudFavorites.value, new Set());
      } else {
        cloudFavorites.value = cloudFavorites.value.filter(f => f.id !== id);
      }
    } else {
      if (add) localFavorites.value = mergeSeries([series], localFavorites.value, new Set());
      else localFavorites.value = localFavorites.value.filter(f => f.id !== id);
    }
    if (currentSeries.value?.id === id) notifyToast(add ? '已加入追剧' : '已取消追剧');
  });
}

async function openProducerForCurrent(id: string) {
  const seq = seriesRequestSeq;
  if (id !== currentSeries.value?.id) return;
  const res = await bridgeApi.getProducer(id);
  if (seq !== seriesRequestSeq) return;
  producerModal.name = res.producer?.name ?? '未知出品方';
  producerModal.works = res.works;
  producerModal.visible = true;
}

function hideCurrentSeries(id: string) {
  const series = currentSeries.value, seq = seriesRequestSeq;
  if (!series || series.id !== id) return;
  void guarded('hide:' + id, async () => {
    await bridgeApi.hideSeries(series);
    hiddenList.value = mergeSeries(hiddenList.value, [series], new Set());
    for (const list of [discoveryItems, searchItems, rankItems]) list.value = list.value.filter(s => s.id !== id);
    const at = feedItems.value.findIndex(s => s.id === id);
    if (at >= 0) {
      feedItems.value.splice(at, 1);
      if (at <= feedIndex.value) feedIndex.value--;
    }
    if (seq !== seriesRequestSeq) {
      relatedWorks.value = relatedWorks.value.filter(w => w.series.id !== id);
      if (nextUpcomingSeason.value?.series.id === id) nextUpcomingSeason.value = null;
      return;
    }
    invalidateSeries();
    intended = null;
    notifyToast('已隐藏此剧，可在「书签」页面恢复');
    if (!feedMore && feedIndex.value + 1 >= feedItems.value.length) void loadFeed(true);
    else stepFeed(1);
  });
}

// 先合并局部设置，再按剧串行提交，不从异步完成时的选中项取 ID。
function saveCurrentOverride(o: SeriesOverrideConfig, id: string) {
  if (currentSeries.value?.id !== id) return;
  const merged = { ...overridesMap.value[id], ...o };
  overridesMap.value[id] = merged;
  overrideRevision++;
  const task: Promise<void> = (saveQueues.get(id) ?? Promise.resolve()).then(async () => {
    await bridgeApi.saveSeriesOverride(id, merged);
  }).catch(err => notifyToast(message(err))).finally(() => {
    if (saveQueues.get(id) === task) saveQueues.delete(id);
  });
  saveQueues.set(id, task);
}

function onSpeedChange(speed: number) {
  if (currentSeries.value) saveCurrentOverride({ speed }, currentSeries.value.id);
}

async function addCurrentBookmark(posMs: number, streamId: string) {
  if (!currentSeries.value) return;
  const epId = currentEpisodes.value[episodeIndex.value];
  if (!epId || !ownsStream(streamId)) return;
  await bridgeApi.addBookmark({
    series: currentSeries.value,
    episodeIndex: episodeIndex.value,
    episodeId: epId,
    positionMs: posMs,
    createdAt: Date.now(),
  });
  await refreshAllAccountAndExtras();
  notifyToast('已添加精彩场景书签');
}

function deleteBookmark(b: BookmarkRecord) {
  void guarded(`bookmark:${b.episodeId}-${b.createdAt}`, async () => {
    await bridgeApi.removeBookmark(b.createdAt, b.episodeId);
    bookmarks.value = bookmarks.value.filter(x => !(x.episodeId === b.episodeId && x.createdAt === b.createdAt));
    notifyToast('已删除该精彩场景书签');
  });
}

function restoreHidden(id: string) {
  void guarded('unhide:' + id, async () => {
    await bridgeApi.unhideSeries(id);
    hiddenList.value = hiddenList.value.filter(s => s.id !== id);
    notifyToast('已恢复该剧显示');
  });
}

function reserveWork(work: RelatedWorkItem) {
  if (hiddenIds.value.has(work.series.id) || !work.upcoming || !(relatedWorks.value.includes(work) || nextUpcomingSeason.value === work)) return;
  if (!account.signedIn) {
    showLoginModal.value = true;
    notifyToast('请先登录红果账号后再预约新季');
    return;
  }
  const key = normalizeReservationId(work.series.id);
  if (!key || isSeriesReserved(key)) return;
  void guarded('reserve:' + key, async () => {
    const res = await bridgeApi.reserve(work);
    recentUnreservedUntil.delete(key);
    const placeholder: CloudReservationItem = {
      series: { ...work.series, badge: '待上线' },
      online: false,
      publishAt: 0,
      publishText: '待上线 · 已预约',
      itemId: key,
      itemType: 3,
    };
    const confirmedInPending = Boolean(
      res.confirmed &&
      res.pendingReservations?.some(
        r => normalizeReservationId(r.series.id) === key || normalizeReservationId(r.itemId ?? '') === key,
      ),
    );
    if (confirmedInPending && res.pendingReservations) {
      optimisticReservations.delete(key);
      const onlineRows = cloudReservations.value.filter(r => r.online);
      cloudReservations.value = mergeCloudReservations([...onlineRows, ...res.pendingReservations]);
    } else {
      optimisticReservations.set(key, placeholder);
      cloudReservations.value = mergeCloudReservations(cloudReservations.value);
    }
    notifyToast(confirmedInPending ? `已预约《${work.series.title}》` : `已预约《${work.series.title}》，上线后自动提醒`);
  });
}

function cancelReservation(row: CloudReservationItem) {
  const key = normalizeReservationId(row.series.id);
  const itemKey = normalizeReservationId(row.itemId ?? '');
  void guarded('reserve:' + key, async () => {
    await bridgeApi.unreserve(row.series.id, row.itemId, row.itemType);
    const expireAt = Date.now() + 15_000;
    if (key) {
      recentUnreservedUntil.set(key, expireAt);
      optimisticReservations.delete(key);
    }
    if (itemKey) {
      recentUnreservedUntil.set(itemKey, expireAt);
      optimisticReservations.delete(itemKey);
    }
    cloudReservations.value = cloudReservations.value.filter((r) => {
      const rk1 = normalizeReservationId(r.series.id);
      const rk2 = normalizeReservationId(r.itemId ?? '');
      return rk1 !== key && rk2 !== key && (!itemKey || (rk1 !== itemKey && rk2 !== itemKey));
    });
    notifyToast(`已取消预约《${row.series.title}》`);
  });
}

function loadMoreRes() {
  void guarded('reservations', async () => {
    const seq = accountSeq;
    const res = await bridgeApi.loadMoreReservations(onlineOffset, pendingOffset);
    if (seq !== accountSeq) return;
    const seen = new Set(cloudReservations.value.map(r => r.series.id));
    cloudReservations.value.push(...res.rows.filter(r => !seen.has(r.series.id) && seen.add(r.series.id)));
    onlineOffset = res.onlineOffset;
    pendingOffset = res.pendingOffset;
    reservationsHasMore.value = res.hasMore;
  });
}

async function castCurrentToTv() {
  if (!currentSeries.value) return;
  if (!tvConsoleUrl.value.trim()) {
    nav.value = 'relay';
    notifyToast('请先配置局域网电视控制台地址');
    return;
  }
  const res = await bridgeApi.castToTv(tvConsoleUrl.value, currentSeries.value);
  notifyToast(res.message);
}

async function saveTvUrl() {
  await bridgeApi.saveTvConsoleUrl(tvConsoleUrl.value.trim());
  notifyToast('电视控制台地址已保存');
}

async function toggleRelay() {
  if (relayInfo.running) {
    await bridgeApi.stopRelay();
    relayInfo.running = false;
  } else {
    if (!relayToken.value.trim()) return notifyToast('请输入伴机认证令牌');
    const res = await bridgeApi.startRelay(relayPort.value, relayToken.value.trim());
    relayInfo.running = res.running;
    relayInfo.port = res.port;
    relayInfo.hosts = res.hosts;
    relayInfo.host = res.host;
  }
}

let loginSeq = 0, loginId = '', smsAfter = 0;
let cancelPending = Promise.resolve();
let expiryTimer = 0;
let cooldownTimer = 0;

function syncSmsCooldown(seconds?: number) {
  if (seconds && seconds > 0) {
    smsAfter = Math.max(smsAfter, Date.now() + seconds * 1000);
  }
  const update = () => {
    const left = Math.max(0, Math.ceil((smsAfter - Date.now()) / 1000));
    smsCooldown.value = left;
    if (left <= 0 && cooldownTimer) {
      clearInterval(cooldownTimer);
      cooldownTimer = 0;
    }
  };
  update();
  if (smsCooldown.value > 0 && !cooldownTimer) {
    cooldownTimer = window.setInterval(update, 1000);
  }
}

function setLoginStatus(msg: string, tone: 'info' | 'success' | 'error' = 'info') {
  loginHint.value = msg;
  loginHintTone.value = tone;
}

function loginErrorText(err: unknown): string {
  if (err instanceof BridgeError) return err.failure.error;
  return message(err);
}

function cancelAttempt() {
  loginSeq++;
  if (qrTimer !== null) {
    clearTimeout(qrTimer);
    qrTimer = null;
  }
  clearTimeout(expiryTimer);
  qrImg.value = '';
  qrLoading.value = false;
  const id = loginId;
  loginId = '';
  // 新登录要等待先前的无 ID 取消请求完成，避免旧取消误伤新二维码。
  bridgeApi.cancel('/api/account/qr/poll');
  cancelPending = cancelPending.then(async () => {
    await bridgeApi.cancelLogin(id || undefined);
  }).catch(() => undefined);
  return cancelPending;
}

watch(showLoginModal, visible => {
  if (visible) {
    syncSmsCooldown();
    if (!loginHint.value) {
      setLoginStatus('优先推荐「获取验证码」或切换右侧红果 App 扫码登录', 'info');
    }
    if (loginTab.value === 'qr' && !qrImg.value) {
      void startQrLogin();
    }
  } else {
    void cancelAttempt();
    smsCode.value = smsPhone.value = loginHint.value = '';
    smsSending.value = false;
    smsVerifying.value = false;
  }
}, { flush: 'sync' });

function switchLoginTab(tab: 'sms' | 'qr') {
  if (loginTab.value === tab) return;
  loginTab.value = tab;
  if (tab === 'qr') {
    setLoginStatus('正在准备红果 App 授权二维码…', 'info');
    void startQrLogin();
  } else {
    void cancelAttempt();
    setLoginStatus('请输入手机号获取官方短信验证码', 'info');
  }
}

function loggedIn() {
  showLoginModal.value = false;
  void refreshAllAccountAndExtras();
}

async function startQrLogin() {
  if (qrLoading.value) return;
  qrLoading.value = true;
  setLoginStatus('正在获取授权二维码…', 'info');
  try {
    const cancel = cancelAttempt();
    const seq = loginSeq;
    await cancel;
    if (seq !== loginSeq) return;
    qrLoading.value = true;
    const res = await bridgeApi.qrStart();
    if (seq !== loginSeq) { await bridgeApi.cancelLogin(res.loginId); return; }
    loginId = res.loginId;
    qrImg.value = res.image;
    qrLoading.value = false;
    setLoginStatus('请使用手机红果 App 扫码并确认授权', 'info');
    expiryTimer = window.setTimeout(() => {
      if (seq !== loginSeq) return;
      void cancelAttempt();
      setLoginStatus('二维码已过期，请点击下方按钮重新获取', 'error');
    }, res.expiresIn * 1000);
    const poll = async () => {
      if (seq !== loginSeq) return;
      try {
        const result = await bridgeApi.qrPoll(res.loginId);
        if (seq !== loginSeq) return;
        if (result.signedIn) loggedIn();
        else qrTimer = window.setTimeout(poll, 2000);
      } catch (err) {
        if (seq === loginSeq) {
          void cancelAttempt();
          setLoginStatus(loginErrorText(err), 'error');
        }
      }
    };
    qrTimer = window.setTimeout(poll, 2000);
  } catch (err) {
    qrLoading.value = false;
    setLoginStatus(loginErrorText(err), 'error');
  }
}

async function sendSmsCode() {
  syncSmsCooldown();
  if (smsCooldown.value > 0) {
    setLoginStatus(`请 ${smsCooldown.value} 秒后再试，或直接切换红果 App 扫码登录`, 'error');
    return;
  }
  const raw = smsPhone.value.trim();
  if (!raw) {
    setLoginStatus('请输入手机号码', 'error');
    return;
  }
  const normalized = raw.startsWith('+') ? raw : smsCountry.value === '86' ? raw : `+${smsCountry.value} ${raw}`;
  if (smsSending.value) return;
  smsSending.value = true;
  setLoginStatus('正在发送短信验证码…', 'info');
  try {
    const cancel = cancelAttempt();
    const seq = loginSeq;
    await cancel;
    if (seq !== loginSeq) return;
    const res = await bridgeApi.smsSend(normalized);
    if (seq !== loginSeq) { await bridgeApi.cancelLogin(res.loginId); return; }
    loginId = res.loginId;
    syncSmsCooldown(res.retrySeconds || 60);
    setLoginStatus(`验证码已发送至 ${res.maskedMobile}，请查收短信`, 'success');
  } catch (err) {
    if (err instanceof BridgeError && err.failure.retrySeconds) {
      syncSmsCooldown(err.failure.retrySeconds);
    }
    setLoginStatus(loginErrorText(err), 'error');
  } finally {
    smsSending.value = false;
  }
}

async function verifySmsCode() {
  if (qrImg.value || !loginId) {
    setLoginStatus('请先输入手机号并点击「获取验证码」', 'error');
    return;
  }
  const code = smsCode.value.trim();
  if (!/^\d{4,8}$/.test(code)) {
    setLoginStatus('请输入 4~8 位数字验证码', 'error');
    return;
  }
  if (smsVerifying.value) return;
  smsVerifying.value = true;
  const seq = loginSeq;
  setLoginStatus('正在校验验证码并同步云端账号…', 'info');
  try {
    await bridgeApi.smsVerify(code, loginId);
    if (seq === loginSeq) {
      notifyToast('红果账号登录成功');
      loggedIn();
    }
  } catch (err) {
    if (seq === loginSeq) {
      if (err instanceof BridgeError) {
        if (err.failure.retrySeconds) syncSmsCooldown(err.failure.retrySeconds);
        if (err.failure.canRetryCode === false) loginId = '';
      }
      setLoginStatus(loginErrorText(err), 'error');
    }
  } finally {
    smsVerifying.value = false;
  }
}

let unsubBridge: (() => void) | undefined;
let initSeq = 0;
async function initialize() {
  const seq = ++initSeq, owner = seriesRequestSeq;
  bridgeFailed.value = false;
  try {
    const cfg = window.hongguoDesktop
      ? await window.hongguoDesktop.getBridgeConfig()
      : { baseUrl: new URLSearchParams(window.location.search).get('bridge') ?? 'http://127.0.0.1:46520', token: '' };
    const h = await bridgeApi.getHealth();
    if (seq !== initSeq) return;
    Object.assign(health, h);
    coverProxy.baseUrl = cfg.baseUrl;
    coverProxy.token = h.coverToken || '';
    failedCovers.clear();
    if (owner === seriesRequestSeq && nav.value === 'feed' && !feedLoading) retryOpen();
    void refreshAllAccountAndExtras(true);
    void bridgeApi.relayStatus().then(rs => {
      if (seq === initSeq) { Object.assign(relayInfo, rs); relayPort.value = rs.port; }
    }).catch(err => notifyToast(message(err)));
  } catch (err) {
    if (seq !== initSeq) return;
    bridgeFailed.value = true;
    playerLoadingMsg.value = message(err);
  }
}

let unsubUpdater: (() => void) | null = null;

onMounted(async () => {
  window.addEventListener('keydown', closeOverlay);
  window.addEventListener('app-error', reportError);
  document.addEventListener('fullscreenchange', onFullscreenChange);
  if (window.hongguoDesktop) {
    unsubUpdater = window.hongguoDesktop.onUpdateEvent((ev) => {
      updateStatus.status = ev.status;
      updateStatus.message = ev.message ?? '';
      updateStatus.progress = ev.progress ?? 0;
      if (ev.update) updateStatus.update = ev.update;
      else if (ev.status === 'checking') updateStatus.update = undefined;
      if (ev.status === 'available') {
        const nextCode = ev.update?.versionCode ?? 0;
        if (manualCheckPending.value || nextCode > promptedUpdateCode.value) {
          promptedUpdateCode.value = Math.max(promptedUpdateCode.value, nextCode);
          showUpdateModal.value = true;
        }
        manualCheckPending.value = false;
      } else if (ev.status === 'latest') {
        updateStatus.update = undefined;
        showUpdateModal.value = false;
        if (manualCheckPending.value && ev.message) {
          notifyToast(ev.message);
        }
        manualCheckPending.value = false;
      } else if (ev.status === 'error') {
        if (manualCheckPending.value || showUpdateModal.value || updateStatus.message.includes('安装')) showUpdateModal.value = true;
        notifyToast(ev.message || '更新失败');
        manualCheckPending.value = false;
      }
    });
  }
  unsubBridge = window.hongguoDesktop?.onBridgeLost(retry => {
    initSeq++;
    accountSeq++;
    playSession.value = null;
    invalidateSeries();
    bridgeFailed.value = !retry;
    playerLoadingMsg.value = retry ? '正在恢复本地服务…' : '本地服务已退出';
    if (retry) void initialize();
  });
  void initialize();
});

onBeforeUnmount(() => {
  initSeq++;
  accountSeq++;
  if (cooldownTimer) {
    clearInterval(cooldownTimer);
    cooldownTimer = 0;
  }
  invalidateSeries();
  if (showLoginModal.value) void cancelAttempt();
  clearSuggestions();
  window.removeEventListener('keydown', closeOverlay);
  window.removeEventListener('app-error', reportError);
  document.removeEventListener('fullscreenchange', onFullscreenChange);
  unsubUpdater?.();
  unsubBridge?.();
});
</script>

<style scoped>
.shell {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
}
.topbar {
  height: 48px;
  background: var(--bg-panel);
  border-bottom: 1px solid var(--border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 12px;
  gap: 12px;
}
.brand {
  display: flex;
  align-items: center;
  gap: 6px;
  cursor: pointer;
}
.brand-dot {
  background: var(--accent);
  color: #fff;
  border-radius: 6px;
  padding: 2px 7px;
  font-size: 12px;
}
.brand-name {
  font-weight: 700;
  font-size: 15px;
}
.search-box {
  position: relative;
  display: flex;
  align-items: center;
  gap: 6px;
  flex: 1;
  max-width: 420px;
}
.search-box input {
  flex: 1;
  min-height: 36px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-main);
  border-radius: var(--radius-md);
  padding: 6px 12px;
  font-size: 13px;
  transition: border-color 0.16s ease, box-shadow 0.16s ease;
}
.search-box input::placeholder {
  color: var(--text-muted);
}
.search-box input:focus {
  outline: none;
  border-color: var(--accent);
  box-shadow: 0 0 0 2px rgba(255, 75, 62, 0.25);
}
.suggest-dropdown {
  position: absolute;
  top: 38px;
  left: 0;
  right: 64px;
  z-index: 40;
  padding: 4px 0;
}
.suggest-item {
  padding: 6px 12px;
  font-size: 13px;
  cursor: pointer;
}
.suggest-item:hover {
  background: var(--bg-hover);
}
.top-tools {
  display: flex;
  align-items: center;
  gap: 6px;
}
.win-btn {
  width: 28px;
  height: 28px;
  background: transparent;
  border: none;
  color: var(--text-sub);
  border-radius: 6px;
  cursor: pointer;
}
.win-btn:hover {
  background: var(--bg-hover);
  color: var(--text-main);
}
.win-btn.close:hover {
  background: #d93025;
  color: #fff;
}
.workspace {
  flex: 1;
  display: flex;
  min-height: 0;
}
.rail {
  width: 68px;
  background: var(--bg-panel);
  border-right: 1px solid var(--border);
  display: flex;
  flex-direction: column;
  padding: 8px 6px;
  gap: 4px;
  overflow-y: auto;
}
.rail-btn {
  background: transparent;
  border: none;
  color: var(--text-sub);
  border-radius: 10px;
  padding: 8px 4px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  flex-shrink: 0;
}
.rail-btn.active {
  background: var(--accent-soft);
  color: var(--accent);
}
.rail-glyph {
  font-size: 15px;
}
.rail-label {
  font-size: 11px;
}
.stage {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
}
.theatre-layout {
  flex: 1;
  display: flex;
  min-width: 0;
}
.theatre-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.player-stage {
  flex: 1;
  min-height: 0;
  display: flex;
  background: #000;
}
.player-stage.fullscreen {
  width: 100%;
  height: 100%;
}
.subbar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  background: var(--bg-root);
  border-bottom: 1px solid var(--border);
}
.toast-inline {
  margin-left: auto;
  font-size: 12px;
  color: #ffb8a8;
}
.player-placeholder {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 10px;
  align-items: center;
  justify-content: center;
  color: var(--text-sub);
}
.page-scroll {
  flex: 1;
  overflow-y: auto;
  padding: 16px 20px;
}
.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
}
.filters-box {
  padding: 10px 12px;
  margin-bottom: 12px;
}
.filter-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 6px;
  align-items: center;
}
.filter-name {
  font-size: 12px;
  color: var(--text-muted);
}
.poster-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(168px, 1fr));
  gap: 12px;
}
.poster-card {
  padding: 8px;
  cursor: pointer;
  transition: transform 0.14s ease, border-color 0.14s ease;
}
.poster-card:hover {
  transform: translateY(-2px);
  border-color: rgba(255, 79, 51, 0.5);
}
.poster-wrap {
  position: relative;
}
.poster-img {
  display: block;
  width: 100%;
  height: 224px;
  object-fit: cover;
  border-radius: 6px;
  background: var(--bg-surface);
}
.poster-placeholder {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 12px;
  text-align: center;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--text-sub);
  background: linear-gradient(155deg, #252c3f, #151923);
  border: 1px solid rgba(255, 255, 255, 0.06);
  overflow: hidden;
}
.card-corner-btn {
  position: absolute;
  top: 6px;
  right: 6px;
  border: 1px solid rgba(255, 255, 255, 0.25);
  background: rgba(13, 15, 20, 0.78);
  color: #f4f6fa;
  border-radius: 6px;
  padding: 2px 7px;
  font-size: 11px;
  cursor: pointer;
}
.card-corner-btn:hover {
  background: var(--accent);
  border-color: var(--accent);
}
.poster-title {
  font-size: 13px;
  font-weight: 600;
  margin-top: 8px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.poster-sub {
  font-size: 11px;
  color: var(--text-sub);
  margin-top: 3px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.loading-tag {
  font-size: 12px;
  color: var(--text-sub);
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--bg-surface);
}
.row-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.row-card {
  padding: 12px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.history-row {
  cursor: pointer;
}
.history-row:hover {
  border-color: rgba(255, 79, 51, 0.45);
}
.row-media {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.row-thumb {
  width: 52px;
  height: 70px;
  object-fit: cover;
  border-radius: 6px;
  display: block;
  flex-shrink: 0;
  background: var(--bg-surface);
}
.row-thumb-placeholder {
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-sub);
  background: linear-gradient(155deg, #252c3f, #151923);
}
.source-pill {
  display: inline-block;
  margin-left: 6px;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 11px;
  font-weight: 500;
  background: var(--bg-surface);
  color: var(--text-sub);
  border: 1px solid var(--border);
}
.source-pill.online {
  background: var(--accent-soft);
  color: #ff9f8e;
  border-color: rgba(255, 79, 51, 0.45);
}
.row-title {
  font-size: 14px;
  font-weight: 600;
}
.row-sub {
  font-size: 12px;
  color: var(--text-sub);
  margin-top: 3px;
}
.row-actions {
  display: flex;
  gap: 8px;
  align-items: center;
}
.panel-card,
.hint-card {
  padding: 14px;
}
.sub-head {
  font-size: 14px;
  color: var(--text-sub);
  margin-bottom: 8px;
}
.load-more {
  margin-top: 14px;
  text-align: center;
}
.modal-mask {
  position: fixed;
  inset: 0;
  background: rgba(5, 7, 12, 0.76);
  backdrop-filter: blur(8px);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 60;
}
.modal {
  width: 480px;
  max-width: 92vw;
  padding: 22px 24px;
  border-radius: var(--radius-modal);
  border-color: var(--border-strong);
  box-shadow: 0 22px 54px rgba(0, 0, 0, 0.65);
}
.modal-login {
  width: 430px;
}
.modal-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}
.modal-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}
.modal-brand-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 4px 9px;
  border-radius: 8px;
  font-size: 12px;
  font-weight: 700;
  color: #fff;
  background: var(--accent-grad);
  flex-shrink: 0;
}
.modal-subtitle {
  margin-top: 3px;
  font-size: 12px;
  color: var(--text-sub);
}
.segmented-tabs {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 4px;
  padding: 4px;
  margin: 16px 0 14px;
  background: var(--bg-root);
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
}
.seg-tab {
  border: none;
  background: transparent;
  color: var(--text-sub);
  border-radius: var(--radius-sm);
  padding: 8px 10px;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.16s ease, color 0.16s ease;
}
.seg-tab:hover {
  color: var(--text-main);
}
.seg-tab.active {
  background: var(--bg-elevated);
  color: var(--text-main);
  font-weight: 600;
  box-shadow: inset 0 0 0 1px var(--border-strong);
}
.login-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.field-group {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.field-label {
  font-size: 12px;
  color: var(--text-sub);
  font-weight: 500;
}
.phone-compose,
.code-compose {
  display: flex;
  align-items: center;
  gap: 8px;
}
.country-select {
  min-height: 38px;
  max-width: 132px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-main);
  border-radius: var(--radius-md);
  padding: 0 8px;
  font-size: 13px;
  cursor: pointer;
}
.phone-input,
.code-input {
  flex: 1;
}
.sms-send-btn {
  min-height: 38px;
  min-width: 108px;
  white-space: nowrap;
}
.login-submit-btn {
  width: 100%;
  min-height: 42px;
  font-size: 14px;
  margin-top: 2px;
}
.qr-pane {
  align-items: center;
  text-align: center;
}
.qr-stage {
  display: flex;
  justify-content: center;
  padding: 6px 0 2px;
}
.qr-frame {
  padding: 10px;
  border-radius: 14px;
  background: #ffffff;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.35);
}
.qr-img {
  display: block;
  width: 172px;
  height: 172px;
  border-radius: 6px;
}
.qr-placeholder {
  width: 192px;
  height: 192px;
  border-radius: 14px;
  border: 1px dashed var(--border-strong);
  background: var(--bg-surface);
  color: var(--text-sub);
  font-size: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 16px;
}
.qr-guide {
  font-size: 12px;
  color: var(--text-sub);
  line-height: 1.5;
}
.status-banner {
  margin-top: 12px;
  padding: 9px 12px;
  border-radius: var(--radius-md);
  font-size: 12px;
  line-height: 1.5;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  background: var(--bg-surface);
  border: 1px solid var(--border);
  color: var(--text-sub);
}
.status-banner.is-success {
  background: rgba(52, 211, 153, 0.12);
  border-color: rgba(52, 211, 153, 0.35);
  color: #6ee7b7;
}
.status-banner.is-error {
  background: rgba(248, 113, 113, 0.13);
  border-color: rgba(248, 113, 113, 0.38);
  color: #fca5a5;
}
.banner-link {
  border: none;
  background: transparent;
  color: #ff9f8e;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.banner-link:hover {
  text-decoration: underline;
}
.modal-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 14px;
}
</style>
