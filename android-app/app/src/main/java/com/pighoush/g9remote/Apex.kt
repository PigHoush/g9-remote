package com.pighoush.g9remote

import java.util.Locale

/**
 * 曝光值换算（松下 cam.cgi 的 APEX 编码）。
 *
 * 相机把快门和光圈都按 **APEX、步进 1/256** 上报：
 *   快门 Tv = raw/256，曝光时间 t = 2^(-Tv)
 *   光圈 Av = raw/256，f/N   N = 2^(Av/2)
 *
 * 上报值是 1/3 档的整数档位，算出来必然带小数，所以要**吸附到标称档位**再显示——
 * 相机自己的屏显也吸附（Av 1280/256 = 5.66，机身标 f/5.6）。
 *
 * 依据（2026-12-21 于 DC-G9 fw3.00 实测，本次探底 probe2）：
 *   shtrspeed="1792/256" → t = 2^-7 = 1/128 → 标称 1/125
 *   focal="1024/256"     → N = 2^2 = f/4.0（挂 8-18/F2.8-4.0，长端正是 f/4.0）
 *
 * **不抄别人的表**：快门与光圈序列按 APEX 自身推导。相机确实不发布这两条序列的
 * 合法值（allmenu 414 条 setsetting 里没有 shtrspeed，也没有光圈），所以只能用算式。
 * 表外的值（B 门等）返回空串，调用方原样显示，不猜。
 */
object Apex {

    /** 标准快门档位（1/3 档），从 1/8000 起；index 18 = 1/125，index 39 = 1 秒，末项 60 秒 */
    private val SHUTTER_STOPS = listOf(
        "1/8000", "1/6400", "1/5000", "1/4000", "1/3200", "1/2500", "1/2000",
        "1/1600", "1/1300", "1/1000", "1/800", "1/640", "1/500", "1/400",
        "1/320", "1/250", "1/200", "1/160", "1/125", "1/100", "1/80", "1/60",
        "1/50", "1/40", "1/30", "1/25", "1/20", "1/15", "1/13", "1/10", "1/8",
        "1/6", "1/5", "1/4", "1/3.2", "1/2.5", "1/2", "1/1.6", "1/1.3",
        "1\"", "1.3\"", "1.6\"", "2\"", "2.5\"", "3.2\"", "4\"", "5\"", "6\"",
        "8\"", "10\"", "13\"", "15\"", "20\"", "25\"", "30\"", "40\"", "50\"", "60\""
    )

    /** 1/8000 那一档的 Tv（其余每档差 1/3） */
    private const val TV_TOP = 13.0

    /** 标准光圈档位（1/3 档） */
    private val F_STOPS = doubleArrayOf(
        1.0, 1.1, 1.2, 1.4, 1.6, 1.8, 2.0, 2.2, 2.5, 2.8, 3.2, 3.5, 4.0, 4.5,
        5.0, 5.6, 6.3, 7.1, 8.0, 9.0, 10.0, 11.0, 13.0, 14.0, 16.0, 18.0, 20.0,
        22.0, 25.0, 29.0, 32.0, 36.0, 40.0, 45.0, 51.0, 57.0, 64.0
    )

    /**
     * "1792/256" → 1792.0；解析不了返回 null。
     *
     * 慢门要当**有符号 16 位**读：G9 长曝光（1 秒以上）会把 APEX 负数用补码报回来，
     * 实测拨到 32 秒时 `shtrspeed` 是 `64256/256`（= -1280），4 秒是 `65024/256`（= -512）。
     * 不转换就会把 64000 当正数，落在档位表外，界面只能吐原始编码，排序也会全乱。
     */
    fun signedNum(raw: String): Double? {
        val v = raw.substringBefore('/').trim().toDoubleOrNull() ?: return null
        return if (v > 32767) v - 65536 else v
    }

    private fun numerator(raw: String): Double? = signedNum(raw)

    /**
     * 快门：`1792/256` → `1/125`，`0/256` → `1"`，`-1536/256` → `60"`。
     * 落在档位表外（B 门等）返回空串。
     */
    fun shutter(raw: String): String {
        val n = numerator(raw) ?: return ""
        val idx = Math.round((TV_TOP - n / 256.0) * 3).toInt()
        return SHUTTER_STOPS.getOrNull(idx) ?: ""
    }

    /** 光圈：`1024/256` → `f/4.0`，`1280/256` → `f/5.6`，`1451/256` → `f/7.1` */
    fun aperture(raw: String): String {
        val n = numerator(raw) ?: return ""
        val exact = Math.pow(2.0, n / 256.0 / 2.0)
        if (exact < 0.5 || exact > 128) return ""
        val snapped = F_STOPS.minByOrNull { Math.abs(it - exact) } ?: return ""
        // 小数位照机身：个位档留一位（f/4.0），两位以上不带小数（f/11）
        return if (snapped < 10) "f/" + String.format(Locale.US, "%.1f", snapped)
        else "f/" + String.format(Locale.US, "%.0f", snapped)
    }

    /** 曝光补偿：`-14/3` → `-4.7`，`0` → `0`，`1/3` → `+0.3`。EV，按三分之一档写 */
    fun ev(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val v: Double = when {
            t.contains('/') -> {
                val a = t.substringBefore('/').toDoubleOrNull() ?: return ""
                val b = t.substringAfter('/').toDoubleOrNull() ?: return ""
                if (b == 0.0) return "" else a / b
            }
            else -> t.toDoubleOrNull() ?: return ""
        }
        val sign = if (v > 0) "+" else ""
        return sign + String.format(Locale.US, "%.1f", v)
    }

    /** 可点的快门档：标称 + 要写给相机的 `分子/256` */
    val shutterOptions: List<Pair<String, String>> by lazy {
        SHUTTER_STOPS.mapIndexed { idx, label -> label to shutterRaw(idx) }
    }

    /**
     * 标称档 → 写回编码，正好是 [shutter] 的逆运算：`raw = (13 - idx/3) * 256`。
     * 实证对齐：index 18 `1/125` → `1792/256`；index 39 `1"` → `0/256`；末项 `60"` → `-1536/256`
     * 三条都与 2026-12-21 探底读到的原值一模一样。
     */
    private fun shutterRaw(idx: Int): String = Math.round((TV_TOP - idx / 3.0) * 256).toString() + "/256"
}
