package com.example.faceaioslab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log

/**
 * MiniFASNetV2 活体检测器（完全按 face-engine 官方预处理）
 * 输入：80x80 BGR 图（0-255，不归一化）
 * 输出 softmax 3 类：(fake, live, fake) -> 第1类 = 真人概率
 */
class LivenessDetector(context: Context) {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        val modelFile = java.io.File(context.filesDir, "minifasnet.onnx")
        context.assets.open("minifasnet.onnx").use { input ->
            modelFile.outputStream().use { output -> input.copyTo(output) }
        }
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(2)
        // 【优化前-FP32】注释掉下面这行
        // 【优化后-FP16】取消注释这行
        // opts.addConfigEntry("session.use_fp16", "1")

        // ============================================================
        // 【实验配置开关 ②：推理后端 CPU vs NNAPI】
        // 【基线-CPU】注释掉下面 try 块
        // 【优化后-NNAPI】取消注释
        // ============================================================
        // try {
        //     opts.addNnapi()
        //     Log.d("LivenessDetector", "✅ NNAPI 已启用")
        // } catch (e: Exception) {
        //     Log.w("LivenessDetector", "⚠️ NNAPI 不支持，退回 CPU", e)
        // }

        session = env.createSession(modelFile.absolutePath, opts)
        Log.d("LivenessDetector", "活体模型加载完成, 大小=${modelFile.length() / 1024}KB")
    }

    /**
     * 输入完整帧 + 人脸框，返回真人概率 0~1
     * @param frame 完整摄像头帧
     * @param box SCRFD 检测到的人脸框
     */
    fun predict(frame: Bitmap, box: RectF): Float {
        // 1. 框放大 2.7 倍（留边距），并 clamp 到图像范围内
        val srcW = frame.width
        val srcH = frame.height
        var left = box.left
        var top = box.top
        var right = box.right
        var bottom = box.bottom
        val boxW = right - left + 1
        val boxH = bottom - top + 1

        val scale = Math.min(Math.min((srcH - 1).toDouble() / boxH, (srcW - 1).toDouble() / boxW), 2.7).toFloat()
        val newW = boxW * scale
        val newH = boxH * scale
        val cx = left + boxW / 2
        val cy = top + boxH / 2

        var ltx = cx - newW / 2
        var lty = cy - newH / 2
        var rbx = cx + newW / 2
        var rby = cy + newH / 2

        if (ltx < 0) { rbx -= ltx; ltx = 0f }
        if (lty < 0) { rby -= lty; lty = 0f }
        if (rbx > srcW - 1) { ltx -= (rbx - (srcW - 1)); rbx = (srcW - 1).toFloat() }
        if (rby > srcH - 1) { lty -= (rby - (srcH - 1)); rby = (srcH - 1).toFloat() }

        val x1 = ltx.toInt().coerceIn(0, srcW - 1)
        val y1 = lty.toInt().coerceIn(0, srcH - 1)
        val x2 = rbx.toInt().coerceIn(x1 + 1, srcW)
        val y2 = rby.toInt().coerceIn(y1 + 1, srcH)

        // 2. 裁剪放大的人脸区域，缩放到 80x80
        val patch = Bitmap.createBitmap(frame, x1, y1, x2 - x1, y2 - y1)
        val scaled = Bitmap.createScaledBitmap(patch, 80, 80, true)
        val pixels = IntArray(80 * 80)
        scaled.getPixels(pixels, 0, 80, 0, 0, 80, 80)

        // 3. BGR 布局（官方要求 BGR），0-255 不归一化
        val input = Array(1) { Array(3) { Array(80) { FloatArray(80) } } }
        var idx = 0
        for (y in 0 until 80) {
            for (x in 0 until 80) {
                val p = pixels[idx++]
                val r = ((p shr 16) and 0xFF).toFloat()
                val g = ((p shr 8) and 0xFF).toFloat()
                val b = (p and 0xFF).toFloat()
                input[0][0][y][x] = b   // B
                input[0][1][y][x] = g   // G
                input[0][2][y][x] = r   // R
            }
        }

        // 4. 推理
        val inputName = session.inputNames.first()
        val tensor = OnnxTensor.createTensor(env, input)
        val outputs = session.run(mapOf(inputName to tensor))
        val logits = (outputs[0].value as Array<FloatArray>)[0]
        outputs.close()
        tensor.close()

        // 5. softmax，取第1类（live）= 真人概率
        val maxLogit = logits.maxOrNull() ?: 0f
        val exp = logits.map { Math.exp((it - maxLogit).toDouble()).toFloat() }
        val sumExp = exp.sum()
        val liveProb = exp[1] / sumExp

        Log.d("LivenessDetector", "logits=[${logits[0]}, ${logits[1]}, ${logits[2]}] 真人概率=$liveProb")
        return liveProb
    }
}
