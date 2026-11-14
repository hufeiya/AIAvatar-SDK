package com.neethu.corelib.xr

/**
 * XR 模型根变换数学（纯 JVM,可单测;列主序 4×4,Filament TransformManager
 * 同布局——loadAvatarFromAssets 落地/标定同一口径）。
 *
 * 背景约定（XrAvatarMount.loadAvatarFromAssets 落地段）:
 * - 世界点 p = T + K·p_model,K = 根矩阵 3×3（旋转×均匀缩放）;
 * - 「脚底世界 y」= T.y + k·(centerY − halfExtentY),k = 3×3 的均匀缩放系数
 *   （列向量长度;VRM0 的 Y-180 翻转是旋转,不改列长）;
 * - 「水平锚点」= (T.x + k·centerX, T.z + k·centerZ)（包围盒中心的世界位）。
 */
object XrAvatarRootMath {

    /** 根矩阵均匀缩放系数（x 轴列向量长度;≤0/非有限按 1 处理=未缩放口径）。 */
    fun columnScale(mat: FloatArray): Float {
        val k = kotlin.math.sqrt(
            mat[0] * mat[0] + mat[1] * mat[1] + mat[2] * mat[2])
        return if (k.isFinite() && k > 1e-6f) k else 1f
    }

    /**
     * 等比缩放根变换 ×[factor],**保持脚底世界 y 与水平锚点不动**（脚不飘、
     * 原地不挪——XR_CMD scale <f> 的「等身缩放」口径）。输入 [mat] 不被修改,
     * 结果写入新数组返回。
     *
     * 推导:新缩放 k' = k·factor;要求 T'.y + k'·(cy − hy) = T.y + k·(cy − hy)
     * 且 T'.x/z + k'·cx/z = T.x/z + k·cx/z,即平移列按锚点/脚底反解。
     */
    fun scaleKeepingFeetAndAnchor(
        mat: FloatArray,
        bboxCenter: FloatArray,
        bboxHalfExtent: FloatArray,
        factor: Float,
    ): FloatArray {
        require(factor.isFinite() && factor > 0f) { "缩放系数须为正有限值: $factor" }
        require(mat.size >= 16) { "根变换须为列主序 16 位" }
        val out = mat.copyOf()
        val k = columnScale(mat)
        val feetY = out[13] + k * (bboxCenter[1] - bboxHalfExtent[1])
        val anchorX = out[12] + k * bboxCenter[0]
        val anchorZ = out[14] + k * bboxCenter[2]
        val k2 = k * factor
        // 3×3 等比缩放（平移列不动,下面反解重写）
        out[0] *= factor; out[1] *= factor; out[2] *= factor
        out[4] *= factor; out[5] *= factor; out[6] *= factor
        out[8] *= factor; out[9] *= factor; out[10] *= factor
        out[12] = anchorX - k2 * bboxCenter[0]
        out[13] = feetY - k2 * (bboxCenter[1] - bboxHalfExtent[1])
        out[14] = anchorZ - k2 * bboxCenter[2]
        return out
    }
}
