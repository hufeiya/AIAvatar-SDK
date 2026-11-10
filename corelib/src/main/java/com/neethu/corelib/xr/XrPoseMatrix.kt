package com.neethu.corelib.xr

import kotlin.math.sqrt

/**
 * OpenXR 位姿 → Filament 相机模型矩阵（docs/xr-openxr-feasibility.md §3.1，
 * 纯 JVM，可单测）。
 *
 * OpenXR 位姿（位置 + 四元数）是 world-from-eye：把眼空间（右手系、−Z 朝前）
 * 变换到 world 空间；Filament `Camera.setModelMatrix` 语义同样是
 * world-from-camera（相机空间 −Z 朝前）。两者一致，直接把位姿展开成列主序
 * 4×4 即可，不需要「头 + 眼偏移」链（§3.1 末段）。
 *
 * 输入四元数序 [x, y, z, w]（Hamilton 约定，与 XrWorldMapping 一致），假定
 * 已归一（OpenXR 位姿保证）；输出 `Camera.setModelMatrix(double[])` 要求的
 * 列主序布局：
 *
 * ```
 * out = [ R00 R01 R02 tx ]   列主序存储：
 *       [ R10 R11 R12 ty ]   out[0..2]=R 第一列, out[4..6]=R 第二列,
 *       [ R20 R21 R22 tz ]   out[8..10]=R 第三列, out[12..14]=平移,
 *       [ 0   0   0   1  ]   out[3]=out[7]=out[11]=0, out[15]=1
 * ```
 */
object XrPoseMatrix {

    /**
     * 单位化四元数（[x,y,z,w] → 同序）。非零长度归一；零向量原样返回
     * （调用方先用 OpenXR 位姿，不该出现）。
     */
    fun normalizeQuaternion(
        qx: Float, qy: Float, qz: Float, qw: Float,
    ): FloatArray {
        val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        if (len < MIN_QUAT_LENGTH) return floatArrayOf(qx, qy, qz, qw)
        return floatArrayOf(qx / len, qy / len, qz / len, qw / len)
    }

    /**
     * 位姿 → 列主序 world-from-eye 4×4（写入 [out]，至少 16 位）。
     * 帧循环内零分配：输出写调用方数组；四元数先归一（容忍漂移）。
     */
    fun poseToColumnMajor(
        px: Float, py: Float, pz: Float,
        qx: Float, qy: Float, qz: Float, qw: Float,
        out: DoubleArray,
    ) {
        val q = normalizeQuaternion(qx, qy, qz, qw)
        val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
        // 旋转矩阵（行优先 R[r][c]，标准四元数展开）
        val r00 = 1f - 2f * (y * y + z * z)
        val r01 = 2f * (x * y - w * z)
        val r02 = 2f * (x * z + w * y)
        val r10 = 2f * (x * y + w * z)
        val r11 = 1f - 2f * (x * x + z * z)
        val r12 = 2f * (y * z - w * x)
        val r20 = 2f * (x * z - w * y)
        val r21 = 2f * (y * z + w * x)
        val r22 = 1f - 2f * (x * x + y * y)
        // 列主序展开：第 0 列 (R00,R10,R20,0)，……第 3 列 (tx,ty,tz,1)
        out[0] = r00.toDouble(); out[1] = r10.toDouble(); out[2] = r20.toDouble(); out[3] = 0.0
        out[4] = r01.toDouble(); out[5] = r11.toDouble(); out[6] = r21.toDouble(); out[7] = 0.0
        out[8] = r02.toDouble(); out[9] = r12.toDouble(); out[10] = r22.toDouble(); out[11] = 0.0
        out[12] = px.toDouble(); out[13] = py.toDouble(); out[14] = pz.toDouble(); out[15] = 1.0
    }

    private const val MIN_QUAT_LENGTH = 1e-10f
}
