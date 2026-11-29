package com.neethu.aiavatar_xr

/**
 * 设置页 AI 四态状态行的**归属仲裁正本**(阶段3 遗留 #8 收口;docs/xr-app-feature-
 * port-plan.md stage3 §7「状态行归属届时理清」):共享 [XrApplyStatusMachine] 被
 * AI 配置保存链与人物切换事务**双方认领**(char activate 先 requestSave 认领,
 * 见 [XrCharacterTx] 类 KDoc「认领先行」),机器本身没有 owner 字段——人物事务
 * 在途时,机器上的 SAVED/APPLYING/APPLIED/FAILED 描述的是**人物事务**的推进,
 * 不是「AI 配置保存」;这段窗口内 AI 四态文案(已保存/正在应用…/已生效/失败)
 * 渗到设置页 = 语义张冠李戴(用户没保存过 AI 配置却看到「已生效」)。
 *
 * 仲裁规则(纯 JVM,零 Android 依赖,[XrStatusOwnerTest] 五相位 × 双布尔全矩阵锁定):
 * - [charTxInFlight]=true → 恒 null:人物事务认领共享状态机期间,设置页状态行
 *   隐藏(AI 四态行不渗;人物事务自己的推进另有 charTxDescribe 缝渲染在人物页);
 * - false → [XrApplyStatus.statusLine] 原文;IDLE(空串)转 null(页面隐藏该行,
 *   与既有「IDLE 隐藏」渲染语义一致)。
 *
 * 已知残留(如实声明,不扩):**ctx 操作(上下文切换/新建/删除)同样认领共享
 * 状态机**,其窗口内四态行也会渗到设置页——本正本只收口了 char 事务一族,因为
 * 机器无 owner 字段,ctx 在途无法从状态快照判别(扩 owner 字段 = 状态机 API 面
 * 变更,归后续分片);缺陷范围与本收口前相同,不因本收口劣化。
 */
object XrStatusOwner {

    /**
     * 设置页 AI 四态状态行的渲染输入(null = 页面隐藏状态行):
     * [charTxInFlight] = 人物事务在途快照(宿主经 [XrCharacterTx.State] 现读:
     * Idle/Applied/Failed 之外即在途)。
     */
    fun settingsStatusLine(status: XrApplyStatus, charTxInFlight: Boolean): String? =
        if (charTxInFlight) {
            null
        } else {
            status.statusLine().takeIf { it.isNotBlank() }
        }
}
