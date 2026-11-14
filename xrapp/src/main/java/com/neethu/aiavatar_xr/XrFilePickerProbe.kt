package com.neethu.aiavatar_xr

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log

/**
 * 系统文件选择器可达性探针(阶段2 首日补测,评审意见8;docs/xr-ui-panel-poc.md
 * §2 验收矩阵「系统键盘/文件选择器可达性」行的取证入口,xr-app-feature-port-plan
 * .md §3 导入门槛「验证 PICO 上 Android 文件选择器…可达性和返回生命周期」):
 *
 * - 发起 ACTION_OPEN_DOCUMENT(通用 MIME 通配 type)系统选择器;沉浸 Activity 下
 *   「弹不弹、返回后 XR 会话是否被打断」只能真机取证,本类记录发起与回传两侧的
 *   **事实**(时间戳/resultCode/文档数/耗时/宿主快照),判定结论由佩戴实测 +
 *   logcat 前后文(host: onFatal/session 重建行)作出,不在此下结论;
 * - 结果进 logcat(`PANEL-PICKER` 前缀)与 [lastResult] 缓存(XR_CMD
 *   `panel state` 可查;[probesLaunched] 计发起次数);
 * - **只验证可达性,不实现导入**(导入=阶段3/5):返回 URI 只记数量与 scheme,
 *   不读内容、不落路径明文。
 */
class XrFilePickerProbe(
    private val activity: Activity,
    private val log: (String) -> Unit,
    /** 宿主存活快照回调(回传时取;MainActivity 注入,activity 销毁即翻转)。 */
    private val hostNote: () -> String = { "n/a" },
) {

    /** 探针发起次数(进程内累计;XR_CMD panel state 回显)。 */
    var probesLaunched: Int = 0
        private set

    /** 最近一次事件快照(null=本进程内还没动过;一行,可读)。 */
    var lastResult: String? = null
        private set

    /** 发起时间戳(elapsedRealtime;算返回耗时用)。 */
    private var launchedAtMs = 0L

    /** 已发起未返回(awaiting);重复发起/未发起的回传以此为对账。 */
    private var awaiting = false

    /** 发起系统文件选择器(主线程;XR_CMD panel probe 入口)。 */
    fun probe() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        probesLaunched++
        awaiting = true
        launchedAtMs = SystemClock.elapsedRealtime()
        log("PANEL-PICKER: probe #$probesLaunched 发起 ACTION_OPEN_DOCUMENT(type */*);" +
            "弹不弹看头显端,返回后本类补记录")
        lastResult = "probe#$probesLaunched 已发起,等待返回…"
        try {
            activity.startActivityForResult(intent, REQUEST_CODE)
        } catch (t: Throwable) {
            // ActivityNotFoundException 等:选择器不可达,如实记录(这也是结论)
            awaiting = false
            lastResult = "probe#$probesLaunched 发起失败: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "PANEL-PICKER: ${lastResult}(选择器不可达=导入门槛不通过的事实)")
            log("PANEL-PICKER: 发起失败 → ${lastResult}")
        }
    }

    /** Activity.onActivityResult 转发入口(MainActivity 覆写后调;主线程)。 */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST_CODE) return
        val elapsedMs = SystemClock.elapsedRealtime() - launchedAtMs
        val wasAwaiting = awaiting
        awaiting = false
        // 单选 data.data 与多选 clipData 都收(可达性探针不关心用户选了什么)
        val picked = ArrayList<Uri>()
        data?.data?.let { picked.add(it) }
        data?.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { picked.add(it) }
        }
        val schemes = picked.mapNotNull { it.scheme }.distinct().joinToString("/")
        val code = if (resultCode == Activity.RESULT_OK) "OK(-1)"
        else if (resultCode == Activity.RESULT_CANCELED) "CANCELED(0)" else "$resultCode"
        lastResult = "probe#$probesLaunched " +
            (if (wasAwaiting) "" else "未对账(无在途发起),") +
            "返回 resultCode=$code docs=${picked.size}" +
            (if (schemes.isNotEmpty()) "(scheme=$schemes)" else "") +
            " 耗时=${elapsedMs}ms host=${hostNote()}" +
            " activityFinishing=${activity.isFinishing}"
        log("PANEL-PICKER: $lastResult(XR 会话是否被打断以 logcat host 前后文为准)")
    }

    /** state 快照一行(XR_CMD panel state 拼接;无事件时给占位)。 */
    fun describeState(): String =
        "picker probes=$probesLaunched last=" + (lastResult ?: "未发起(panel probe 触发)")

    companion object {
        private const val TAG = "AvatarXR"

        /** startActivityForResult 的请求码(探针专用,MainActivity 转发对账)。 */
        const val REQUEST_CODE = 4001
    }
}
