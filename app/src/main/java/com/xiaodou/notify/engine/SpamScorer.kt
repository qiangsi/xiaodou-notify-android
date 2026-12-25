package com.xiaodou.notify.engine

import com.xiaodou.notify.data.AiFeedback
import kotlin.math.roundToInt

/**
 * 离线骚扰打分器（本地启发式 + 标注学习）。完全在设备本地运行，不联网、不上传。
 *
 * v1.7.35 修复验收报告「SpamScorer 全部」：
 *  1) 词表去重（原「中奖」重复双计）；
 *  2) 标注偏置按 90 天线性衰减、至少 3 个样本才生效、幅度封顶 ±24（原 2 条 ±40 永不过期）；
 *  3) 中文 2-gram 分词，中文营销短语能真正被学成词；
 *  4) modelFor 缓存模型，不再每条通知重建模型；maybeLearn 结果进入缓存（原「假学习」）；
 *  5) 阈值下限在 Prefs.aiThreshold 收紧到 50~100，不能拖到 0。
 */
object SpamScorer {

    private val SPAM_WORDS = listOf(
        "免费", "领取", "红包", "优惠", "折扣", "特价", "秒杀", "抢购", "限时", "仅剩",
        "中奖", "一等奖", "奖金", "现金", "返现", "返利", "佣金", "兼职", "日入", "躺赚",
        "贷款", "额度", "借款", "分期", "低息", "信用卡", "额度提升", "提额",
        "发票", "代开", "恭喜", "点击", "立即", "马上", "速来", "不要再错过",
        "推广", "广告", "营销", "促销", "爆款", "清仓", "甩卖", "团购", "拼团", "砍价",
        "投资", "炒股", "荐股", "博彩", "彩票", "赌", "成人", "约会", "美女"
    ).distinct()

    private val NORMAL_HINT = listOf("验证码", "快递", "已发货", "签收", "取件码", "到账", "转账")

    data class Model(val appSpamBias: Map<String, Int>, val spamTokens: Set<String>)

    /** 模型缓存：签名由样本数量与首末条 id/时间组成，标注变化时自然失效 */
    @Volatile
    private var cachedModel: Model? = null

    @Volatile
    private var cachedKey: String = ""

    fun modelFor(feedback: List<AiFeedback>, decrypt: (String) -> String): Model {
        val key = "${feedback.size}:${feedback.firstOrNull()?.id}:${feedback.firstOrNull()?.timestamp}:${feedback.lastOrNull()?.id}"
        val hit = cachedModel
        if (hit != null && cachedKey == key) return hit
        val built = buildModel(feedback, decrypt)
        cachedKey = key
        cachedModel = built
        return built
    }

    /** 兼容原调用方：两参签名 + trailing lambda */
    fun buildModel(feedback: List<AiFeedback>, decrypt: (String) -> String): Model =
        buildModelAt(feedback, decrypt, System.currentTimeMillis())

    /** 从标注样本构建轻量模型；now 显式注入以便单测验证时间衰减 */
    fun buildModelAt(feedback: List<AiFeedback>, decrypt: (String) -> String, now: Long): Model {
        val spamByApp = mutableMapOf<String, Float>()
        val normalByApp = mutableMapOf<String, Float>()
        val samplesByApp = mutableMapOf<String, Int>()
        val tokens = mutableSetOf<String>()
        feedback.forEach { f ->
            val ageDays = ((now - f.timestamp) / 86_400_000L).coerceAtLeast(0)
            val weight = (1f - ageDays / 90f).coerceIn(0.2f, 1f)
            samplesByApp[f.packageName] = (samplesByApp[f.packageName] ?: 0) + 1
            if (f.label == 1) {
                spamByApp[f.packageName] = (spamByApp[f.packageName] ?: 0f) + weight
                tokens += tokenize(decrypt(f.textEnc))
            } else {
                normalByApp[f.packageName] = (normalByApp[f.packageName] ?: 0f) + weight
            }
        }
        val bias = mutableMapOf<String, Int>()
        (spamByApp.keys + normalByApp.keys).forEach { pkg ->
            val s = spamByApp[pkg] ?: 0f
            val n = normalByApp[pkg] ?: 0f
            val samples = samplesByApp[pkg] ?: 0
            // 分母用「未衰减样本数」而非 (s+n)：等比例衰减不会改变比例，
            // 只有对固定基准取加权差，旧标注的偏置才会真正变小。
            if (samples >= 3 && s + n > 0) {
                bias[pkg] = ((s - n) / samples.coerceAtLeast(3) * 24).roundToInt()
            }
        }
        return Model(bias, tokens)
    }

    /** 返回 0~100 的骚扰概率 */
    fun score(title: String, text: String, packageName: String, model: Model): Int {
        val all = "$title $text"
        var s = 0
        s += (SPAM_WORDS.count { all.contains(it) } * 18).coerceAtMost(70)
        // 学到的词（含中文 2-gram）权重调低并封顶，避免常见双字组合刷分
        val learnedHits = model.spamTokens.count { token -> token.length >= 2 && all.contains(token) }
        s += (learnedHits * 5).coerceAtMost(15)
        s += model.appSpamBias[packageName] ?: 0
        if (NORMAL_HINT.any { all.contains(it) }) s -= 30
        // 仅 ASCII 字母数字短文本才是验证码特征；中文短文本不得被误降权
        val trimmed = all.trim()
        if (trimmed.length <= 8 && trimmed.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }) s -= 20
        return s.coerceIn(0, 100)
    }

    /** 英文/数字词 + 中文 2-gram，让中文营销短语能被学习 */
    private fun tokenize(text: String): List<String> {
        val out = mutableListOf<String>()
        out += text.split(Regex("[^\\u4e00-\\u9fa5A-Za-z0-9]+")).filter { it.length in 2..8 }
        Regex("[\\u4e00-\\u9fa5]{2,}").findAll(text).forEach { m ->
            val seg = m.value
            for (i in 0..seg.length - 2) out += seg.substring(i, i + 2)
        }
        return out.distinct().take(40)
    }
}
