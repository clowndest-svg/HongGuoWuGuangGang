---
name: "HongGuoTV"
description: "Multi-platform Chinese short-drama streaming design system uniting Light Paper and Midnight Cinema modes with Sakura Coral, Accessible Rose, and Sky Cyan accents."
---

# 红果短剧全平台 UI 与视觉设计规范 (`DESIGN.md`)

本文件是 `HongGuoTV` 全平台客户端（**全品牌电视 TV 端**、**安卓手机/平板端**、**Windows 桌面端**）以及 **整合下载门户（`portal/`）** 与 **TV 局域网遥控 H5（`PhoneControlPage`）** 的唯一视觉真相源（Single Source of Truth），同时服务于本地跨模型研发与 Google Stitch Canvas 设计协同。

---

## 1. Visual Theme & Atmosphere（产品定位、端型矩阵与视觉基调）

- **品牌基调**：克制、高对比、低噪点的现代影院娱乐客户端（融合经典亮白内容流与深邃暗夜观影舞台），强调海报内容优先、低干扰控件边框与顺滑的多端切换体验；拒绝卡片套卡片、荧光霓虹渐变、厚重黑阴影与 Emoji 充当业务图标。
- **跨端端型与基准视口**：

| 端型 / 模块 | 默认主题 | 支持主题 | 基准视口与适配要求 | 标杆参考实现 |
| :--- | :--- | :--- | :--- | :--- |
| **Windows 桌面端** (`desktop/`) | 亮白（支持暗夜） | 亮白 / 暗夜 | `1440×900` & `1280×720`（最小窗口 `360×540` 紧凑态，播放器恒暗） | `desktop/src/styles/main.css`、`HomeView.vue` |
| **安卓手机 / 平板端** (`mobile/`) | 亮白（支持暗夜） | 亮白 / 暗夜 | 手机 `375×812` & `430×932` + Edge-to-Edge 安全区；平板 `>=600dp` 侧栏 | `MobileThemeAndImages.kt`、`TheaterTabView.kt` |
| **全品牌电视 TV 端** (`app/`) | 暗夜（小电视夜色） | 6 套（含亮白/暖米/森林/深海/红果） | 10-foot 客厅大屏 `1920×1080` & `1280×720`（含 0–5% 过扫描安全边与长辈大字） | `TvStyle.kt`、`TvVisual.kt`、`CatalogShell.kt` |
| **下载门户 Web** (`portal/`) | 暗夜影院 | 暗夜（与 TV / 桌面暗夜同源） | PC `1440×900` & `1280×720` + 移动 H5 `375×812` & `430×932` | `portal/src/style.css`、`AppDetailView.vue` |
| **TV 局域网遥控 H5** (`core/`) | 暗夜影院 | 暗夜（纯内联零外链 CSP） | 移动 H5 `375×812` + `viewport-fit=cover` 底部安全区 | `core/.../PhoneControlPage.kt` |

---

## 2. Color Palette & Roles（语义化 Design Tokens）

> 严禁在业务组件中散落裸写魔法色值（尤其是历史遗留的旧版红果红 `#FF4B3E` / `#FF4D4F` / `#E95342`）；所有颜色必须通过语义 Token 引用，且所有正文与按钮文案严格满足 **WCAG AA >= 4.5:1**、大字与控件边界 **>= 3:1**。

### 2.1 Primary Foundation（画布、容器与边框阶梯）
- **Light Mode（桌面端 / 手机端默认亮白）**：
  - **Mist Canvas (`#F4F5F7`)**: 页面根画布底色（`--bg-root` / `bgPrimary`）。
  - **Pure Paper (`#FFFFFF`)**: 主面板、顶栏、导航栏、主卡片与弹窗容器（`--bg-panel` / `bgCard`）。
  - **Soft Cloud (`#EEF0F3`)**: 输入框、次级按钮、标签与弱底区块（`--bg-surface` / `bgSurface`）。
  - **Hover Slate (`#E3E6EB`)**: 悬停与抬升交互表面（`--bg-hover` / `bgElevated`）。
  - **Hairline Border (`#E2E5EA`) / Strong Border (`#C7CDD6`)**: `1px` 低噪结构分割线与交互控件边框（`--border` / `--border-strong`）。
- **Dark Mode（TV 默认小电视夜色 / 桌面与手机暗夜 / 下载门户 / 遥控 H5）**：
  - **Midnight Cinema (`#0F1118`)**: TV 与门户/暗夜主画布（桌面/手机暗夜可用 `#121318`，严禁纯黑 `#000000` 作非视频区底色）。
  - **Deep Slate Panel (`#191D2A` / `#1A1C24`)**: 顶栏、侧栏、主卡片与弹窗表面（`--bg-panel` / `surface` / `bgCard`）。
  - **Elevated Charcoal (`#232736` / `#282E42`)**: 输入框、焦点/选中态抬升表面与次级控件底（`--bg-surface` / `raised`）。
  - **Night Outline (`#2F374E` / `#2E3342`) / Focus Outline (`#444D68`)**: 克制 `1px` 深色边框（`--border` / `outline`）。
- **Video Overlay Surface（全端视频播放器恒暗层，不随亮白皮肤反白）**：
  - **Scrim Deep (`rgba(15, 17, 26, 0.88)`)**、**Overlay Panel (`rgba(20, 23, 32, 0.96)`)**、**Overlay Text (`#F4F6FA`)**、**Overlay Secondary (`#B8C1D4`)**、**Overlay Border (`rgba(255, 255, 255, 0.16)`)**。

### 2.2 Accent & Interactive（品牌主色与辅助交互色）
- **Sakura Coral (`#FB7299`)**: 品牌主色，用于激活指示条、Logo 徽标、暗底高亮文本与实心渐变起点（渐变终点 `#FF85AD`）。
- **Accessible Rose Ink (`#D6336C` 亮白 / `#B82353` TV 亮白 / `#FB7299` 暗夜)**: 亮白底面上的主色文字、选中 Tab 文案、链接与主按钮高对比底色，确保白底或白字对比度 **>= 4.5:1**（避免裸 `#FB7299` 在白底仅 `2.86:1`）。
- **Accent Soft (`rgba(251, 114, 153, 0.12)` 亮 / `0.18` 暗)**: 选中芯片、导航激活浅底与角标底色。
- **Sky Cyan (`#00AEEC` 暗 / `#0077A8` 亮白文字)**: 辅色，用于焦点轮廓环（`:focus-visible`）、加载/同步状态标签、集数徽章与次级高亮。
- **On-Accent Ink**: 由对比度函数决定（深粉 `#D6336C` 用 `#FFFFFF`；亮粉 `#FB7299` 在 TV 焦点态经 `TvStyle.contrastInk` 选用 `#0F1118`）。

### 2.3 Typography & Text Hierarchy（四级文字阶梯）
- **Primary Ink**: 亮 `#18191C` / 暗 `#F3F5FA`（主标题、正文、可操作控件主文案）。
- **Secondary Ink**: 亮 `#525864` / 暗 `#A4AEC2`（副标题、摘要、元信息，对比度 >= 5.5:1）。
- **Muted Ink**: 亮 `#68707D` / 暗 `#8690A6`（辅助说明、占位符、页脚时间戳，对比度 >= 4.5:1，淘汰旧版低对比 `#9499A0`/`#6F768A`）。
- **Disabled Ink**: 统一使用 `opacity: 0.48–0.52` 并禁用指针事件。

### 2.4 Functional Status States（语义状态色，仅用于业务状态）
- **Success Emerald**: `#047857`（亮白文字）/ `#00B578`（图标）/ `#34D399` & `#6EE7B7`（暗夜文字与浅底 `rgba(52,211,153,0.16)`）— 已预约、已就绪、在线、极速镜像。
- **Warning Amber**: `#B45309`（亮）/ `#FBBF24`（暗）— 评分星标、待上线提醒、缓冲警示。
- **Danger Crimson**: `#DC2626`（亮）/ `#F87171`（暗）— 报错、高危删除/清除与窗口关闭悬停态。

---

## 3. Typography Rules（字体族与四级字阶）

- **无衬线字体栈**：`'PingFang SC', 'Microsoft YaHei UI', 'HarmonyOS Sans SC', system-ui, -apple-system, sans-serif`（Android 走系统 `sans` / `sans-serif-medium`）。
- **等宽与对齐数字**：版本标签、SHA-256 校验码与端口使用 `ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`；所有排名、播放时间、集数计数、统计数字与包体积必须开启 `font-variant-numeric: tabular-nums`（Android 设 `fontFeatureSettings = "tnum"`）。
- **收敛 4 级字阶（禁止单页散落 8 种以上杂乱字号）**：

| 层级 | Desktop (`desktop/`) | Portal (`portal/`) | Mobile (`mobile/`) | TV 10-foot (`app/`) |
| :--- | :--- | :--- | :--- | :--- |
| **L1 页面主标题** | `20px / 700 / 1.3` | `clamp(22px, 3vw, 28px) / 800 / 1.25` | `20sp / Bold` | `22–24sp / Bold` |
| **L2 区块 / 弹窗标题** | `16px / 600 / 1.35` | `17px / 700 / 1.35` | `16sp / Bold` | `18sp / Bold` |
| **L3 正文 / 按钮 / 卡片标题** | `14px / 400–600 / 1.5` | `14px / 400–600 / 1.55` | `14sp / Regular–Bold` | `14–15sp / Medium` |
| **L4 次要辅助 / 角标 / 提示** | `12px / 400–500 / 1.4` | `12px / 400–500 / 1.45` | `12sp`（极小角标不低于 `11sp`） | `12sp`（紧凑屏不低于 `11sp`） |

---

## 4. Component Stylings（核心组件规范）

- **Buttons & One Primary CTA**：
  - 同一视口、工具栏或弹窗内**最多 1 个实心品牌主按钮（Primary）**；列表中重复行操作（继续观看、空降播放、下载卡片次优线路）须降级为品牌描边/浅粉底按钮（Secondary / Accent Soft），禁止满屏实心主按钮轰炸。
  - 桌面端按钮最小高度 `32px`（表单提交 `40px`），圆角 `8px`；移动端与遥控 H5 触控热区 **>= `44×44px/dp`**；TV 端按钮最小高度 `44dp` 且获焦时必现 `2dp` 高对比外框。
  - 所有 Web 交互控件必用原生 `<button>` / `<a>`，具备 `hover / active / focus-visible / disabled` 四态，`:focus-visible` 使用 `2px solid var(--focus-ring)` + `outline-offset: 2px`。
- **Cards & Containers（禁卡片套卡片）**：
  - 最多 1 层主容器（`--bg-panel` + `1px solid var(--border)` + 克制阴影），内部区域采用 `16px` 留白或 `1px` 淡分割线区分，禁止盒中套盒。
  - 统一 4 阶圆角：`--radius-sm: 6px`（小徽标/选集格）、`--radius-md: 8px`（按钮/输入框/芯片）、`--radius-lg: 12px`（主卡片/海报卡）、`--radius-modal: 16px`（弹窗/抽屉），胶囊用 `999px`。
- **Navigation & Search**：
  - 桌面端顶部 `56px` 无边框标题栏（可拖拽区 `drag-region`，所有按钮/输入框/窗口控制项强制 `no-drag`）+ 左侧 `72px` 图标导航栏（10 项导航采用紧凑 `6px 4px` 内边距与 `2px` 间距，确保在 `1280×720` 视口下无需滚动或裁切即可完整展示）；搜索栏使用 `<form @submit.prevent>`，回车即搜。
  - TV 端采用双行顶栏（工具栏 + 粉色底条横向频道栏）；手机端采用 `<600dp` 底部四 Tab / `>=600dp` 左侧导航栏 + Edge-to-Edge 亮暗自适应系统栏。
- **Icons（严禁 Emoji 充当 UI 图标）**：
  - 桌面端与下载门户使用统一 `24×24` viewBox、线宽 `1.9–2px`、`stroke-linecap="round"` 的内联 SVG 矢量图标（与 `MobileIcons` / `TvGlyph` 视觉同源），装饰性图标统一标记 `aria-hidden="true"`。
  - 保留用户评论/弹幕正文中的 180 项中括号彩绘表情渲染（属于用户内容而非 UI 图标）。
- **Modals, Drawers & Five States**：
  - Web 弹窗遵循 `z-index` 标准阶梯：`--z-sticky: 10` / `--z-dropdown: 100` / `--z-modal: 1000` / `--z-toast: 2000`；支持 `Esc` 与点击遮罩关闭、`overscroll-behavior: contain` 防穿透滚动与焦点管理。
  - 全端五态齐备：`Loading`（骨架屏优先）、`Empty`（图标 + 引导操作）、`Error`（明确文案 + 重试按钮）、`Normal`、`Overflow`（Flex/Grid 子项必设 `min-width: 0` + 省略截断 + `title`/完整查看；空值统一显示 `—`；裂图自动展示文字/首字占位卡）。

---

## 5. Layout Principles（布局几何、防溢出与跨端守则）

- **4px / 8px 严格间距网格**：仅从 `4 / 8 / 12 / 16 / 20 / 24 / 32px`（Android `dp`）选取间距；遵循亲密性（组内间距 `<=` 组间一半）。
- **单一滚动容器（消灭双滚动条）**：
  - `desktop/` 外框锁定 `height: 100%; overflow: hidden;`，顶部标题栏与工具栏 `flex-shrink: 0`，仅当前主舞台 `.page-scroll` 或侧栏 `.tab-body` 独立滚动，绝不出现嵌套双滚动条。
  - `portal/` 使用自然文档流 + `100dvh` 兼容 + `overflow-x: clip` + 版心最大宽 `1160px`；多列卡片采用 CSS Grid + `flex-direction: column` + 底部操作 `margin-top: auto` 严格等高对齐。
- **原生与浏览器系统适配**：
  - Web 端按 Modern Web Guidance 声明 `<meta name="color-scheme">`、`:root { color-scheme; accent-color; }`、标准 `scrollbar-width: thin` / `scrollbar-color`（配 `@supports not (scrollbar-color: auto)` 回退）与 `@media (forced-colors: active)` 高对比度兜底。
  - Android 端冷启动静态 XML 主题与默认运行时皮肤一致（消除亮白启动黑闪），`Dialog` 列表项与窗底统一跟皮肤联动，全端严格适配安全区与最小触控热区。

---

## 6. Design System Notes for Stitch Generation（Stitch 协同与视觉提示词）

- **Atmosphere keywords**: Clean modern Chinese streaming theatre, crisp editorial card hierarchy, dual-mode Light Paper (`#F4F5F7` / `#FFFFFF`) and Midnight Cinema (`#0F1118` / `#191D2A`), Sakura Coral (`#FB7299`) & Accessible Rose (`#D6336C`) primary accents paired with Sky Cyan (`#00AEEC`) focus & status accents, subtle `1px` borders, zero nested card clutter, zero emoji UI chrome.
- **Canonical token anchors**: Canvas `#F4F5F7` (light) / `#0F1118` (dark), Surface `#FFFFFF` (light) / `#191D2A` (dark), Border `#E2E5EA` (light) / `#2F374E` (dark), Primary `#D6336C` / `#FB7299`, Secondary `#00AEEC`, Success `#00B578` / `#34D399`.
- **Component prompts**:
  1. *Desktop Home (`1440×900`)*: Frameless `56px` top bar with centered pill search and clean vector utility icons, `72px` left icon rail, channel tab bar with rose underline indicator, asymmetric hero carousel + `3×2` spotlight cards, horizontal continue-watching strip, and `3:4` poster waterfall grid.
  2. *Portal Download Detail (`1440×900` & `375×812`)*: Midnight Cinema (`#0F1118`) sticky header, crisp app identity banner, balanced 3-platform download cards (TV / Windows PC / Android Mobile) with restrained CTA hierarchy, tabular-nums version/size readouts, inline SHA-256 copy strip, and tabbed installation guide.
  3. *Mobile Home (`390×884`)*: Edge-to-edge Light Paper (`#F4F5F7`) canvas with white top search capsule, circular avatar, channel underline tabs, crisp 2-column `3:4` poster cards with subtle bottom gradient episode metadata, and clean 4-tab bottom navigation bar.

---

## 7. Structured Design Tokens（自动化校验与 Tailwind 映射）

```yaml
colors:
  sakura-coral: "#FB7299"
  accessible-rose: "#D6336C"
  sky-cyan: "#00AEEC"
  light:
    primary: "#D6336C"
    on-primary: "#FFFFFF"
    primary-container: "#FCE7EE"
    on-primary-container: "#9D174D"
    secondary: "#0077A8"
    on-secondary: "#FFFFFF"
    secondary-container: "#E0F4FC"
    on-secondary-container: "#004D6D"
    background: "#F4F5F7"
    on-background: "#18191C"
    surface: "#FFFFFF"
    on-surface: "#18191C"
    surface-container: "#EEF0F3"
    on-surface-container: "#18191C"
    surface-hover: "#E3E6EB"
    on-surface-variant: "#525864"
    outline: "#68707D"
    outline-variant: "#E2E5EA"
    outline-strong: "#C7CDD6"
    success: "#047857"
    on-success: "#FFFFFF"
    success-soft: "#E6F7F1"
    on-success-soft: "#047857"
    warning: "#B45309"
    on-warning: "#FFFFFF"
    error: "#DC2626"
    on-error: "#FFFFFF"
  dark:
    primary: "#FB7299"
    on-primary: "#0F1118"
    primary-container: "#3B1829"
    on-primary-container: "#FFD0DE"
    secondary: "#00AEEC"
    on-secondary: "#0F1118"
    secondary-container: "#0D2F42"
    on-secondary-container: "#B8ECFF"
    background: "#0F1118"
    on-background: "#F3F5FA"
    surface: "#191D2A"
    on-surface: "#F3F5FA"
    surface-container: "#232736"
    on-surface-container: "#F3F5FA"
    surface-hover: "#282E42"
    on-surface-variant: "#A4AEC2"
    outline: "#8690A6"
    outline-variant: "#2F374E"
    outline-strong: "#444D68"
    success: "#34D399"
    on-success: "#0F1118"
    success-soft: "#122B29"
    on-success-soft: "#6EE7B7"
    warning: "#FBBF24"
    on-warning: "#0F1118"
    error: "#F87171"
    on-error: "#0F1118"
```

```yaml
typography:
  headline-lg:
    fontFamily: "Noto Sans SC"
    fontSize: 22px
    fontWeight: 700
    lineHeight: 1.3
    letterSpacing: -0.2px
  headline-md:
    fontFamily: "Noto Sans SC"
    fontSize: 20px
    fontWeight: 700
    lineHeight: 1.3
  headline-sm:
    fontFamily: "Noto Sans SC"
    fontSize: 16px
    fontWeight: 600
    lineHeight: 1.35
  body-md:
    fontFamily: "Noto Sans SC"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 1.5
  label-lg:
    fontFamily: "Noto Sans SC"
    fontSize: 14px
    fontWeight: 600
    lineHeight: 1.4
  label-sm:
    fontFamily: "Noto Sans SC"
    fontSize: 12px
    fontWeight: 500
    lineHeight: 1.4
  mono-sm:
    fontFamily: "JetBrains Mono"
    fontSize: 12px
    fontWeight: 500
    lineHeight: 1.4
```

```yaml
spacing:
  gutter-xs: 4px
  gutter-sm: 8px
  gutter-md: 12px
  gutter-lg: 16px
  gutter-xl: 20px
  gutter-2xl: 24px
  section: 32px
```

```yaml
rounded:
  sm: 6px
  DEFAULT: 8px
  md: 8px
  lg: 12px
  modal: 16px
  full: 9999px
```

```yaml
motion:
  state-change:
    duration: 150ms
    delay: 0ms
    timingFunction: ease-out
  surface-enter:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
```

## Components

Component implementations live as individual HTML sticker sheet files in
`components/`. Each file contains the canonical, styled HTML components with
`<!-- COMPONENT: name -->` comment markers. Read each file before use.

- **Badge** → `@components/badge.html` — `badge-numeric`, `badge-dot`
- **Button** → `@components/button.html` — `button-primary`, `button-icon`, `button-with-icon`
- **Card** → `@components/card.html` — `card-elevated`, `card-action`, `card-interactive`, `card-interactive-2`
- **Tabs** → `@components/tabs.html` — `tabs-horizontal`, `tabs-with-icon`
- **Typography** → `@components/typography.html` — `typography-display`, `typography-body`, `typography-label`
