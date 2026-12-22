package com.pighoush.g9remote

import android.content.Context

/**
 * 档位台账：只记相机**实际报回来的值**。
 *
 * 为什么不再拿 allmenu 当档位表：
 *   · allmenu 的 cmd_value 是"菜单里有哪些项"，不是"这台机器当前能写哪些值"。
 *     iso 那段里 100/125/160 带 L 前缀（扩展低感档），而机身"ISO 增量"设成 1EV 时，
 *     写 1000 会被相机就近弹到 800、写 1250 弹到 1600、写 2000 弹到 1600——相机回 ok
 *     但值是它自己选的。allmenu 永远列 27 项，跟这个无关。
 *   · 快门 shtrspeed 更彻底：allmenu 里连这个 cmd_type 都没有，任何"快门档位表"
 *     都只能靠读回来的真实值攒，自推的表就是编的。
 *
 * 所以台账只做一件事：把 getsetting 读到的每个值记下来、去重、按相机语义排序、持久化。
 * 台账空的时候界面就老实说"还没学到"，不假装知道。
 */
class GearStore(context: Context) {

    private val sp = context.getSharedPreferences("gear_ledger", Context.MODE_PRIVATE)

    /** 记一条读回来的值；true 表示这是新学到的 */
    fun learn(type: String, raw: String): Boolean {
        val v = raw.trim()
        if (v.isEmpty()) return false
        val cur = list(type)
        if (cur.contains(v)) return false
        val next = (cur + v).sortedWith(comparatorFor(type))
        sp.edit().putString(type, next.joinToString(SEP)).apply()
        return true
    }

    /** 取档位列表：每次返回前按当前规则重排，历史遗留顺序也能自动纠正 */
    fun list(type: String): List<String> =
        sp.getString(type, "").orEmpty().split(SEP).filter { it.isNotEmpty() }
            .sortedWith(comparatorFor(type))

    fun clear(type: String) = sp.edit().remove(type).apply()

    // ------------------------------------------------------------ 拒写名单
    //
    // 为什么还要一份"黑名单"：仅靠台账只能记"读到过什么"，记不住"这台不给写什么"。
    // G9 写不进的档会回 err_reject（例如 ISO 增量为 1EV 时写 4000），不记下来的话
    // 每次重建面板又会把这些档摆回去，用户就得一次次点、一次次被拒。
    // 口径：**只有相机明确回 err_reject 才进名单**，被吸附（回 ok 但值变了）不算——
    // 吸附说明这档是活的，只是机身就近选了邻近档。

    fun block(type: String, raw: String) {
        val v = raw.trim()
        if (v.isEmpty()) return
        val cur = blocked(type)
        if (v in cur) return
        sp.edit().putString(badKey(type), (cur + v).joinToString(SEP)).apply()
    }

    fun blocked(type: String): Set<String> =
        sp.getString(badKey(type), "").orEmpty().split(SEP).filter { it.isNotEmpty() }.toSet()

    fun clearBlocked(type: String) = sp.edit().remove(badKey(type)).apply()

    // ------------------------------------------------------------ ISO 步进
    //
    // 协议里没有"ISO 增量（1/3EV / 1EV）"这个可读项（allmenu 的 37 个 cmd_type 里没有），
    // 所以只能拿一次试写反推：写 250（1EV 档下不存在的值），能被收下就是 1/3 步进。
    // 结论持久化，一台机器只测一次。

    fun isoStep(): String? = sp.getString(KEY_ISO_STEP, null)

    fun setIsoStep(step: String) = sp.edit().putString(KEY_ISO_STEP, step).apply()

    private fun badKey(type: String) = "$type#bad"

    /**
     * iso 升序（auto/i_iso 排最前）；
     * shtrspeed 按 APEX 分子排，但显示顺序要"从快到慢"，所以取负——raw 越大快门越慢。
     * 其余（whitebalance 之类）按字典序，稳定可预期。
     */
    private fun comparatorFor(type: String) = Comparator<String> { a, b ->
        if (type == "iso" || type == "shtrspeed") {
            numericKey(type, a).compareTo(numericKey(type, b))
        } else {
            a.compareTo(b)
        }
    }

    private fun numericKey(type: String, v: String): Double = when (type) {
        "iso" -> when (v) {
            "auto" -> -2.0
            "i_iso" -> -1.0
            else -> v.toDoubleOrNull() ?: 1e9
        }
        // 慢门相机报的是 16 位补码（64256/256 其实是 -1280），必须按有符号排，
        // 否则 32 秒会被排到 1/8000 前面。存的原样保留，写入照相机自己报的格式写。
        "shtrspeed" -> -(Apex.signedNum(v) ?: 0.0)
        else -> 0.0
    }

    private companion object {
        const val SEP = "|"
        const val KEY_ISO_STEP = "meta#iso_step"
    }
}
