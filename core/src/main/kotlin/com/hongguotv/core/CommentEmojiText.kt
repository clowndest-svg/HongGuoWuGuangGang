// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.util.Locale

/**
 * 红果 / 抖音评论与弹幕中常见的 `[表情]` 短码到 Unicode 彩色表情的唯一权威映射表。
 * 统一覆盖 TV 端（作为内嵌 WebP 的回退与语义基准）、手机端与桌面端全部表情短码；
 * 支持 ASCII `[...]` 与全角 `［...］` / `【...】` 括号归一化并自动清理 `\uFFFC`，未知标签原样保留。
 */
object CommentEmojiText {
    private val tokenPattern =
        Regex("""(?:\[([^\[\]［］【】\r\n]{1,20})\]|［([^\[\]［］【】\r\n]{1,20})］|【([^\[\]［］【】\r\n]{1,20})】)""")

    val tagToEmoji: Map<String, String> = mapOf(
        // 高频红果 / 抖音弹幕与热评表情（三端统一规范表）
        "[笑哭]" to "😂",
        "[破涕为笑]" to "😂",
        "[飙泪笑]" to "😂",
        "[笑哭了]" to "😂",
        "[笑死]" to "🤣",
        "[大笑]" to "😄",
        "[笑]" to "😄",
        "[哈哈]" to "😄",
        "[哈哈哈]" to "😄",
        "[狂笑]" to "😆",
        "[开心]" to "😊",
        "[愉快]" to "😊",
        "[嘻嘻]" to "😊",
        "[微笑]" to "🙂",
        "[呲牙]" to "😁",
        "[露齿笑]" to "😁",
        "[憨笑]" to "😅",
        "[偷笑]" to "🤭",
        "[暗笑]" to "🤭",
        "[捂嘴笑]" to "🤭",
        "[捂嘴]" to "🤭",
        "[坏笑]" to "😏",
        "[奸笑]" to "😏",
        "[得意]" to "😎",
        "[酷]" to "😎",
        "[墨镜]" to "😎",
        "[捂脸]" to "🤦",
        "[捂脸哭]" to "🤦",
        "[扶额]" to "🤦",
        "[捂眼]" to "🙈",
        "[狗头]" to "🐶",
        "[爱慕]" to "😍",
        "[色]" to "😍",
        "[花痴]" to "😍",
        "[舔屏]" to "🤤",
        "[爽]" to "🤩",
        "[星星眼]" to "🤩",
        "[绝绝子]" to "🤩",
        "[赞]" to "👍",
        "[点赞]" to "👍",
        "[赞同]" to "👍",
        "[强]" to "👍",
        "[给力]" to "💪",
        "[加油]" to "💪",
        "[奋斗]" to "💪",
        "[打气]" to "💪",
        "[稳]" to "👌",
        "[OK]" to "👌",
        "[ok]" to "👌",
        "[好的]" to "👌",
        "[弱]" to "👎",
        "[踩]" to "👎",
        "[鼓掌]" to "👏",
        "[打call]" to "🙌",
        "[比心]" to "🫶",
        "[爱心]" to "❤️",
        "[送心]" to "❤️",
        "[心动]" to "❤️",
        "[心]" to "❤️",
        "[红心]" to "❤️",
        "[心碎]" to "💔",
        "[裂开]" to "🤯",
        "[破防]" to "😭",
        "[哭]" to "😭",
        "[大哭]" to "😭",
        "[哭惹]" to "😭",
        "[流泪]" to "😢",
        "[伤心]" to "😢",
        "[难过]" to "😢",
        "[泪奔]" to "😭",
        "[泣不成声]" to "😭",
        "[委屈]" to "🥺",
        "[可怜]" to "🥺",
        "[害羞]" to "😳",
        "[脸红]" to "😳",
        "[亲亲]" to "😘",
        "[飞吻]" to "😘",
        "[抱抱]" to "🤗",
        "[拥抱]" to "🤗",
        "[摸头]" to "🤗",
        "[调皮]" to "😜",
        "[吐舌]" to "😜",
        "[机智]" to "🧐",
        "[灵机一动]" to "💡",
        "[思考]" to "🤔",
        "[疑惑]" to "🤔",
        "[沉思]" to "🤔",
        "[疑问]" to "❓",
        "[吃瓜]" to "🍉",
        "[看]" to "👀",
        "[来看我]" to "👀",
        "[看戏]" to "🍿",
        "[看热闹]" to "🍿",
        "[惊呆]" to "😱",
        "[惊恐]" to "😱",
        "[吓]" to "😱",
        "[吃惊]" to "😮",
        "[惊讶]" to "😮",
        "[震惊]" to "😲",
        "[石化]" to "🗿",
        "[呆]" to "😶",
        "[发呆]" to "😶",
        "[无语]" to "😑",
        "[黑脸]" to "😒",
        "[白眼]" to "🙄",
        "[翻白眼]" to "🙄",
        "[鄙视]" to "😒",
        "[傲慢]" to "😤",
        "[发怒]" to "😡",
        "[生气]" to "😠",
        "[怒]" to "💢",
        "[抓狂]" to "😫",
        "[拍桌]" to "💥",
        "[抠鼻]" to "🤨",
        "[撇嘴]" to "😕",
        "[尴尬]" to "😬",
        "[汗]" to "😓",
        "[流汗]" to "😓",
        "[擦汗]" to "😅",
        "[冷汗]" to "😰",
        "[汗颜]" to "😅",
        "[社死]" to "🫠",
        "[晕]" to "😵",
        "[吐]" to "🤮",
        "[呕吐]" to "🤮",
        "[困]" to "😪",
        "[哈欠]" to "🥱",
        "[睡]" to "😴",
        "[衰]" to "😩",
        "[叹气]" to "😮‍💨",
        "[嘘]" to "🤫",
        "[闭嘴]" to "🤐",
        "[玫瑰]" to "🌹",
        "[玫瑰花]" to "🌹",
        "[小红花]" to "🌸",
        "[凋谢]" to "🥀",
        "[握手]" to "🤝",
        "[抱拳]" to "🙏",
        "[合十]" to "🙏",
        "[祈祷]" to "🙏",
        "[感谢]" to "🙏",
        "[谢谢]" to "🙏",
        "[击掌]" to "🙌",
        "[耶]" to "✌️",
        "[胜利]" to "✌️",
        "[666]" to "🔥",
        "[火]" to "🔥",
        "[闪电]" to "⚡",
        "[100]" to "💯",
        "[冲]" to "🚀",
        "[冲鸭]" to "🦆",
        "[烟花]" to "🎆",
        "[礼花]" to "🎉",
        "[庆祝]" to "🎉",
        "[恭喜]" to "🎉",
        "[红包]" to "🧧",
        "[发财]" to "💰",
        "[钱]" to "💰",
        "[礼物]" to "🎁",
        "[星星]" to "⭐",
        "[闪亮]" to "✨",
        "[太阳]" to "☀️",
        "[月亮]" to "🌙",
        "[彩虹]" to "🌈",
        "[啤酒]" to "🍺",
        "[干杯]" to "🍻",
        "[咖啡]" to "☕",
        "[蛋糕]" to "🎂",
        "[西瓜]" to "🍉",
        "[鸡腿]" to "🍗",
        "[锦鲤]" to "🎏",
        "[牛]" to "🐮",
        "[猫]" to "🐱",
        "[猪头]" to "🐷",
        "[药丸]" to "💊",
        "[骷髅]" to "💀",
        "[炸弹]" to "💣",
        "[菜刀]" to "🔪",
        "[刀]" to "🔪",
        "[便便]" to "💩",
    )

    /** 返回权威三端统一表情映射表（供契约测试与跨端校验使用）。 */
    fun canonicalTags(): Map<String, String> = tagToEmoji

    /** 将全角 `［...］` / `【...】` 规范化为标准 ASCII `[...]`，并剔除 `\uFFFC`。 */
    fun normalizeBracketTag(tag: String): String {
        val cleaned = tag.replace("\uFFFC", "")
        if (cleaned.length < 3) return cleaned
        val first = cleaned[0]
        val last = cleaned[cleaned.length - 1]
        val isMatchingBracket =
            (first == '[' && last == ']') ||
                (first == '［' && last == '］') ||
                (first == '【' && last == '】')
        return if (isMatchingBracket) "[${cleaned.substring(1, cleaned.length - 1)}]" else cleaned
    }

    /** 查询单个 `[标签]` / `［标签］` / `【标签】` 对应的 Unicode 彩色表情，未知标签返回 null。 */
    fun lookup(tag: String): String? {
        val normalized = normalizeBracketTag(tag)
        return tagToEmoji[normalized] ?: tagToEmoji[normalized.lowercase(Locale.ROOT)]
    }

    /** 按不带括号的纯标签名（如 `"笑哭"`）查询权威 Unicode 表情，供 TV 端等调用方复用。 */
    fun lookupName(name: String): String? {
        val cleaned = name.replace("\uFFFC", "")
        if (cleaned.isEmpty()) return null
        return lookup("[$cleaned]")
    }

    /** 将文本中已知的 `[标签]` / `［标签］` / `【标签】` 替换为 Unicode 彩色表情，并剔除占位符 `\uFFFC`。 */
    fun replaceBracketEmojis(text: String): String {
        val cleaned = text.replace("\uFFFC", "")
        if (cleaned.indexOf('[') < 0 && cleaned.indexOf('［') < 0 && cleaned.indexOf('【') < 0) {
            return cleaned
        }
        return tokenPattern.replace(cleaned) { match ->
            lookup(match.value) ?: match.value
        }
    }
}
