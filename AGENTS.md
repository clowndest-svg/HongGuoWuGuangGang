# HongGuoTV 项目工程指南 (`AGENTS.md`)

> 本文件记录 `HongGuoTV` 仓库专属的架构边界、技术栈版本、前端视觉宪法与常用本地验证命令；全局通用工程与 UI 红线不在此重复抄写。

## 1. 仓库定位与模块地图

开源无广告红果短剧全平台客户端单仓工程（GPL-3.0，规范仓库 `clowndest-svg/HongGuoWuGuangGang`）：

| 模块 | 技术栈与版本 | 职责边界 |
| :--- | :--- | :--- |
| `core/` | Kotlin / JDK 17（严守 Android API 21 兼容：禁 `java.util.Base64` 与 `.removeIf`） | 共享内容/账号协议、`MediaCrypto`、`ResilientDns`、RSA-2048 更新验签、180 项 `CommentEmojiText` 映射、TV 局域网 H5（`PhoneControlPage.kt` / `PhoneSearchServer.kt` / `LibraryTransferServer.kt`） |
| `app/` | Android TV Native Kotlin（`com.hongguotv.xiaomi`，`minSdk=21/23`，Media3 1.8.0） | 全品牌安卓电视客户端、10-foot UI（`TvStyle.kt` / `TvVisual.kt` / `CatalogShell.kt`）、伴机客户端与解码自愈 |
| `mobile/` | Android Mobile/Tablet Kotlin（`com.hongguotv.mobile`，`minSdk=23`） | 手机/平板竖屏沉浸客户端、`MobileStyle` 亮暗双主题与投屏电视 |
| `desktop-bridge/` | Kotlin / JDK 17 Fat JAR | Windows 桌面端本地 `127.0.0.1` HTTP/Range 桥接服务、FFmpeg 8 调度、封面代理与 TV 伴机中继 |
| `desktop/` | Electron 35 + Vue 3.5 + TypeScript 5.7 + Vite 6 | Windows 桌面影院前端（`desktop/src/`）与主进程安全外壳（`desktop/electron/`） |
| `portal/` | Vue 3.5 + TypeScript 5.7 + Vite 6（纯静态） | 全平台应用聚合展示与三端最新版免费下载门户 |
| `decoder-ffmpeg/` | Android C/JNI 扩展 | Android 5 (`legacyAudio`) 兼容音频解码 |
| `tools/` | Python 3 / PowerShell | 跨端发布与一致性契约测试（`tools/test_release_contract.py`）及本地发布脚本（含私钥路径脚本已 `.gitignore`） |

## 2. 统一视觉规范与跨端契约红线

- **唯一视觉宪法**：[`DESIGN.md`](./DESIGN.md)（所有前端/移动端/TV 端样式调整与 Stitch Canvas 协同均须对齐此文件）。
- **浏览器支持策略**：桌面端运行于固定版本 Electron 35 (Chromium 134)，门户与遥控 H5 面向现代主流桌面/移动浏览器；采纳 Baseline Widely / Newly Available 特性，超出 Widely Available 的增强特性（如 `scrollbar-color`）提供无依赖 CSS 回退。
- **严禁破坏的发布契约（`tools/test_release_contract.py` 强制门禁）**：
  - 三端版本号、`versionCode`、`desktop/package-lock.json`、`desktop/electron/updater.ts`、`desktop/src/App.vue` 回退版本号、`portal/public/data/apps.json`、`README.md` 与 `小米电视安装与使用说明.md` 必须严格同步；
  - `core/.../CommentEmojiText.kt` 与 `desktop/src/utils/emoji.ts` 的 180 项中括号表情映射必须逐项一致；
  - `desktop/electron/updater.ts` 与 `portal/src/api/manifest.ts` 的 RSA-2048 公钥 PEM 必须一致；
  - 严禁在活跃代码/配置中引入旧仓库地址或泄露任何签名/凭据文件。

## 3. 常用验证命令（Windows PowerShell 5.1）

```powershell
# 1. 桌面端全量静态检查、单测、构建与双视口 DOM/视觉体检
Set-Location .\desktop
npm run check
npm run audit:ui

# 2. 下载门户全量静态检查、单测、构建与双视口 DOM/视觉体检
Set-Location .\portal
npm run check
npm run audit:ui

# 3. 跨端版本/安全/表情契约测试
Set-Location ..
python -m unittest tools/test_release_contract.py

# 4. Android / Kotlin 共享内核、TV 端与手机端单测及 Lint
.\gradlew.bat :core:test :app:testDebugUnitTest :app:lintDebug :mobile:testDebugUnitTest :mobile:lintDebug --no-daemon
```
