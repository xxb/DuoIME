// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.util.asciiLowercase

private data class ExpressiveTriggerRule(
    val words: Set<String>,
    val pinyins: Set<String>,
    val emojis: List<String>,
    val kaomoji: List<String>
)

private val metaKaomojiWords = setOf("颜文字", "顏文字")
private val metaKaomojiPinyins = setOf("yanwenzi", "ywz", "kaomoji")
private val metaEmojiWords = setOf("表情")
private val metaEmojiPinyins = setOf("biaoqing", "emoji")

private val defaultMetaKaomoji = listOf(
    "(￣▽￣)",
    "(｡･ω･｡)",
    "¯\\_(ツ)_/¯",
    "QAQ",
    "(≧▽≦)",
    "(╯°□°）╯︵ ┻━┻",
    "(=^･ω･^=)",
    "Orz"
)

private val defaultMetaEmojis = listOf("😂", "👍", "❤️", "😊", "😭", "🎉", "🔥", "✨")

private val expressiveTriggerRules: List<ExpressiveTriggerRule> = listOf(
    ExpressiveTriggerRule(
        words = setOf("开心", "開心", "高兴", "高興", "快乐", "快樂", "愉快"),
        pinyins = setOf("kaixin", "gaoxing", "kuaile"),
        emojis = listOf("😄", "😊", "🥳"),
        kaomoji = listOf("(≧▽≦)", "(^▽^)", "(*^▽^*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("笑哭", "破防"),
        pinyins = setOf("xiaoku"),
        emojis = listOf("😂", "🤣"),
        kaomoji = listOf("(≧▽≦)", "(*≧ω≦)")
    ),
    ExpressiveTriggerRule(
        words = setOf("哈哈", "哈哈哈", "笑", "大笑", "微笑"),
        pinyins = setOf("haha", "hahaha", "weixiao", "daxiao"),
        emojis = listOf("😄", "😁", "🤣"),
        kaomoji = listOf("^o^", "^_^", "(￣▽￣)")
    ),
    ExpressiveTriggerRule(
        words = setOf("可爱", "可愛", "卖萌", "賣萌", "萌"),
        pinyins = setOf("keai", "maimeng"),
        emojis = listOf("🥰", "😊", "🥺"),
        kaomoji = listOf("(｡･ω･｡)", "(=^･ω･^=)", "(♡˙︶˙♡)")
    ),
    ExpressiveTriggerRule(
        words = setOf("害羞", "不好意思", "脸红", "臉紅"),
        pinyins = setOf("haixiu", "lianhong"),
        emojis = listOf("😳", "😊", "🤭"),
        kaomoji = listOf("(*/ω＼*)", "(*/▽＼*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("爱你", "愛你", "喜欢", "喜歡", "比心", "爱心", "愛心", "心动", "心動"),
        pinyins = setOf("aini", "xihuan", "bixin", "aixin", "xindong"),
        emojis = listOf("❤️", "💕", "🥰"),
        kaomoji = listOf("(｡♥‿♥｡)", "(♡˙︶˙♡)")
    ),
    ExpressiveTriggerRule(
        words = setOf("抱抱", "拥抱", "擁抱", "贴贴", "貼貼"),
        pinyins = setOf("baobao", "yongbao", "tietie"),
        emojis = listOf("🤗", "🫂"),
        kaomoji = listOf("(づ￣ ³￣)づ", "(っ´▽`)っ", "(つ≧▽≦)つ")
    ),
    ExpressiveTriggerRule(
        words = setOf("亲亲", "親親", "么么", "么么哒", "么么噠"),
        pinyins = setOf("qinqin", "memeda"),
        emojis = listOf("😘", "😚", "💋"),
        kaomoji = listOf("(づ￣ ³￣)づ", "(*￣з￣)")
    ),
    ExpressiveTriggerRule(
        words = setOf("哭", "大哭", "哭哭", "泪目", "淚目"),
        pinyins = setOf("daku", "kuku", "leimu", "qaq", "qwq"),
        emojis = listOf("😭", "😢"),
        kaomoji = listOf("QAQ", "T_T", "(╥_╥)")
    ),
    ExpressiveTriggerRule(
        words = setOf("委屈", "难过", "難過", "伤心", "傷心", "可怜", "可憐"),
        pinyins = setOf("weiqu", "nanguo", "shangxin", "kelian"),
        emojis = listOf("🥺", "😔", "😢"),
        kaomoji = listOf("QAQ", "(｡>_<｡)", "(´;ω;`)")
    ),
    ExpressiveTriggerRule(
        words = setOf("跪", "佩服", "服了", "拜托"),
        pinyins = setOf("orz", "baituo", "peifu"),
        emojis = listOf("🙏", "🙇"),
        kaomoji = listOf("Orz", "orz", "_(┐「ε:)_")
    ),
    ExpressiveTriggerRule(
        words = setOf("无语", "無語", "汗", "尴尬", "尷尬", "白眼"),
        pinyins = setOf("wuyu", "ganga", "baiyan"),
        emojis = listOf("😑", "🙄", "😒"),
        kaomoji = listOf("-_-", "(ー_ー)", "(；一_一)", "(¬_¬)")
    ),
    ExpressiveTriggerRule(
        words = setOf("震惊", "震驚", "惊讶", "驚訝", "天啊", "不会吧", "不會吧"),
        pinyins = setOf("zhenjing", "jingya", "tiana"),
        emojis = listOf("🤯", "😱", "😲"),
        kaomoji = listOf("O_O", "(⊙_⊙)", "(°_°)")
    ),
    ExpressiveTriggerRule(
        words = setOf("生气", "生氣", "愤怒", "憤怒", "气死", "氣死", "哼"),
        pinyins = setOf("shengqi", "fennu", "qisi"),
        emojis = listOf("😡", "😠", "😤"),
        kaomoji = listOf("(`皿´)", "(╬￣皿￣)", "(￣^￣)")
    ),
    ExpressiveTriggerRule(
        words = setOf("掀桌", "翻桌"),
        pinyins = setOf("xianzhuo", "fanzhuo"),
        emojis = listOf("🤬", "💥"),
        kaomoji = listOf("(╯°□°）╯︵ ┻━┻", "(ノ°Д°)ノ彡┻━┻")
    ),
    ExpressiveTriggerRule(
        words = setOf("摊手", "攤手", "无奈", "無奈", "算了"),
        pinyins = setOf("tanshou", "wunai", "suanle"),
        emojis = listOf("🤷", "😅"),
        kaomoji = listOf("¯\\_(ツ)_/¯", "╮(￣▽￣)╭", "╮(╯▽╰)╭")
    ),
    ExpressiveTriggerRule(
        words = setOf("躺平", "摆烂", "擺爛", "咸鱼", "鹹魚"),
        pinyins = setOf("tangping", "bailan", "xianyu"),
        emojis = listOf("😴", "🥱"),
        kaomoji = listOf("_(┐「ε:)_", "(:з」∠)_")
    ),
    ExpressiveTriggerRule(
        words = setOf("摸鱼", "摸魚", "偷懒", "偷懶"),
        pinyins = setOf("moyu", "toulan"),
        emojis = listOf("🐟", "😴", "☕"),
        kaomoji = listOf("(￣▽￣)", "( ´_ゝ`)")
    ),
    ExpressiveTriggerRule(
        words = setOf("点赞", "點讚", "赞", "贊", "强", "強", "牛", "棒", "厉害", "厲害"),
        pinyins = setOf("dianzan", "zan", "lihai"),
        emojis = listOf("👍", "💯", "🔥"),
        kaomoji = listOf("(*≧▽≦)b", "o(*￣▽￣*)ブ")
    ),
    ExpressiveTriggerRule(
        words = setOf("好的", "可以", "没问题", "沒問題", "收到"),
        pinyins = setOf("ok", "haode", "shoudao"),
        emojis = listOf("👌", "✅", "👍"),
        kaomoji = listOf("(・ω・)", "( ^_^)／")
    ),
    ExpressiveTriggerRule(
        words = setOf("加油", "冲", "衝", "奋斗", "奮鬥", "努力"),
        pinyins = setOf("jiayou", "fendou", "nuli"),
        emojis = listOf("💪", "🔥", "✨"),
        kaomoji = listOf("(*｀へ´*)", "(*≧▽≦)b", "(☆▽☆)")
    ),
    ExpressiveTriggerRule(
        words = setOf("鼓掌", "太棒", "厉害了", "厲害了"),
        pinyins = setOf("guzhang"),
        emojis = listOf("👏", "🙌", "🎉"),
        kaomoji = listOf("ヽ(^o^)ノ", "( ﾟ∀ﾟ)o彡ﾟ")
    ),
    ExpressiveTriggerRule(
        words = setOf("谢谢", "謝謝", "感谢", "感謝", "多谢", "多謝"),
        pinyins = setOf("xiexie", "ganxie", "duoxie"),
        emojis = listOf("🙏", "❤️", "😊"),
        kaomoji = listOf("(*^▽^*)", "(^_^)")
    ),
    ExpressiveTriggerRule(
        words = setOf("再见", "再見", "拜拜", "挥手", "揮手"),
        pinyins = setOf("zaijian", "baibai", "bye"),
        emojis = listOf("👋", "😊"),
        kaomoji = listOf("ヾ(￣▽￣)Bye~", "(￣▽￣)ノ")
    ),
    ExpressiveTriggerRule(
        words = setOf("晚安", "睡觉", "睡覺", "困", "好困"),
        pinyins = setOf("wanan", "shuijiao", "haokun"),
        emojis = listOf("🌙", "😴", "💤"),
        kaomoji = listOf("(:з」∠)_", "(￣▽￣)ノ")
    ),
    ExpressiveTriggerRule(
        words = setOf("早安", "早上好", "早"),
        pinyins = setOf("zaoan", "zaoshanghao"),
        emojis = listOf("☀️", "😊", "☕"),
        kaomoji = listOf("ヽ(^o^)ノ", "( ^_^)／")
    ),
    ExpressiveTriggerRule(
        words = setOf("你好", "嗨", "哈喽", "哈囉"),
        pinyins = setOf("nihao", "halou"),
        emojis = listOf("👋", "😊"),
        kaomoji = listOf("(=ﾟωﾟ)ﾉ", "( ^_^)／")
    ),
    ExpressiveTriggerRule(
        words = setOf("思考", "想想", "疑问", "疑問", "为什么", "為什麼"),
        pinyins = setOf("sikao", "yiwen"),
        emojis = listOf("🤔", "❓", "🧐"),
        kaomoji = listOf("(°_°)", "(・_・;)")
    ),
    ExpressiveTriggerRule(
        words = setOf("酷", "帅", "帥", "潇洒", "瀟灑"),
        pinyins = setOf("shuai", "xiaosa", "cool"),
        emojis = listOf("😎", "🔥", "✨"),
        kaomoji = listOf("(￣▽￣)", "o(*￣︶￣*)o")
    ),
    ExpressiveTriggerRule(
        words = setOf("庆祝", "慶祝", "恭喜", "生日", "派对", "派對", "干杯", "乾杯"),
        pinyins = setOf("qingzhu", "gongxi", "shengri", "ganbei"),
        emojis = listOf("🎉", "🎊", "🎂", "🍻"),
        kaomoji = listOf("☆*:.｡.o(≧▽≦)o.｡.:*☆", "＼(^o^)／")
    ),
    ExpressiveTriggerRule(
        words = setOf("发财", "發財", "钱", "錢", "红包", "紅包", "富有"),
        pinyins = setOf("facai", "hongbao", "money"),
        emojis = listOf("🤑", "💰", "💎"),
        kaomoji = listOf("(≧▽≦)", "ヽ(^o^)ノ")
    ),
    ExpressiveTriggerRule(
        words = setOf("跑路", "逃跑", "溜了", "先溜"),
        pinyins = setOf("paolu", "taopao", "liule"),
        emojis = listOf("💨", "😅"),
        kaomoji = listOf("ε=ε=ε=┏(゜ロ゜;)┛", "ヾ(￣▽￣)Bye~")
    ),
    ExpressiveTriggerRule(
        words = setOf("猫", "貓", "猫咪", "貓咪", "喵", "小猫", "小貓"),
        pinyins = setOf("maomi", "miao", "xiaomao"),
        emojis = listOf("🐱", "🥰"),
        kaomoji = listOf("(=^･ω･^=)")
    ),
    ExpressiveTriggerRule(
        words = setOf("狗", "狗狗", "汪", "小狗", "狗子"),
        pinyins = setOf("gougou", "xiaogou", "gouzi"),
        emojis = listOf("🐶", "😊"),
        kaomoji = listOf("(っ´▽`)っ", "(☆▽☆)")
    ),
    ExpressiveTriggerRule(
        words = setOf("熊", "小熊", "熊猫", "熊貓"),
        pinyins = setOf("xiongmao", "xiaoxiong"),
        emojis = listOf("🐻", "🐼", "🐨"),
        kaomoji = listOf("ʕ•ᴥ•ʔ")
    ),
    ExpressiveTriggerRule(
        words = setOf("咖啡", "奶茶", "喝茶", "茶", "喝水"),
        pinyins = setOf("kafei", "naicha", "hecha"),
        emojis = listOf("☕", "🧋", "🍵"),
        kaomoji = listOf("( ^-^)旦", "( ˘▽˘)っ♨")
    ),
    ExpressiveTriggerRule(
        words = setOf("吃", "好吃", "美食", "饿了", "餓了", "干饭", "乾飯"),
        pinyins = setOf("haochi", "meishi", "ele", "ganfan"),
        emojis = listOf("😋", "🤤", "🍜", "🍔"),
        kaomoji = listOf("( ˘▽˘)っ♨", "(*^▽^*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("火", "热门", "熱門", "着火", "著火"),
        pinyins = setOf("remen", "huo"),
        emojis = listOf("🔥", "💥"),
        kaomoji = listOf("(*｀へ´*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("星星", "闪亮", "閃亮", "期待", "许愿", "許願"),
        pinyins = setOf("xingxing", "shanliang", "qidai", "xuyuan"),
        emojis = listOf("✨", "🌟", "⭐"),
        kaomoji = listOf("☆*:.｡.o(≧▽≦)o.｡.:*☆", "(*≧▽≦)b")
    ),
    ExpressiveTriggerRule(
        words = setOf("音乐", "音樂", "唱歌", "听歌", "聽歌"),
        pinyins = setOf("yinyue", "changge", "tingge"),
        emojis = listOf("🎵", "🎶", "🎧"),
        kaomoji = listOf("♪(´ε｀ )", "♪(･ω･)ﾉ")
    ),
    ExpressiveTriggerRule(
        words = setOf("警告", "注意", "危险", "危險"),
        pinyins = setOf("jinggao", "zhuyi", "weixian"),
        emojis = listOf("⚠️", "❗", "🚫"),
        kaomoji = listOf("(°_°)")
    ),
    ExpressiveTriggerRule(
        words = setOf("彩虹", "下雨", "太阳", "太陽", "天气", "天氣"),
        pinyins = setOf("caihong", "xiayu", "taiyang", "tianqi"),
        emojis = listOf("🌈", "🌧️", "☀️"),
        kaomoji = listOf("(^▽^)")
    ),
    ExpressiveTriggerRule(
        words = setOf("花", "鲜花", "鮮花", "玫瑰", "樱花", "櫻花"),
        pinyins = setOf("xianhua", "meigui", "yinghua"),
        emojis = listOf("🌸", "🌹", "🌻", "🌷"),
        kaomoji = listOf("(♡˙︶˙♡)")
    ),
    ExpressiveTriggerRule(
        words = setOf("拍照", "相机", "相機", "打卡"),
        pinyins = setOf("paizhao", "xiangji", "daka"),
        emojis = listOf("📷", "✨"),
        kaomoji = listOf("(*^▽^*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("游戏", "遊戲", "开黑", "開黑"),
        pinyins = setOf("youxi", "kaihei"),
        emojis = listOf("🎮", "🎯"),
        kaomoji = listOf("(*｀へ´*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("学习", "學習", "工作", "加班", "代码", "代碼"),
        pinyins = setOf("xuexi", "gongzuo", "jiaban", "daima"),
        emojis = listOf("💻", "📚", "⌨️"),
        kaomoji = listOf("(☆▽☆)", "Orz")
    ),
    ExpressiveTriggerRule(
        words = setOf("旅行", "出发", "出發", "飞机", "飛機", "火箭"),
        pinyins = setOf("lvxing", "chufa", "feiji", "huojian"),
        emojis = listOf("✈️", "🚀", "🌍"),
        kaomoji = listOf("ε=ε=ε=┏(゜ロ゜;)┛")
    ),
    ExpressiveTriggerRule(
        words = setOf("对", "對", "正确", "正確", "错", "錯", "否定"),
        pinyins = setOf("zhengque", "fouding"),
        emojis = listOf("✅", "❌", "✔️"),
        kaomoji = listOf("(・ω・)")
    ),
    ExpressiveTriggerRule(
        words = setOf("心碎", "失恋", "失戀", "扎心"),
        pinyins = setOf("xinsui", "shilian", "zhaxin"),
        emojis = listOf("💔", "😢", "😭"),
        kaomoji = listOf("o(╥﹏╥)o", "(；д；)")
    ),
    ExpressiveTriggerRule(
        words = setOf("生病", "感冒", "发烧", "發燒", "难受", "難受"),
        pinyins = setOf("shengbing", "ganmao", "fashao", "nanshou"),
        emojis = listOf("🤒", "😷", "🤧"),
        kaomoji = listOf("(´;ω;`)", "(:з」∠)_")
    ),
    ExpressiveTriggerRule(
        words = setOf("头疼", "頭疼", "崩溃", "崩潰", "裂开", "裂開"),
        pinyins = setOf("touteng", "bengkui", "liekai"),
        emojis = listOf("🤯", "😩", "😫"),
        kaomoji = listOf("_(┐「ε:)_", "x_x")
    ),
    ExpressiveTriggerRule(
        words = setOf("冷", "好冷", "热", "熱", "好热", "好熱"),
        pinyins = setOf("haoleng", "haore"),
        emojis = listOf("🥶", "🥵"),
        kaomoji = listOf("(>_<)", "(-_-;)")
    ),
    ExpressiveTriggerRule(
        words = setOf("握手", "合作", "达成", "達成"),
        pinyins = setOf("woshou", "hezuo"),
        emojis = listOf("🤝", "👍"),
        kaomoji = listOf("(^_^)")
    ),
    ExpressiveTriggerRule(
        words = setOf("啤酒", "喝酒", "干一杯", "乾一杯"),
        pinyins = setOf("pijiu", "hejiu"),
        emojis = listOf("🍺", "🍻"),
        kaomoji = listOf("＼(^o^)／")
    ),
    ExpressiveTriggerRule(
        words = setOf("眼睛", "偷看", "围观", "圍觀", "吃瓜"),
        pinyins = setOf("yanjing", "toukan", "weiguan", "chigua"),
        emojis = listOf("👀", "🍉", "🤭"),
        kaomoji = listOf("→_→", "←_←")
    ),
    ExpressiveTriggerRule(
        words = setOf("闭嘴", "閉嘴", "保密", "嘘", "噓"),
        pinyins = setOf("bizui", "baomi"),
        emojis = listOf("🤫", "🤐"),
        kaomoji = listOf("(・_・;)")
    ),
    ExpressiveTriggerRule(
        words = setOf("得意", "偷笑", "坏笑", "壞笑"),
        pinyins = setOf("deyi", "touxiao", "huaixiao"),
        emojis = listOf("😏", "🤭", "😈"),
        kaomoji = listOf("(￣▽￣)", "(￣ー￣)")
    ),
    ExpressiveTriggerRule(
        words = setOf("晚霞", "星星眼", "厉害了", "哇"),
        pinyins = setOf("xingxingyan"),
        emojis = listOf("🤩", "✨"),
        kaomoji = listOf("(≧▽≦)", "ヾ(≧▽≦*)o")
    ),
    ExpressiveTriggerRule(
        words = setOf("看书", "看書", "阅读", "閱讀"),
        pinyins = setOf("kanshu", "yuedu"),
        emojis = listOf("📖", "📚", "🤓"),
        kaomoji = listOf("(☆▽☆)")
    ),
    ExpressiveTriggerRule(
        words = setOf("礼物", "禮物", "惊喜", "驚喜"),
        pinyins = setOf("liwu", "jingxi"),
        emojis = listOf("🎁", "🎉", "✨"),
        kaomoji = listOf("(*≧∀≦*)")
    ),
    ExpressiveTriggerRule(
        words = setOf("冠军", "冠軍", "胜利", "勝利", "赢了", "贏了"),
        pinyins = setOf("guanjun", "shengli", "yingle"),
        emojis = listOf("🏆", "🥇", "🎉"),
        kaomoji = listOf("\\(^o^)/", "(*≧▽≦)b")
    )
)

private val wordToRules: Map<String, List<ExpressiveTriggerRule>> = buildMap {
    for (rule in expressiveTriggerRules) {
        for (word in rule.words) {
            val existing = get(word)
            if (existing == null) {
                put(word, listOf(rule))
            } else {
                put(word, existing + rule)
            }
        }
    }
}

private val pinyinToRules: Map<String, List<ExpressiveTriggerRule>> = buildMap {
    for (rule in expressiveTriggerRules) {
        for (py in rule.pinyins) {
            val existing = get(py)
            if (existing == null) {
                put(py, listOf(rule))
            } else {
                put(py, existing + rule)
            }
        }
    }
}

private fun normalizePinyinQuery(rawPreedit: String): String {
    if (rawPreedit.isEmpty()) return ""
    val sb = StringBuilder(rawPreedit.length)
    for (ch in rawPreedit) {
        if (ch == '\'' || ch == ' ' || ch == '-' || ch in '1'..'5') continue
        if (ch in 'a'..'z' || ch in 'A'..'Z') {
            sb.append(ch.lowercaseChar())
        } else {
            return ""
        }
    }
    return if (sb.length >= 2) sb.toString() else ""
}

private fun prioritizeRecents(pool: List<String>, recents: List<String>): List<String> {
    if (recents.isEmpty() || pool.size <= 1) return pool
    val recentRank = HashMap<String, Int>(recents.size)
    recents.forEachIndexed { idx, item ->
        if (!recentRank.containsKey(item)) {
            recentRank[item] = idx
        }
    }
    return pool.sortedBy { item -> recentRank[item] ?: Int.MAX_VALUE }
}

private fun mergeBalanced(
    emojis: List<String>,
    kaomoji: List<String>,
    existingTexts: Set<String>,
    maxResults: Int
): List<String> {
    val result = ArrayList<String>(maxResults)
    val seen = HashSet<String>(existingTexts.size + maxResults)
    seen.addAll(existingTexts)

    val uniqueEmojis = emojis.filter { it !in seen }.distinct()
    val uniqueKaomoji = kaomoji.filter { it !in seen }.distinct()

    val emojiHead = uniqueEmojis.take(2)
    val kaomojiHead = uniqueKaomoji.take(2)
    for (item in emojiHead) {
        if (result.size < maxResults && seen.add(item)) result.add(item)
    }
    for (item in kaomojiHead) {
        if (result.size < maxResults && seen.add(item)) result.add(item)
    }
    for (item in uniqueEmojis.drop(emojiHead.size)) {
        if (result.size < maxResults && seen.add(item)) result.add(item)
    }
    for (item in uniqueKaomoji.drop(kaomojiHead.size)) {
        if (result.size < maxResults && seen.add(item)) result.add(item)
    }
    return result
}

private fun fillFromMetaPool(
    recents: List<String>,
    defaults: List<String>,
    existingTexts: Set<String>,
    maxResults: Int,
    predicate: (String) -> Boolean
): List<String> {
    val result = ArrayList<String>(maxResults)
    val seen = HashSet<String>(existingTexts.size + maxResults)
    seen.addAll(existingTexts)
    for (item in recents) {
        if (predicate(item) && seen.add(item)) {
            result.add(item)
            if (result.size >= maxResults) return result
        }
    }
    for (item in defaults) {
        if (predicate(item) && seen.add(item)) {
            result.add(item)
            if (result.size >= maxResults) return result
        }
    }
    return result
}

/**
 * Pure-JVM semantic matcher suggesting curated Emoji and Kaomoji candidates from the top
 * Chinese candidates or exact normalized Pinyin/shorthand preedit queries.
 */
public object ExpressiveTriggerCatalog {
    public const val DEFAULT_MAX_SUGGESTIONS: Int = 4

    @Suppress("LongParameterList")
    public fun matchCandidates(
        topCandidateTexts: List<String>,
        rawPreedit: String,
        recentEmojis: List<String> = emptyList(),
        recentKaomoji: List<String> = emptyList(),
        existingTexts: Set<String> = emptySet(),
        isEmojiSupported: (String) -> Boolean = { true },
        maxResults: Int = DEFAULT_MAX_SUGGESTIONS
    ): List<String> {
        val safeMax = maxResults.coerceAtLeast(0)
        if (safeMax == 0) return emptyList()

        val headWords = topCandidateTexts.take(2)
        val normalizedPinyin = normalizePinyinQuery(rawPreedit)
        resolveMetaMatches(
            headWords = headWords,
            normalizedPinyin = normalizedPinyin,
            recentEmojis = recentEmojis,
            recentKaomoji = recentKaomoji,
            existingTexts = existingTexts,
            isEmojiSupported = isEmojiSupported,
            maxResults = safeMax
        )?.let { return it }

        val matchedRules = collectMatchedRules(headWords, normalizedPinyin)
        if (matchedRules.isEmpty()) return emptyList()

        val (emojiPool, kaomojiPool) = collectMatchedPools(matchedRules, isEmojiSupported)
        if (emojiPool.isEmpty() && kaomojiPool.isEmpty()) return emptyList()

        return mergeBalanced(
            emojis = prioritizeRecents(emojiPool, recentEmojis),
            kaomoji = prioritizeRecents(kaomojiPool, recentKaomoji),
            existingTexts = existingTexts,
            maxResults = safeMax
        )
    }

    @Suppress("LongParameterList")
    private fun resolveMetaMatches(
        headWords: List<String>,
        normalizedPinyin: String,
        recentEmojis: List<String>,
        recentKaomoji: List<String>,
        existingTexts: Set<String>,
        isEmojiSupported: (String) -> Boolean,
        maxResults: Int
    ): List<String>? = when {
        headWords.any { it in metaKaomojiWords } || normalizedPinyin in metaKaomojiPinyins ->
            fillFromMetaPool(
                recents = recentKaomoji,
                defaults = defaultMetaKaomoji,
                existingTexts = existingTexts,
                maxResults = maxResults,
                predicate = ExpressiveCatalog::isKnownKaomoji
            )
        headWords.any { it in metaEmojiWords } || normalizedPinyin in metaEmojiPinyins ->
            fillFromMetaPool(
                recents = recentEmojis,
                defaults = defaultMetaEmojis,
                existingTexts = existingTexts,
                maxResults = maxResults,
                predicate = { ExpressiveCatalog.isKnownEmoji(it) && isEmojiSupported(it) }
            )
        else -> null
    }

    private fun collectMatchedPools(
        matchedRules: List<ExpressiveTriggerRule>,
        isEmojiSupported: (String) -> Boolean
    ): Pair<List<String>, List<String>> {
        val emojiPool = LinkedHashSet<String>()
        val kaomojiPool = LinkedHashSet<String>()
        for (rule in matchedRules) {
            emojiPool.addAll(rule.emojis.filter { ExpressiveCatalog.isKnownEmoji(it) && isEmojiSupported(it) })
            kaomojiPool.addAll(rule.kaomoji.filter(ExpressiveCatalog::isKnownKaomoji))
        }
        return emojiPool.toList() to kaomojiPool.toList()
    }

    private fun collectMatchedRules(headWords: List<String>, normalizedPinyin: String): List<ExpressiveTriggerRule> {
        val matched = LinkedHashSet<ExpressiveTriggerRule>()
        for (word in headWords) {
            val trimmed = word.trim()
            wordToRules[trimmed]?.let(matched::addAll)
        }
        if (normalizedPinyin.isNotEmpty()) {
            pinyinToRules[asciiLowercase(normalizedPinyin)]?.let(matched::addAll)
        }
        return matched.toList()
    }

    internal fun allReferencedItems(): Pair<Set<String>, Set<String>> {
        val emojis = LinkedHashSet<String>(defaultMetaEmojis)
        val kaomoji = LinkedHashSet<String>(defaultMetaKaomoji)
        for (rule in expressiveTriggerRules) {
            emojis.addAll(rule.emojis)
            kaomoji.addAll(rule.kaomoji)
        }
        return emojis to kaomoji
    }
}
