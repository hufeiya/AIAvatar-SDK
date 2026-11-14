package com.neethu.corelib.xr

import java.util.concurrent.atomic.AtomicReference

/**
 * 加载互斥门（纯 JVM,可单测;XrAvatarMount.loadAvatarFromAssetsAsync 的状态
 * 基座）:同一挂载同一时刻只允许一个加载任务。状态机 `IDLE → LOADING → IDLE`:
 * - [tryBegin] CAS IDLE→LOADING,成功者获得唯一加载权,失败者被拒（不排队,
 *   调用方如实告警——XR 启动期不存在并发加载的合法场景,排队反而掩盖装配错）;
 * - [markFinished] CAS LOADING→IDLE,**仅赢家**在加载收尾时调用一次
 *   （成功/失败都要调,门才会重开）;非 LOADING 态调用返回 false（防御重复
 *   mark）。
 *
 * 线程模型:begin 在调用方线程（主线程）,markFinished 在加载线程 finally——
 * 两处都是 CAS,无锁;门本身不传递 happens-before（回调经主线程 Handler post
 * 建立,见 async KDoc）。
 */
class XrAvatarLoadGate {

    /** 门状态（LOADING = 有任务在跑）。 */
    enum class State { IDLE, LOADING }

    private val state = AtomicReference(State.IDLE)

    /** 当前门状态（观测用）。 */
    val currentState: State get() = state.get()

    /** 是否正在加载。 */
    val isLoading: Boolean get() = state.get() == State.LOADING

    /** CAS IDLE→LOADING:true = 获得唯一加载权。 */
    fun tryBegin(): Boolean = state.compareAndSet(State.IDLE, State.LOADING)

    /** CAS LOADING→IDLE:true = 门已重开;false = 非 LOADING 态（重复 mark/未 begin）。 */
    fun markFinished(): Boolean = state.compareAndSet(State.LOADING, State.IDLE)
}
