package com.example.faceaioslab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log

/**
 * ArcFace (w600k_r50) 人脸识别器
 * 输入：112x112 人脸 Bitmap
 * 输出：512 维特征向量
 */
class EmbeddingExtractor(context: Context) {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    init {
        // 把 assets 里的模型复制到内部存储，再用文件路径加载（避免一次性 readBytes 爆内存）
        val modelFile = java.io.File(context.filesDir, "edgeface.onnx")
        if (!modelFile.exists()) {
            context.assets.open("edgeface.onnx").use { input ->
                modelFile.outputStream().use { output -> input.copyTo(output) }
            }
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
        //     Log.d("FaceEmbedder", "✅ NNAPI 已启用")
        // } catch (e: Exception) {
        //     Log.w("FaceEmbedder", "⚠️ NNAPI 不支持，退回 CPU", e)
        // }

        session = env.createSession(modelFile.absolutePath, opts)
        Log.d("FaceEmbedder", "模型加载完成, 输入=${session.inputNames}, 输出=${session.outputNames}")
    }

    fun extract(faceBitmap: Bitmap): FloatArray {
        // ArcFace 标准输入：112x112, BGR, (pixel-127.5)/128
        val scaled = Bitmap.createScaledBitmap(faceBitmap, 112, 112, true)
        val pixels = IntArray(112 * 112)
        scaled.getPixels(pixels, 0, 112, 0, 0, 112, 112)

        // 直接构造 4 维数组 [1][3][112][112]，ONNX Runtime 自动推断形状
        val input = Array(1) { Array(3) { Array(112) { FloatArray(112) } } }
        val scale = 1.0f / 128.0f
        val shift = -127.5f / 128.0f
        var idx = 0
        for (y in 0 until 112) {
            for (x in 0 until 112) {
                val p = pixels[idx++]
                val r = ((p shr 16) and 0xFF) * scale + shift
                val g = ((p shr 8) and 0xFF) * scale + shift
                val b = (p and 0xFF) * scale + shift
                input[0][0][y][x] = b
                input[0][1][y][x] = g
                input[0][2][y][x] = r
            }
        }

        val inputName = session.inputNames.first()
        val tensor = OnnxTensor.createTensor(env, input)
        val outputs = session.run(mapOf(inputName to tensor))
        val raw = (outputs[0].value as Array<FloatArray>)[0]
        outputs.close()
        tensor.close()

        // L2 归一化（余弦相似度前必须归一化）
        var norm = 0f
        for (v in raw) norm += v * v
        norm = Math.sqrt(norm.toDouble()).toFloat() + 1e-8f
        val out = FloatArray(raw.size)
        for (i in raw.indices) out[i] = raw[i] / norm
        return out
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot   // 已归一化，直接点积
    }
}
