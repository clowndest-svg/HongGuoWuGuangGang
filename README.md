# 红果短剧无广告全平台客户端（TV 电视 / 安卓手机平板 / Windows 电脑）

开源、无广告的红果短剧全平台客户端工程，基于共享协议内核 [`:core`](core/) 打造，覆盖 **全品牌安卓电视 TV 端**、**安卓手机 / 平板端**、**Windows 电脑桌面端** 以及 **全平台整合下载门户**，支持账号登录（扫码 / 短信）、历史与收藏云同步、待上线新季预约与上线提醒，并在全端集成 RSA-2048 数字签名自动检查更新与公共 DoH 抗 DNS 异常兜底能力。

> **整合下载中心（自动适配 PC 与手机浏览器，仅提供当前最新稳定版）**：  
> **https://www.scientificexploration.art/apps/** （IP 备用：`http://124.220.54.64/apps/`）

---

## 一、三端最新版安装包下载与校验清单

全部安装包均为**永久免费使用**，客户端内置 RSA-2048 签名更新校验（仅检测到服务器存在更高版本时温和提示升级，无新版时静默不打扰）。

| 平台 | 最新版本 (`versionCode`) | 安装包体积 | SHA-256 校验值 | HTTPS 下载直链 |
| :--- | :--- | :--- | :--- | :--- |
| **全品牌电视 TV 版**<br>（小米/红米/华为/荣耀/海信/TCL/创维/索尼/安卓盒子） | `v0.16.57` (`78`)<br>`com.hongguotv.xiaomi` | `3,743,351 B`<br>（约 3.57 MB） | `92aba0fa6dc512da5c96b3a7a1f695b76dee27182fffca1a58150da4d98d5f76` | [下载 HongGuoTV-TV.apk](https://www.scientificexploration.art/hongguotv/HongGuoTV-TV.apk)<br>（IP 备用：`http://124.220.54.64/hongguotv/HongGuoTV-TV.apk`） |
| **安卓手机 / 平板端**<br>（Android 6.0+ 手机、折叠屏与平板） | `v1.0.16` (`17`)<br>`com.hongguotv.mobile` | `3,227,434 B`<br>（约 3.08 MB） | `e7717030cc1f3d3ee3ad14bf858f1fd7fad8910e0cdb37ee0b051924ee5b37a5` | [下载 HongGuo-Mobile.apk](https://www.scientificexploration.art/hongguotv/mobile/HongGuo-Mobile.apk)<br>（IP 备用：`http://124.220.54.64/hongguotv/mobile/HongGuo-Mobile.apk`） |
| **Windows 电脑桌面端**<br>（Win10 / Win11 64 位，免配环境） | `v1.0.19` (`10019`)<br>`com.hongguotv.desktop` | `167,398,125 B`<br>（约 159.64 MB） | `dac2837694bc80bc29d6df13d94638b9465176b5108b5bc020e1716698dc1338` | [GitHub 极速下载（有外网推荐）](https://github.com/clowndest-svg/HongGuoWuGuangGang/releases/download/desktop-v1.0.19/hongguotv-desktop-1.0.19-win64.exe)<br>[国内 HTTPS 直连保底](https://www.scientificexploration.art/hongguotv/desktop/HongGuo-Desktop-Setup.exe)（IP 备用：`http://124.220.54.64/hongguotv/desktop/HongGuo-Desktop-Setup.exe`） |

### 安装指引
- **电视 TV 版**：在电视/盒子系统设置中开启「允许安装未知来源的应用」，使用 U 盘拷贝 `HongGuoTV-TV.apk` 或通过小米电视助手/电视浏览器安装即可；覆盖旧版自动保留账号与追剧记录，后续联网进首页可直接在弹出提示中一键在线升级。
- **安卓手机 / 平板端**：下载 `HongGuo-Mobile.apk` 后在文件管理中直接点击安装，允许「安装未知应用」权限即可使用。
- **Windows 电脑端**：双击 `HongGuo-Desktop-Setup.exe` 按中文安装向导完成安装（内置精简 JRE 17 与 FFmpeg 8 VVC 解码器，无需手动配置任何环境变量；如遇 SmartScreen 提示点击「更多信息」→「仍要运行」）。

---

## 二、核心功能与全平台特性

### 1. 共享内核 [`:core`](core/)
- **全官方 App 原生剧集与抗风控架构**：剧集详情 `detail()` 与选集目录全面切换至官方 App 签名接口（并发拉取 `multi-detail/v1/` + `directory/all_items/v/`），彻底摆脱官网网页反爬拦截导致的「页面没有内容数据」报错；同步为主页、找剧、出品方搜索与公开评论补充官方原生接口自动兜底。
- **账号与云同步**：支持红果账号扫码/短信登录、云端追剧收藏、历史进度双向同步与待上线新季预约管理。
- **高性能零拷贝流解密**：重构 `MediaCrypto` 复用 `ThreadLocal` `AES/CTR/NoPadding` `Cipher` 与就地计数器运算，结合 `2 MB` 流式 HTTP Range 分段，大幅降低弱设备（尤其 32 位电视芯片）CPU 与 GC 抖动。
- **抗 DNS 异常公共 DoH 兜底**：内置 [`ResilientDns`](core/src/main/kotlin/com/hongguotv/core/ResilientDns.kt)，系统 DNS 正常时零开销直通，遇到路由器/宽带/电视 DNS 抽风出现 `UnknownHostException` 时自动回退至阿里（`223.5.5.5` / `223.6.6.6`）与腾讯（`1.12.12.12`）纯 IP HTTPS DoH 解析（严格过滤回环、私网与 CGNAT 地址并带 TTL 缓存）。

### 2. 全品牌电视 TV 版 [`:app`](app/)
- **全品牌遥控与防熄屏**：兼容小米、华为、海信、TCL、创维、索尼等电视及盒子遥控键码，支持 0%–5% 过扫描边缘保护、5 套界面主题、长辈大字、播放/暂停亮屏保活（30 分钟防烧屏自动释放）及系统电源/主页键直通。
- **画幅自由与 1080P/Amlogic 深度稳播**：支持按剧独立记忆画面铺设（完整 / 等比铺满 / 拉伸铺满 / 锁定 9:16 / 16:9 / 4:3）与 TextureView 防拉伸兼容渲染；针对小米/晶晨 Amlogic 等低内存 32 位电视取消 Android 6–11 强制异步 OMX 队列与硬解抽 B 帧，全版本屏蔽 Amlogic `KEY_OPERATING_RATE` 与跨分辨率复用卡死，恢复标准 250ms 低延迟 AudioTrack 缓冲 + Sonic 稳态倍速，收回 Android 6+ 激进 `seekTo` 冲刷并收紧 1.5GB 内存 `LoadControl` 上限，对齐手机端 HEVC 硬解放宽并禁止隐式 1080P 软解，4K 弹幕升级 20Hz VSync 锁相、零空刷与表情预缩放缓存，播放信息新增实时帧率与丢帧诊断。
- **评论剧评与大屏弹幕彩绘表情 & 预约锁定闭环**：修复红果官方评论流混排整剧点评导致的加载失败，本集评论与整剧剧评全面支持评分展示与无限翻页；升级弹幕 Canvas 图文混排渲染，将 `[笑哭]`、`[捂脸]`、`[赞]`、`[爱慕]`、`[爽]`、`[偷笑]` 等 80+ 常见中括号表情直接绘制为高清彩绘图标；启动登录自动同步预约状态，已预约按钮锁定防重复点击，取消预约经云端双分组回读确认。
- **画质增强与伴机联动**：1080P 高码率协商、GLSL CAS 自适应锐化、人声清晰增益、手机局域网遥控及电脑伴机 VVC 转码接管、首页新版自动弹窗更新。

### 3. 安卓手机 / 平板端 [`:mobile`](mobile/)
- **抖音级竖屏交互 & 视频铺设自由**：随心看与正片播放器采用 `ViewPager2` + `MobileFrameModePlayerView` 丝滑上下滑屏切集/切剧，支持 6 种视频铺设类型（完整画面 / 等比铺满 / 拉伸铺满 / 9:16 / 16:9 / 4:3）按剧记忆或设为全局默认，配合横屏沉浸隐藏状态栏、黑底净化、双击追剧、雪碧图拖动、长按 `2.0×` 倍速及防误触锁屏。
- **剧场智能排序与极速响应**：搜索结果按系列聚合 + 爆火热度优先 + 第 1 季至第 N 季严格升序排列；无 Cookie 独立并发 Feed 通道、`ViewHolder` 复用、异步片库读取及顶部安全区域（Insets）防遮挡。
- **1080P 清晰度完整保留与自由切换 & 评论/弹幕表情与预约锁定**：支持前后台预取全程协商 1080P 超清，允许 1088 宏块对齐与 HEVC Level 合理放宽，完整保留本集 1080P/720P/480P 全部可用档位；弹幕与评论弹窗支持 80+ 彩绘表情与剧集口碑评分展示，预约后按钮即时锁定「✓ 已预约」且取消预约/收藏均经云端回读防回弹。
- **播放自愈与投屏**：规范流标识去重 + 4 次有界故障自愈与原子化兼容回退（根治解码异常循环与后台流量消耗），默认禁用未验证 VVC 流，支持一键投屏至局域网电视。

### 4. Windows 电脑端 [`:desktop-bridge`](desktop-bridge/) + [`desktop/`](desktop/)
- **Vue 3 + Electron 暗色桌面影院**：全局搜索联想、随心看/剧场/排行榜/独立「收藏 / 历史 / 预约 / 书签」侧栏导航、云端+本机观看历史合并续播、置顶画中画小窗、系统托盘驻留、全套键盘/滚轮快捷键与长片 2 小时弹幕窗。
- **HEIC 封面代理 & 播放器全功能操控**：内置 `/api/cover` 域名白名单代理与 FFmpeg HEIC->JPEG 双层高速缓存彻底解决剧库/收藏封面破图；持久全屏舞台根治自动换集退出全屏，播放器底栏与顶栏支持直接切换清晰度（窗口/全屏一键选 1080P/720P/480P 并跨集记忆）、红果同款锁屏防误触、弹幕就地调参及全屏千集 50 集分组选集抽屉。
- **1080P HEVC 直出 + VVC 智能避让 + 全链路加速**：核心并行榜单分页与分集目录、TTL 热缓存与启动预热、4 路并行云端同步、下一集流后台预取；同画质优先标准 HEVC/H.264 并在解码异常时自动切换兼容片源（支持按剧自动避让 VVC）。
- **预约/收藏闭环 & 弹幕评论彩绘表情 & 剧集口碑点评**：修复待上线预约（`reservation:` 前缀）取消校验失败与刷新残留，新预约即时展示并锁定按钮为「✓ 已预约」不可重复点击；右侧评论栏同时展示剧集综合评分、口碑点评与分集热评，弹幕与评论自动渲染 80+ 常见中括号表情；收藏、书签、隐藏操作均具备回读确认与防连点保护。
- **TV 伴机服务 & GitHub Releases 加速更新**：内置一键局域网 TV 伴机转码服务，设置页支持账号退出登录，更新器优先使用 GitHub Releases 极速镜像并在 8 秒内自动回退国内 HTTPS/IP 备用路线（严格校验 RSA-2048 签名、防回滚版本号与 SHA-256）。

---

## 三、仓库模块结构

| 目录 | 说明 |
| :--- | :--- |
| [`core/`](core/) | Kotlin 共享内核：红果内容/目录/账号协议、流加解密 `MediaCrypto`、`ResilientDns`、RSA-2048 更新校验 |
| [`app/`](app/) | 全品牌安卓电视 TV 版客户端（Android 6.0+ / API 21 兼容构建，Media3 1.8.0） |
| [`mobile/`](mobile/) | 安卓手机与平板端客户端（竖屏沉浸交互、剧场排版、投屏电视与移动更新器） |
| [`desktop-bridge/`](desktop-bridge/) | Windows 电脑端本地 Kotlin 桥接内核（127.0.0.1 HTTP/Range 服务、FFmpeg 8 调度、TV 伴机中继） |
| [`desktop/`](desktop/) | Windows 电脑端 Electron + Vue 3 + TypeScript 桌面外壳与 WebGL2 渲染前端 |
| [`portal/`](portal/) | Vue 3 + Vite 全平台软件聚合展示与分发下载门户源码 |
| [`decoder-ffmpeg/`](decoder-ffmpeg/) | Android 5 (`legacyAudio`) 兼容音频解码扩展模块 |
| [`tools/`](tools/) | 发布契约校验与端到端回归测试辅助脚本（本地含私钥路径的发布脚本已由 `.gitignore` 排除） |

---

## 四、本地编译与运行测试指南

### 环境要求
- **JDK 17**（Gradle 构建与 `:desktop-bridge` 编译运行）
- **Android SDK 36 & Build Tools 36.0.0**（构建 `:app` 与 `:mobile` 时配置 `ANDROID_HOME` 或本机 `local.properties`）
- **Node.js 20+ / npm**（构建 `desktop/` 与 `portal/`）

### 1. 运行全模块测试与打包 Android APK
```powershell
# 运行共享内核、TV 端、手机端与桌面桥接单元测试及 Lint
.\gradlew.bat :core:test :app:testDebugUnitTest :app:lintDebug :mobile:testDebugUnitTest :mobile:lintDebug :desktop-bridge:test --no-daemon

# 编译桌面端桥接 Fat JAR
.\gradlew.bat :desktop-bridge:fatJar --no-daemon
```
> **签名提醒**：构建 Release APK 需自备本地 `keystore.properties` 与 `.jks` 证书（或设置 `HONGGUOTV_KEYSTORE` 等环境变量），签名文件已被 `.gitignore` 严格忽略，切勿提交到版本库。

### 2. 编译与打包 Windows 电脑端
```powershell
# 1. 将编译好的桥接包复制到 desktop/resources/bridge/desktop-bridge-all.jar
Copy-Item .\desktop-bridge\build\libs\desktop-bridge-all.jar .\desktop\resources\bridge\desktop-bridge-all.jar -Force
# （自行本地打包 NSIS 安装包时，还需在 desktop/resources/ffmpeg/ 与 desktop/resources/jre/ 放入对应 Windows 64 位 ffmpeg.exe 与 JRE 17 运行时）

# 2. 运行类型检查、单元测试、前端编译与安装包构建
Set-Location .\desktop
npm install
npm run type-check
npm test
npm run build
npm run pack:win
```

### 3. 构建整合下载门户
```powershell
Set-Location .\portal
npm install
npm run type-check
npm run build
```

---

## 五、开源许可与免责声明

- 本项目源码遵循 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，详见 [`LICENSE`](LICENSE) 与第三方依赖声明 [`NOTICE.md`](NOTICE.md)。
- 软件及全部安装包仅供个人学习、技术研究与家庭局域网测试交流使用，禁止用于任何商业盈利或违法违规用途；所有视频内容均直接源自官方公开服务，项目本身不存储、不分发任何版权视频资源。
