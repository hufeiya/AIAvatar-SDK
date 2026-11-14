package com.neethu.avatarcompanion.ai.session

import com.neethu.orchestrator.facade.ChatProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [CompanionStores] 的纯 JVM 语义:存储束本体(Room 库/Context)不进 JVM 单测,
 * 可测的是向量化配置这条共享规则正本——Key 路由(硅基流动)、空 Key 降级
 * (null = 检索走关键词路,AvatarSession 契约)与检索模型锁定(v1 换模型会使
 * 存量向量失配,docs/memory-feasibility.md §8 风险 8)。手机端同语义内联在
 * app MainActivity 的注入 lambda(app/src/main/java/com/neethu/aiavatar_sdk/
 * MainActivity.kt「BAAI/bge-m3」处),本测试把两端的共同契约钉在共享层。
 */
class CompanionStoresEmbeddingConfigTest {

    @Test
    fun `blank key yields null config so retrieval degrades to keyword path`() {
        assertNull(CompanionStores.embeddingConfig(""))
        assertNull(CompanionStores.embeddingConfig("   "))
    }

    @Test
    fun `key maps to siliconflow endpoint with the locked embedding model`() {
        val cfg = CompanionStores.embeddingConfig("sk-test")!!
        assertEquals(ChatProvider.SILICONFLOW.baseUrl, cfg.baseUrl)
        assertEquals("sk-test", cfg.apiKey)
        // 模型锁定契约:与手机端 MainActivity 注入的值逐字一致
        assertEquals("BAAI/bge-m3", CompanionStores.EMBEDDING_MODEL)
        assertEquals(CompanionStores.EMBEDDING_MODEL, cfg.model)
    }

    @Test
    fun `surrounding whitespace is trimmed from the key`() {
        assertEquals("sk-test", CompanionStores.embeddingConfig("  sk-test  ")!!.apiKey)
    }
}
