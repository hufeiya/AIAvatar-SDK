package com.neethu.avatarcompanion.ai

/**
 * ASR 平台能力缝（docs/xr-app-feature-port-plan.md §4.1「由平台能力对象决定
 * ASR 可用性」）：共享层只表达「偏好存了哪个引擎」（[VoicePrefs.asrEngine]，
 * prefs 键 ai_asr_engine），引擎在当前设备是否真正可用由宿主注入的本对象裁决，
 * 共享层不硬编任何设备假设。
 *
 * 宿主实现：
 *  - 手机 :app：判定正本 SystemAsr.kt `isSystemAsrAvailable`（官方
 *    isRecognitionAvailable + API 31 设备端识别 + 默认 RecognitionService
 *    在册三重判定），可用性失败由 UI 提示改回云端（不静默切换）。
 *  - XR（Pico 无 GMS，系统识别靠不住）：接共享设置时注入恒云端的实现
 *    （现状 XrBrainHost 无视存储偏好强制云端链路，XrAiPrefs.storedAsrEngineName
 *    仅观测）。
 */
interface AsrCapability {
    /** 系统内置识别（SpeechRecognizer）在当前设备是否可用。 */
    fun isSystemAsrAvailable(): Boolean
}
