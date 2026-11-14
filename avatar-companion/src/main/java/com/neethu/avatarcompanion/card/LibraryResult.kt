package com.neethu.avatarcompanion.card

/**
 * 卡/书库操作的结果类型(docs/xr-app-feature-port-plan.md §4.2「暴露 Flow 状态
 * 和明确的成功/缺文件/解析失败结果」)。替代旧 demo 库的单一 null 失败面,
 * 让调用方(手机 SAF 导入提示、XR 面板)能区分「文件没了」和「内容不是卡/书」。
 */
sealed interface LibraryResult<out T> {

    /** 操作成功,[value] 为产物(卡条目/书条目/字节)。 */
    data class Success<T>(val value: T) : LibraryResult<T>

    /** 文件缺失或不可读(SAF 流打不开、落盘文件被手动删、assets 缺失)。 */
    data object FileMissing : LibraryResult<Nothing>

    /** 内容不是可解析的角色卡/世界书(与旧实现「返回 null」的用户可见语义一致)。 */
    data object ParseFailed : LibraryResult<Nothing>
}

/** 结果 → 旧 nullable 语义(宿主调用面兼容用);失败一律 null。 */
fun <T> LibraryResult<T>.getOrNull(): T? = (this as? LibraryResult.Success)?.value
