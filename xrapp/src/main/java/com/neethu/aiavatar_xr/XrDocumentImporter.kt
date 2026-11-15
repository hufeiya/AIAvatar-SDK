package com.neethu.aiavatar_xr

import android.app.Activity
import android.content.Intent
import android.net.Uri

/**
 * 导入内容类型(分片4,评审#7 SAF 双码定案):kind 由**发起方**传入——人物页
 * 按钮发 [CARD]、世界书页按钮发 [BOOK](分片5 接);host 导入缝按 kind 直入,
 * 失败如实报错,不跨类静默兜底(kind = 用户在哪个库页发起的意图,与手机端
 * 「在哪个库页点导入」语义一致)。inbox 收件箱文件没有 kind,走 host 缝的
 * 字节仲裁臂(先卡后书,双解析重叠判书)。
 */
enum class XrImportKind(
    /** SAF 请求码(与 [XrDocumentImporter] 双码正本同源;onActivityResult 对账)。 */
    val requestCode: Int,
    /** 显示名(发起日志/失败原因文案)。 */
    val label: String,
) {
    CARD(XrDocumentImporter.REQUEST_CODE_CARD, "人物卡"),
    BOOK(XrDocumentImporter.REQUEST_CODE_BOOK, "世界书"),
}

/**
 * SAF 文档导入(分片4,评审#7 双码定案):ACTION_OPEN_DOCUMENT 按发起方 kind
 * 用双请求码发起(4002=人物卡 / 4003=世界书,正本见 companion)。回传只**转发**
 * (kind+Uri → [onPicked]),bytes 读取与内容分流都在 host 导入缝
 * ([XrCompanionHost.importSafDocument] 的 IO 段)——本类不做文件 IO,不阻塞帧
 * 循环(计划 §5.2;对比 XrFilePickerProbe:探针只记数量不读内容,本类把读交缝)。
 *
 * 发起侧纪律与文件选择器可达性两轮实证一致(发起可达、宿主存活,
 * docs/xr-ui-panel-poc.md §2 探针行;弹窗可见性归佩戴复验,不判 fail)。
 */
class XrDocumentImporter(
    private val activity: Activity,
    /** 回传转发缝(MainActivity 注入:mainScope.launch → companionHost.importSafDocument)。 */
    private val onPicked: (kind: XrImportKind, uri: Uri) -> Unit,
    private val log: (String) -> Unit,
) {

    /** 发起系统文件选择器(主线程;type 通配——卡 png/json、书 json,ROM 的 MIME 映射不可靠)。 */
    fun launch(kind: XrImportKind) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        log("PANEL-DOC: 发起${kind.label}导入 ACTION_OPEN_DOCUMENT(code=${kind.requestCode})")
        try {
            activity.startActivityForResult(intent, kind.requestCode)
        } catch (t: Throwable) {
            // ActivityNotFoundException 等:选择器不可达,如实记录(两轮实证的发起侧臂)
            log("PANEL-DOC: 发起失败 → ${t.javaClass.simpleName}: ${t.message}(选择器不可达)")
        }
    }

    /** Activity.onActivityResult 转发入口(MainActivity 覆写后调;主线程;非双码原样放行)。 */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val kind = XrImportKind.entries.firstOrNull { it.requestCode == requestCode } ?: return
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            log("PANEL-DOC: ${kind.label}导入返回取消或无文档(resultCode=$resultCode)")
            return
        }
        // Uri 只记 scheme 不落路径/内容(与探针同款脱敏口径);读取与分流在 host 缝
        log("PANEL-DOC: ${kind.label}导入返回,交 host 导入缝(scheme=${uri.scheme})")
        onPicked(kind, uri)
    }

    companion object {
        /** 双请求码正本(评审#7:4002=卡 / 4003=书;MainActivity.onActivityResult 转发对账)。 */
        const val REQUEST_CODE_CARD = 4002
        const val REQUEST_CODE_BOOK = 4003
    }
}
