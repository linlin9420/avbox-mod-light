package com.github.tvbox.osc.api

import com.github.catvod.utils.Prefers
import com.github.tvbox.osc.bean.SourceBean

/**
 * 2.59 源管理（借 DrpyHiker 源收藏/屏蔽/tag 思路）：
 * 收藏源在换源列表置顶；屏蔽源不进换源列表、搜索也不搜它（不删源，
 * 随时解除）；tag 按源类型自动归类（py/js/xbpq/xyq/jar/小程序/在线）。
 * 按源 key 存，换配置同 key 仍生效。
 */
object SourceManageStore {

    private const val PREF_FAV = "source_fav_keys"
    private const val PREF_BLOCKED = "source_blocked_keys"

    @Volatile
    private var favCache: Set<String>? = null

    @Volatile
    private var blockedCache: Set<String>? = null

    private fun load(pref: String): Set<String> =
        Prefers.getString(pref)
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun favKeys(): Set<String> = favCache ?: load(PREF_FAV).also { favCache = it }

    fun blockedKeys(): Set<String> =
        blockedCache ?: load(PREF_BLOCKED).also { blockedCache = it }

    fun isFav(key: String?): Boolean = !key.isNullOrEmpty() && key in favKeys()

    fun isBlocked(key: String?): Boolean = !key.isNullOrEmpty() && key in blockedKeys()

    fun setFav(key: String, fav: Boolean) {
        val next = if (fav) favKeys() + key else favKeys() - key
        favCache = next
        Prefers.put(PREF_FAV, next.joinToString("\n"))
    }

    fun setBlocked(key: String, blocked: Boolean) {
        val next = if (blocked) blockedKeys() + key else blockedKeys() - key
        blockedCache = next
        Prefers.put(PREF_BLOCKED, next.joinToString("\n"))
        try {
            ApiConfig.get().invalidateSearchSourceList()
        } catch (_: Throwable) {
        }
    }

    /** 源类型 tag：换源列表筛选行用。 */
    fun tagOf(bean: SourceBean): String {
        val api = (bean.api ?: "").trim()
        val ext = (bean.ext ?: "").trim()
        val name = bean.name ?: ""
        return when {
            api.startsWith("hk://") || name.contains("[hk]") -> "小程序"
            api.endsWith(".py", true) || ext.endsWith(".py", true) ||
                api.contains("py", true) && api.startsWith("csp_") && name.contains("[py]") -> "py"
            name.contains("[py]") -> "py"
            name.contains("xbpq", true) || api.contains("xbpq", true) -> "xbpq"
            name.contains("xyq", true) || api.contains("xyq", true) -> "xyq"
            api.endsWith(".js", true) || name.contains("[js]", true) -> "js"
            bean.type == 3 -> "网页"
            bean.type == 1 -> "采集"
            bean.type == 4 -> "T4"
            else -> "在线"
        }
    }

    /**
     * 屏蔽搜专用分类判定（与 tagOf 解耦，避免 tagOf 的"py 优先"陷阱）。
     * 只返回屏蔽搜关心的两类："网页" / "小程序" / null（其他类型不参与屏蔽）。
     *
     * 小程序：api 以 hk:// 开头，或名字/扩展名带 [hk] / hk 标记。
     * 网页  ：type==3（网页源），且不是 py/js/hk 等脚本源（避免把 py 源误判成网页）。
     *         同时兼容 api 为 http(s) 裸网址的网页源。
     *
     * 用多重特征命中，宁可多判也不错判，保证屏蔽一定生效。
     */
    fun blockedCategoryOf(bean: SourceBean): String? {
        val api = (bean.api ?: "").trim()
        val ext = (bean.ext ?: "").trim()
        val name = bean.name ?: ""

        // 小程序判定
        val isMiniApp = api.startsWith("hk://", true) ||
            name.contains("[hk]", true) ||
            ext.contains("[hk]", true)
        if (isMiniApp) return "小程序"

        // 脚本源判定（这些不是"网页"，不能算网页）
        val isScript = api.endsWith(".py", true) || ext.endsWith(".py", true) ||
            name.contains("[py]", true) ||
            api.endsWith(".js", true) || name.contains("[js]", true) ||
            api.contains("xbpq", true) || name.contains("xbpq", true) ||
            api.contains("xyq", true) || name.contains("xyq", true) ||
            (api.contains("py", true) && api.startsWith("csp_"))
        if (isScript) return null

        // 网页判定：type==3，或 api 是 http(s) 且不是脚本
        val looksLikeWeb = bean.type == 3 ||
            api.startsWith("http://", true) || api.startsWith("https://", true) ||
            api.equals("web", true) || api.startsWith("browser://", true)
        if (looksLikeWeb) return "网页"

        return null
    }

    /**
     * 屏蔽搜统一入口（三层兜底，所有调用点只调这一个，杜绝各处逻辑不一致）：
     *
     * 第 1 层 独立分类判定 blockedCategoryOf（不受 tagOf 优先级陷阱影响）
     * 第 2 层 tagOf 传统判定（保持原有语义，兼容老分类）
     * 第 3 层 特征直判兜底：即使前两层都返回 null，再按 api/name/ext 明文特征兜一次
     *         （防止某些源的 type/ext 异常、或名称标记不规范导致漏判）
     *
     * @return true 表示该源应被屏蔽、不参与搜索/不出现在站点列表
     */
    fun shouldBlockSearch(bean: SourceBean, blockedTypes: Set<String>): Boolean {
        if (blockedTypes.isEmpty()) return false

        // 第 1 层：独立分类
        val byCategory = blockedCategoryOf(bean)
        if (byCategory != null && byCategory in blockedTypes) return true

        // 第 2 层：tagOf
        val byTag = tagOf(bean)
        if (byTag in blockedTypes) return true

        // 第 3 层：明文特征兜底（仅当屏蔽类型里确实包含该分类时才生效）
        val api = (bean.api ?: "").trim()
        val ext = (bean.ext ?: "").trim()
        val name = bean.name ?: ""
        if ("\u5c0f\u7a0b\u5e8f" in blockedTypes) {
            if (api.startsWith("hk://", true) ||
                api.contains("hk://", true) ||
                name.contains("[hk]", true) ||
                ext.contains("[hk]", true) ||
                name.contains("\u5c0f\u7a0b\u5e8f", true)
            ) return true
        }
        if ("\u7f51\u9875" in blockedTypes) {
            if (bean.type == 3 && !api.endsWith(".py", true) && !api.endsWith(".js", true) &&
                !name.contains("[py]", true) && !name.contains("[js]", true)
            ) return true
            if (api.startsWith("http://", true) || api.startsWith("https://", true) ||
                api.startsWith("browser://", true) || api.equals("web", true)
            ) {
                // http(s) 裸网址源，若非明确脚本源，按网页处理
                val isScriptLike = api.endsWith(".py", true) || api.endsWith(".js", true) ||
                    name.contains("[py]", true) || name.contains("[js]", true)
                if (!isScriptLike) return true
            }
        }
        return false
    }
}
