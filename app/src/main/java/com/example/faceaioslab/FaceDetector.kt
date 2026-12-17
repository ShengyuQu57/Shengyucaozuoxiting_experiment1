package com.example.faceaioslab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * SCRFD 人脸检测器（det_10g.onnx，来自 insightface buffalo_l）
 */
class FaceDetector(context: Context) {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    // ============================================================
    // 【实验配置开关 ①：输入分辨率调整】（模型侧优化）
    // ------------------------------------------------------------
    // 【基线-640】用 640×640 输入（检测精度高，但慢，约 473ms）
    // 【优化后-320】用 320×320 输入（检测精度略降，但快 4 倍，约 120ms）
    //
    // 切换方法：
    //   - 跑基线：取消注释 `640`，注释 `320`
    //   - 跑优化：取消注释 `320`，注释 `640`
    // ============================================================
    // private val inputSize = 640    // 【基线版】
    private val inputSize = 320      // 【优化版：分辨率调整】

    init {
        // 把 assets 里的模型复制到内部存储，再用文件路径加载（避免一次性 readBytes 爆内存）
        val modelFile = java.io.File(context.filesDir, "scrfd_2.5g.onnx")
        if (!modelFile.exists()) {
            context.assets.open("scrfd_2.5g.onnx").use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(2)
        // 【优化前-FP32】注释掉下面这行 = 用 32 位浮点推理
        // 【优化后-FP16】取消注释这行 = 用 16 位浮点推理
        // opts.addConfigEntry("session.use_fp16", "1")

        // ============================================================
        // 【实验配置开关 ②：推理后端 CPU vs NNAPI】
        // ------------------------------------------------------------
        // 【基线-CPU】注释掉下面 try 块（不用 NNAPI）
        // 【优化后-NNAPI】取消注释（启用手机 AI 加速器）
        // ============================================================
        // try {
        //     opts.addNnapi()
        //     Log.d("FaceDetector", "✅ NNAPI 已启用")
        // } catch (e: Exception) {
        //     Log.w("FaceDetector", "⚠️ NNAPI 不支持，退回 CPU", e)
        // }

        session = env.createSession(modelFile.absolutePath, opts)
        Log.d("FaceDetector", "模型加载完成, 输入=${session.inputNames}, 输出=${session.outputNames}")
    }

    fun detect(bitmap: Bitmap): List<RectF> {
        val origW = bitmap.width.toFloat()
        val origH = bitmap.height.toFloat()

        // 1. 构造 4 维输入数组 [1][3][640][640]，BGR，归一化
        val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, true)
        val pixels = IntArray(inputSize * inputSize)
        scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        val input = Array(1) { Array(3) { Array(inputSize) { FloatArray(inputSize) } } }
        val scale = 1.0f / 128.0f
        val shift = -127.5f / 128.0f
        var idx = 0
        for (y in 0 until inputSize) {
            for (x in 0 until inputSize) {
                val p = pixels[idx++]
                val r = ((p shr 16) and 0xFF) * scale + shift
                val g = ((p shr 8) and 0xFF) * scale + shift
                val b = (p and 0xFF) * scale + shift
                input[0][0][y][x] = b
                input[0][1][y][x] = g
                input[0][2][y][x] = r
            }
        }

        // 2. 推理
        val inputName = session.inputNames.first()
        val inputTensor = OnnxTensor.createTensor(env, input)
        val outputs = session.run(mapOf(inputName to inputTensor))

        // 3. 按真实输出解析（已用 Python 验证）
        // 输出顺序（二维 [N,C]）：
        //   [0] score_s8 [12800,1]  [1] score_s16 [3200,1]  [2] score_s32 [800,1]
        //   [3] bbox_s8  [12800,4]  [4] bbox_s16  [3200,4]  [5] bbox_s32  [800,4]
        //   [6-8] kps（忽略）
        // 每个 grid 有 2 个 anchor：N = gridSize*gridSize*2

        // 取出所有输出的二维数组
        fun getRows(idx: Int): Array<FloatArray>? {
            val v = outputs[idx].value ?: return null
            return when (v) {
                is Array<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    v as? Array<FloatArray>
                }
                else -> null
            }
        }

        val strideCfg = intArrayOf(8, 16, 32)   // 对应输出 [0/3], [1/4], [2/5]
        val candidates = ArrayList<Pair<RectF, Float>>()
        val sx = origW / inputSize
        val sy = origH / inputSize

        for (s in 0 until 3) {
            val stride = strideCfg[s]
            val gridSize = inputSize / stride          // 80, 40, 20
            val scores = getRows(s) ?: continue         // [N, 1]
            val bboxes = getRows(s + 3) ?: continue     // [N, 4]
            val N = scores.size

            for (idx in 0 until N) {
                val score = scores[idx][0]
                if (score < 0.1f) continue

                // anchor 解码（distance2bbox）：idx = (gy*gridSize + gx)*2 + anchorIdx
                val pos = idx / 2
                val gx = pos % gridSize
                val gy = pos / gridSize
                val cx = (gx + 0.5f) * stride
                val cy = (gy + 0.5f) * stride

                // bbox 是 distance2bbox 偏移量，必须乘以 stride
                val r = bboxes[idx]
                val x1 = (cx - r[0] * stride) * sx
                val y1 = (cy - r[1] * stride) * sy
                val x2 = (cx + r[2] * stride) * sx
                val y2 = (cy + r[3] * stride) * sy
                candidates.add(Pair(RectF(x1, y1, x2, y2), score))
            }
        }

        Log.d("FaceDetector", "候选数=${candidates.size}")
        outputs.close()
        inputTensor.close()
        return nms(candidates, 0.4f).map { it.first }
    }

    private fun nms(cands: List<Pair<RectF, Float>>, threshold: Float): List<Pair<RectF, Float>> {
        val sorted = cands.sortedByDescending { it.second }.toMutableList()
        val keep = ArrayList<Pair<RectF, Float>>()
        while (sorted.isNotEmpty()) {
            val first = sorted.removeAt(0)
            keep.add(first)
            val it = sorted.iterator()
            while (it.hasNext()) {
                if (iou(first.first, it.next().first) > threshold) it.remove()
            }
        }
        return keep
    }

    private fun iou(a: RectF, b: RectF): Float {
        val x1 = max(a.left, b.left)
        val y1 = max(a.top, b.top)
        val x2 = min(a.right, b.right)
        val y2 = min(a.bottom, b.bottom)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        return inter / (areaA + areaB - inter + 1e-6f)
    }
}
