package com.neethu.aiavatar_xr

import android.content.Context
import java.io.File

/**
 * 导入收件箱**文件面**(分片4,评审#7 职责边界定案:本类只管「文件怎么进/
 * 怎么留/怎么归档」,内容分流——卡 vs 书——不在本类,统一收口在 host 导入缝
 * [XrCompanionHost.routeImport];分片5 世界书页消费同一条 host 缝,不越清单):
 *
 * - 目录约定:`getExternalFilesDir(null)/import`(待导)+ `done/` 子目录(已导
 *   归档)。头显侧的 adb 推送/文件管理器导入通道——头显无预置卡(preset_*.png
 *   是手机 demo 便利件,不进 XR 范围),导入走收件箱与 SAF 选择器
 *   ([XrDocumentImporter])两道正门;
 * - 扫描:顶层 `*.png` 与 `*.json`(清单快照,按名排序;超限文件同样列出,
 *   拒绝原因在导入读取时给出);扩展名白名单外的文件(如误放的 .vrm)不进清单;
 * - 大小上限:单文件 [MAX_FILE_BYTES] = 25MB(超限拒绝留置+原因——防把改名成
 *   .png 的 VRM 当卡读进内存);
 * - 防穿越:只认 [File.listFiles] 结果(子目录内容天然不可达),名含 `/`、`\`、
 *   `..` 一律拒(CharacterCardStore.safeFile 同款口径);
 * - 导入成功:移 `done/` 归档(同名自动加序号);失败:留置原位 +
 *   [lastError]。
 *
 * 纯 java.io.File,JVM 单测直打([XrImportInboxTest] 以临时目录注入;宿主构造
 * 才带 Android Context)。
 */
class XrImportInbox(private val rootDir: File) {

    /** 宿主构造:外部文件目录不可用时回落 filesDir/import(降级仍可用,能见度差)。 */
    constructor(context: Context) : this(
        context.getExternalFilesDir(null)?.let { File(it, ROOT_DIR_NAME) }
            ?: File(context.filesDir, ROOT_DIR_NAME),
    )

    /** 收件箱清单快照([dir] 供提示行示路径,[files] = 待导文件名,按名排序)。 */
    data class Snapshot(val dir: String, val files: List<String>)

    /** 最近一次失败原因(读取/归档失败覆盖写入,导入+归档全成后清空;UI/冒烟可读)。 */
    var lastError: String? = null
        private set

    /** 待导清单快照(顶层 png/json 文件;调用点 = 人物页导入区刷新/冒烟/state)。 */
    fun snapshot(): Snapshot = Snapshot(rootDir.absolutePath, pending())

    /**
     * 读一份待导文件(防穿越 → 顶层存在性 → 扩展名白名单 → 大小上限,逐层拒绝;
     * 失败置 [lastError] 返回 null,文件留置原位)。调用方(host 导入缝)在
     * IO 线程调,本类不做线程约定。
     */
    fun read(name: String): ByteArray? {
        val file = resolve(name) ?: return null
        if (file.length() > MAX_FILE_BYTES) {
            lastError = "「${echoName(name)}」超大小上限 ${MAX_FILE_MB}MB(疑似误放的模型文件,拒绝导入并留置)"
            return null
        }
        return runCatching { file.readBytes() }.getOrElse {
            lastError = "「${echoName(name)}」读取失败: ${it.message ?: it::class.java.simpleName}"
            null
        }
    }

    /**
     * 归档一份已成功导入的文件到 `done/`(同名自动加序号;成功清 [lastError],
     * 失败留置待导区并置 [lastError]——库已落,归档失败不算导入失败)。
     */
    fun moveToDone(name: String): Boolean {
        val file = resolve(name) ?: return false
        val done = File(rootDir, DONE_DIR_NAME).apply { mkdirs() }
        var target = File(done, file.name)
        if (target.exists()) {
            val base = file.nameWithoutExtension
            val ext = file.extension
            var n = 1
            while (target.exists()) target = File(done, "$base(${n++}).$ext")
        }
        val ok = runCatching { file.renameTo(target) && !file.exists() }.getOrDefault(false)
        if (!ok) {
            lastError = "「${echoName(name)}」归档 done/ 失败(文件留置待导区,重导入会重放)"
            return false
        }
        lastError = null
        return true
    }

    /** 待导文件名清单(顶层扫描;done/ 子目录与目录条目天然排除)。 */
    private fun pending(): List<String> =
        rootDir.listFiles { f -> f.isFile && f.extension.lowercase() in SCAN_EXTENSIONS }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /**
     * 待导文件解析(防穿越正本):名含路径分隔符或 `..` 一律拒;其余只认顶层
     * listFiles 结果里的同名普通文件(名字带 `/` 的形态在本卡就拒掉了,子目录
     * 与 `../` 在名单匹配层也天然不可达——两道防线同 CharacterCardStore.safeFile)。
     */
    private fun resolve(name: String): File? {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.contains("..")) {
            lastError = "文件名不合法(含路径分隔符或 ..,防穿越拒绝): '${echoName(name)}'"
            return null
        }
        val file = rootDir.listFiles { f -> f.isFile && f.name == name }?.firstOrNull()
        if (file == null) {
            lastError = "待导清单无此文件(只认收件箱顶层扫描结果): '${echoName(name)}'"
            return null
        }
        if (file.extension.lowercase() !in SCAN_EXTENSIONS) {
            lastError = "扩展名不在扫描白名单(png/json): '${echoName(name)}'"
            return null
        }
        return file
    }

    /** 文件名回显截断(导入失败原因落 UI/日志,超长名截断防刷屏;文件名非敏感面)。 */
    private fun echoName(name: String): String =
        if (name.length > NAME_ECHO_MAX_CHARS) name.take(NAME_ECHO_MAX_CHARS) + "…" else name

    companion object {
        /** 收件箱根目录名(挂 getExternalFilesDir(null) 下;done/ 再挂其下)。 */
        const val ROOT_DIR_NAME = "import"

        /** 已导归档子目录名。 */
        const val DONE_DIR_NAME = "done"

        /** 单文件大小上限(25MB;防误放 VRM——改名 .png 的模型文件在此被拦)。 */
        const val MAX_FILE_BYTES: Long = 25L * 1024 * 1024

        /** 上限的 MB 显示值(失败原因文案用;与 [MAX_FILE_BYTES] 同源换算)。 */
        const val MAX_FILE_MB = 25L

        /** 扫描扩展名白名单(卡 png/json、书 json)。 */
        val SCAN_EXTENSIONS = setOf("png", "json")

        /** 文件名回显截断上限。 */
        private const val NAME_ECHO_MAX_CHARS = 48
    }
}
