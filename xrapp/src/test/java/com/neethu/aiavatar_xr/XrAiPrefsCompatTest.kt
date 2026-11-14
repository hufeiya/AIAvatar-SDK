package com.neethu.aiavatar_xr

import android.content.SharedPreferences
import com.neethu.avatarcompanion.ai.AiChatPrefs
import com.neethu.avatarcompanion.ai.AiProvider
import com.neethu.avatarcompanion.ai.AsrEngine
import com.neethu.avatarcompanion.ai.VoicePrefs
import com.neethu.avatarcompanion.ai.loadAiPrefs
import com.neethu.avatarcompanion.ai.loadVoicePrefs
import com.neethu.avatarcompanion.ai.saveAiPrefs
import com.neethu.avatarcompanion.ai.saveVoicePrefs
import com.neethu.orchestrator.facade.ChatProvider
import com.neethu.orchestrator.facade.TtsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM 内存 SharedPreferences 桩(与 avatar-companion 测试同款;SharedPreferences
 * 是接口,内存实现即可在纯 JVM 单测里跑 XrAiPrefs 读路径)。
 */
private class InMemorySharedPreferences : SharedPreferences {
    val map = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, Any?> = map.toMutableMap()
    override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String): Boolean = map.containsKey(key)
    override fun edit(): SharedPreferences.Editor = EditorImpl()
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class EditorImpl : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()
        private var clearAll = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { pending[key] = values; return this }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor { pending[key] = value; return this }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { pending[key] = value; return this }
        override fun remove(key: String): SharedPreferences.Editor { removals.add(key); return this }
        override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
        override fun commit(): Boolean { applyNow(); return true }
        override fun apply() { applyNow() }
        private fun applyNow() {
            if (clearAll) map.clear()
            removals.forEach { map.remove(it) }
            pending.forEach { (k, v) -> if (v != null) map[k] = v else map.remove(k) }
        }
    }
}

/**
 * 共享 AI 配置编解码(:avatar-companion loadAiPrefs/saveAiPrefs)与 XR 侧
 * [XrAiPrefs] 的**同键同默认值**兼容对照(docs/xr-app-feature-port-plan.md
 * §4.1「对照 XrAiPrefs 同键同默认值做兼容测试」的 XR 半边;手机侧基线在
 * avatar-companion 的 AiPrefsCodecTest)。
 *
 * 对照模型:push-api-keys 脚本按包名+prefs 名(demo_settings)向两端写同一套键
 * ——同一份磁盘数据,共享层读出的 AiChatPrefs 与 XrAiPrefs 读出的字段必须
 * 一致;**已知且刻意保留的差异**单独成测(legacy 迁移只 app 做;就绪判定口径
 * 不同)。XrAiPrefs 构造器私有(生产走 load(context)),测试经反射以桩 prefs
 * 构建——XrAiPrefs 本体零改动。
 */
class XrAiPrefsCompatTest {

    /** 桩 prefs 直接构建 XrAiPrefs(反射过私有构造;读路径与生产一致)。 */
    private fun xrView(sp: InMemorySharedPreferences): XrAiPrefs {
        val ctor = XrAiPrefs::class.java.getDeclaredConstructor(SharedPreferences::class.java)
        ctor.isAccessible = true
        return ctor.newInstance(sp) as XrAiPrefs
    }

    /** 同一份桩 prefs 的两个读面:共享 AiChatPrefs / XrAiPrefs。 */
    private fun bothViews(sp: InMemorySharedPreferences): Pair<AiChatPrefs, XrAiPrefs> =
        loadAiPrefs(sp) to xrView(sp)

    // ── prefs 文件名契约(push-api-keys 第二参数默认值)────────────────────
    @Test
    fun `xr prefs file name is demo_settings`() {
        assertEquals("demo_settings", XrAiPrefs.PREFS_NAME)
    }

    // ── 空 prefs:同键同默认值逐字段对拍 ───────────────────────────────────
    @Test
    fun `fresh prefs - shared defaults match XrAiPrefs field by field`() {
        val (p, xr) = bothViews(InMemorySharedPreferences())
        assertEquals("SILICONFLOW", p.provider.name); assertEquals("SILICONFLOW", xr.provider.name)
        assertEquals("", p.llmModel); assertEquals("", xr.llmModel)
        assertEquals("", p.customBaseUrl); assertEquals("", xr.customBaseUrl)
        assertEquals(true, p.ttsSameProvider); assertEquals(true, xr.ttsSameProvider)
        assertEquals("SILICONFLOW", p.ttsProvider.name); assertEquals("SILICONFLOW", xr.ttsProvider.name)
        assertEquals("", p.ttsModel); assertEquals("", xr.ttsModel)
        assertEquals("OPENAI_COMPATIBLE", p.ttsEngine.name); assertEquals("OPENAI_COMPATIBLE", xr.ttsEngine.name)
        assertEquals("", p.voice); assertEquals("", xr.voice)
        assertNull("XR 端 ai_asr_engine 未存过=原样 null", xr.storedAsrEngineName)
        // 派生值
        assertEquals("SILICONFLOW", p.ttsProviderResolved.name); assertEquals("SILICONFLOW", xr.ttsProviderResolved.name)
        assertEquals("OPENAI_COMPATIBLE", p.ttsEngineResolved.name); assertEquals("OPENAI_COMPATIBLE", xr.ttsEngineResolved.name)
        assertEquals("", p.apiKeyForTts()); assertEquals("", xr.apiKeyForTts())
        assertFalse(p.ttsReady); assertFalse(xr.ttsReady)
        // 就绪口径差异(基线⑤,刻意保留):XR llmConfigured 只看 Key(+CUSTOM
        // baseUrl);app isConfigured 还要求 TTS 就绪+解析后模型非空——空数据两端都 false
        assertFalse(p.isConfigured)
        assertFalse(xr.llmConfigured)
    }

    // ── 同一份数据:逐字段对拍 + 6 家 Key 路由对拍 ─────────────────────────
    @Test
    fun `same data - every shared field matches XrAiPrefs`() {
        val sp = InMemorySharedPreferences()
        saveAiPrefs(
            sp,
            AiChatPrefs(
                provider = AiProvider.BAILIAN,
                llmModel = "qwen3.8-27b",
                apiKeySiliconflow = "sk-1",
                apiKeyVolcano = "ark-1",
                apiKeyVolcanoTts = "volc-1",
                apiKeyOpenrouter = "sk-or-1",
                apiKeyDeepseek = "sk-ds-1",
                apiKeyBailian = "sk-bl-1",
                customBaseUrl = "https://relay/v1",
                apiKeyCustom = "custom-1",
                ttsSameProvider = false,
                ttsProvider = AiProvider.VOLCANO,
                ttsModel = "seed-tts-2.0",
                ttsEngine = TtsEngine.OPENAI_COMPATIBLE,
                voice = "zh_female_vv_uranus_bigtts",
            ),
        )
        val (p, xr) = bothViews(sp)

        assertEquals(p.provider.name, xr.provider.name)
        assertEquals(p.llmModel, xr.llmModel)
        assertEquals(p.customBaseUrl, xr.customBaseUrl)
        assertEquals(p.ttsSameProvider, xr.ttsSameProvider)
        assertEquals(p.ttsProvider.name, xr.ttsProvider.name)
        assertEquals(p.ttsModel, xr.ttsModel)
        assertEquals(p.ttsEngine.name, xr.ttsEngine.name)
        assertEquals(p.voice, xr.voice)
        // 派生:解析服务商/引擎 + 双 Key 路由
        assertEquals(p.ttsProviderResolved.name, xr.ttsProviderResolved.name)
        assertEquals(p.ttsEngineResolved.name, xr.ttsEngineResolved.name)
        // TTS 独立到火山:豆包语音那把(ttsSameProvider=false)
        assertEquals("volc-1", xr.apiKeyForTts())
        assertEquals(p.apiKeyForTts(), xr.apiKeyForTts())
        // 逐商 Key 路由对拍(6 家;键名契约的行为化锁定)
        for (ap in AiProvider.entries) {
            assertEquals(
                "Key 路由不一致: $ap",
                p.apiKeyFor(ap),
                xr.apiKeyFor(ChatProvider.valueOf(ap.name)),
            )
        }
        // 就绪判定逐位一致(同引擎解析规则)
        assertEquals(p.ttsReady, xr.ttsReady)
    }

    @Test
    fun `same data - endpoint routing follows each side's rule`() {
        // XR 端点规则:llmBaseUrl=CUSTOM→customBaseUrl.trim();ttsBaseUrl=
        // 独立 TTS 用其端点、同商跟随大模型端点(与 ChatConfig.ttsBaseUrl 同构)
        val sp = InMemorySharedPreferences()
        saveAiPrefs(
            sp,
            AiChatPrefs(
                provider = AiProvider.CUSTOM,
                customBaseUrl = " https://relay/v1 ",
                apiKeyCustom = "k",
                ttsSameProvider = false,
                ttsProvider = AiProvider.OPENROUTER,
            ),
        )
        val (_, xr) = bothViews(sp)
        assertEquals("https://relay/v1", xr.llmBaseUrl)
        assertEquals(ChatProvider.OPENROUTER.baseUrl, xr.ttsBaseUrl)
    }

    @Test
    fun `same data - resolved engine rule parity on deepseek and custom`() {
        // DeepSeek:两端 OPENAI_COMPATIBLE 存值都解析为 EDGE
        run {
            val sp = InMemorySharedPreferences().apply {
                map["ai_provider"] = "DEEPSEEK"
                map["ai_api_key_deepseek"] = "sk-ds"
            }
            val (p, xr) = bothViews(sp)
            assertEquals("EDGE", p.ttsEngineResolved.name)
            assertEquals(p.ttsEngineResolved.name, xr.ttsEngineResolved.name)
            assertTrue(p.ttsReady); assertTrue(xr.ttsReady)
        }
        // 自定义端点同商跟随且未填 TTS 模型名:两端都解析为 EDGE
        run {
            val sp = InMemorySharedPreferences().apply {
                map["ai_provider"] = "CUSTOM"
                map["ai_custom_base_url"] = "https://relay/v1"
                map["ai_api_key_custom"] = "k"
            }
            val (p, xr) = bothViews(sp)
            assertEquals("EDGE", p.ttsEngineResolved.name)
            assertEquals(p.ttsEngineResolved.name, xr.ttsEngineResolved.name)
        }
    }

    // ── ASR 键:两端都读;XR 仅观测引擎名 ─────────────────────────────────
    @Test
    fun `asr keys are shared - xr observes the stored engine name`() {
        val sp = InMemorySharedPreferences()
        saveVoicePrefs(
            sp,
            VoicePrefs(
                asrModel = "Qwen/Qwen3-ASR-1.7B",
                asrEngine = AsrEngine.SYSTEM,
            ),
        )
        assertEquals("Qwen/Qwen3-ASR-1.7B", xrView(sp).asrModel)
        // XR 仅观测存储原值(运行时强制云端链路,XrBrainHost 不读本值做分支)
        assertEquals("SYSTEM", xrView(sp).storedAsrEngineName)
        assertEquals(AsrEngine.SYSTEM, loadVoicePrefs(sp).asrEngine)
    }

    // ── XR 专属键:锚点书留在 XR 自己的存储,共享编解码不触碰 ────────────────
    @Test
    fun `xr anchor book key stays xr-owned and survives shared save`() {
        val sp = InMemorySharedPreferences()
        saveAiPrefs(sp, AiChatPrefs(apiKeySiliconflow = "sk-1"))
        // 模拟 XR 锚点书写入
        sp.map["xr_anchor_book_v1"] = "{\"anchors\":[{\"name\":\"desk\"}]}"
        val xr = xrView(sp)
        assertEquals("{\"anchors\":[{\"name\":\"desk\"}]}", xr.loadAnchorBookJson())
        // AI 配置再次保存(共享编解码)不破坏锚点书
        saveAiPrefs(sp, AiChatPrefs(apiKeySiliconflow = "sk-2"))
        assertEquals("{\"anchors\":[{\"name\":\"desk\"}]}", xr.loadAnchorBookJson())
        // saveAnchorBookJson 走同一 prefs 文件的 XR 键
        xr.saveAnchorBookJson("{}")
        assertEquals("{}", sp.map["xr_anchor_book_v1"])
    }

    // ── 已知差异(基线①②③,legacy 数据两端读出不同;刻意保留)──────────────
    @Test
    fun `legacy data - documented divergences stay put`() {
        val sp = InMemorySharedPreferences().apply {
            map["ai_apiKey"] = "sk-legacy"
            map["ai_baseUrl"] = "https://ark.cn-beijing.volces.com/api/v3"
            map["ai_api_key_volcano"] = "020b5acf-808a" // 旧火山单字段(UUID 形=豆包语音)
        }
        val (p, xr) = bothViews(sp)
        // ① provider:app 按旧 baseUrl 推断火山;XR 无推断,存过才算 → 硅基流动
        assertEquals(AiProvider.VOLCANO, p.provider)
        assertEquals(ChatProvider.SILICONFLOW, xr.provider)
        // ② 硅基流动 key:app 回落旧 ai_apiKey;XR 直接读新键(空)
        assertEquals("sk-legacy", p.apiKeySiliconflow)
        assertEquals("", xr.apiKeyFor(ChatProvider.SILICONFLOW))
        // ③ 火山单 key:app 按 ark-/UUID 形拆两把;XR 原样读进「方舟」位
        assertEquals("", p.apiKeyVolcano)
        assertEquals("020b5acf-808a", p.apiKeyVolcanoTts)
        assertEquals("020b5acf-808a", xr.apiKeyFor(ChatProvider.VOLCANO))
    }

    @Test
    fun `readiness criteria divergence is documented - custom with blank model`() {
        // ⑤ XR llmConfigured=Key(+CUSTOM 必填 baseUrl);app isConfigured 还要
        //    TTS 就绪+解析后模型非空 → 同一份数据「XR 可用手机判未配置」
        val sp = InMemorySharedPreferences()
        saveAiPrefs(
            sp,
            AiChatPrefs(
                provider = AiProvider.CUSTOM,
                customBaseUrl = "https://relay/v1",
                apiKeyCustom = "k",
                // ttsEngine 默认 OPENAI_COMPATIBLE;TTS Key=apiKeyForTts()=apiKeyCustom 非空 → TTS 就绪
            ),
        )
        val (p, xr) = bothViews(sp)
        assertTrue("XR:Key+baseUrl 即视为已配置", xr.llmConfigured)
        assertFalse("手机:解析后模型为空 → 未配置", p.isConfigured)
    }
}
