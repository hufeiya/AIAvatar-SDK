package com.neethu.avatarcompanion.ai.session

import com.neethu.orchestrator.history.RoomConversationStore
import com.neethu.orchestrator.session.AvatarSession

/**
 * 上下文/会话切换的存储交接契约(docs/xr-app-feature-port-plan.md §4.3
 * 「RoomConversationStore 有异步写和内存镜像,切换需明确等待/停止顺序,并
 * 测试进程中断」):切换 = 冲刷旧 store → 关旧会话 → 建新会话,顺序固定——
 *
 * 1. **flush 旧 store**:RoomConversationStore 的内存镜像是读正本、写库异步
 *    (ioScope 串行);[AvatarSession.close] 只打断/停驱动/释放队列,**不等
 *    store**。切换前先 flush,把「进程被杀丢最后一笔」的毫秒级窗口收口为零。
 * 2. **关旧会话**:旧回调/旧轮次随 close 终止,不再写任何 store。
 * 3. **建新会话**:新 contextId → 新 store 实例(AIAvatarSdk.configure 现行
 *    语义),两段历史互不串写。
 *
 * 进程中断安全:flush 完成前被杀 = 至多丢镜像里尚未落库的最后一笔(与历史
 * 行为同窗,契约保留);flush 完成后被杀 = 磁盘必已与镜像一致,新进程按
 * sessionId 完整恢复。跨 store 不共享 ioScope(独立 SupervisorJob),各写各的
 * sessionId 行互不干扰。
 *
 * 手机 :app 的现行接线:会话装配正本在 AIAvatarSdk.configure(身份变化→
 * close 旧 session→为**新 contextId** 新建 store),其内部无法注入挂起点,
 * 故宿主在调用 ensure 前对旧会话执行第 1 步(app AiChatController
 * .flushPendingHistory),第 2/3 步由 configure 完成——顺序与本契约一致。
 * XR 侧尚未注入 store(纯内存历史),接入持久化(计划阶段 3)时按本契约
 * 走 [handOver]。
 */
object ContextHandover {

    /**
     * 按「flush → close 旧 → build 新」执行一次会话交接。[oldSession] 为 null
     * 或其 store 不是 RoomConversationStore(纯内存)时,前两步退化为直接关旧
     * (内存历史无落库等待可言)。
     *
     * @param oldSession 旧会话(null = 首次装配)。
     * @param buildNew 新会话构造(新 contextId → 新 store)。
     * @return 新会话。
     */
    suspend fun handOver(oldSession: AvatarSession?, buildNew: () -> AvatarSession): AvatarSession {
        (oldSession?.conversationStore as? RoomConversationStore)?.flush()
        oldSession?.close()
        return buildNew()
    }
}
