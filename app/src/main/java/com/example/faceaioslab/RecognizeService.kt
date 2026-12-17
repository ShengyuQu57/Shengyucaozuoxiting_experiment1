package com.example.faceaioslab

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.util.Log
import java.io.ByteArrayInputStream
import java.util.concurrent.Semaphore

/**
 * 识别进程的 Service（运行在 :recognize 独立进程）
 *
 * Binder IPC 版：
 *   - 主进程通过 IFaceRecognize.recognizeImage(jpeg) 直接传 JPEG 字节数组
 *   - 识别进程收到后立刻跑推理，直接 return 结果字符串
 *   - 不用写文件/轮询
 */
class RecognizeService : Service() {

    private val semaphore = Semaphore(1, true)

    private var faceDetector: FaceDetector? = null
    private var embedder: EmbeddingExtractor? = null
    private var livenessDetector: LivenessDetector? = null
    private var registeredEmbedding: FloatArray? = null
    private var needRegister = false  // 主进程点"注册"时设为 true

    override fun onCreate() {
        super.onCreate()
        Log.d("RecognizeService", "Binder 版独立进程启动！PID = ${android.os.Process.myPid()}")
        Thread { loadModels() }.start()
    }

    private fun loadModels() {
        try {
            semaphore.acquire()
            faceDetector = FaceDetector(this)
            embedder = EmbeddingExtractor(this)
            livenessDetector = LivenessDetector(this)
            Log.d("RecognizeService", "三个模型加载完成 PID=${android.os.Process.myPid()}")
        } catch (e: Exception) {
            Log.e("RecognizeService", "模型加载失败", e)
        } finally {
            semaphore.release()
        }
    }

    // AIDL 实现：主进程调用这里传 JPEG 字节数组
    private val binder = object : IFaceRecognize.Stub() {
        override fun recognizeImage(jpeg: ByteArray): String {
            return try {
                semaphore.acquire()
                Log.d("RecognizeService", "收到 JPEG (${jpeg.size} 字节)，开始推理 PID=${android.os.Process.myPid()}")

                // 字节数组 → Bitmap（单独计时）
                val tDecode0 = System.nanoTime()
                val frame: Bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    ?: return "ERROR_DECODE"
                val decodeMs = (System.nanoTime() - tDecode0) / 1_000_000.0

                var detMs = 0.0
                var embMs = 0.0
                var liveMs = 0.0

                // 跑 SCRFD 检测（单独计时）
                val tDet0 = System.nanoTime()
                val det = faceDetector ?: return "NO_MODEL"
                val faces = det.detect(frame)
                detMs = (System.nanoTime() - tDet0) / 1_000_000.0

                var sim = 0f
                var live = 0f
                val box = StringBuilder("0,0,0,0")

                if (faces.isNotEmpty()) {
                    val f = faces[0]
                    val x1 = f.left.coerceIn(0f, frame.width.toFloat()).toInt()
                    val y1 = f.top.coerceIn(0f, frame.height.toFloat()).toInt()
                    val x2 = f.right.coerceIn(0f, frame.width.toFloat()).toInt()
                    val y2 = f.bottom.coerceIn(0f, frame.height.toFloat()).toInt()
                    box.setLength(0)
                    box.append("$x1,$y1,$x2,$y2")

                    // 跑 EdgeFace 识别（单独计时）
                    val emb = embedder
                    if (emb != null && x2 - x1 > 20 && y2 - y1 > 20) {
                        val faceBmp = Bitmap.createBitmap(frame, x1, y1, x2 - x1, y2 - y1)
                        val tEmb0 = System.nanoTime()
                        val vec = emb.extract(faceBmp)
                        embMs = (System.nanoTime() - tEmb0) / 1_000_000.0

                        // 检查是否有"注册标志文件"（主进程点按钮时写的）
                        val regFlag = java.io.File(filesDir, "register_flag.txt")
                        if (regFlag.exists()) {
                            // 主进程要求注册：把当前人脸存为模板
                            registeredEmbedding = vec
                            sim = 1.0f
                            regFlag.delete()  // 删掉标志，只注册一次
                            Log.d("RecognizeService", "✅ 通过文件标志完成注册！")
                        } else {
                            // 正常识别：跟已注册的模板比
                            val reg = registeredEmbedding
                            sim = if (reg == null) 0f
                                  else emb.cosineSimilarity(vec, reg)
                        }
                    }

                    // 跑 MiniFASNet 活体（单独计时）
                    val liv = livenessDetector
                    if (liv != null) {
                        try {
                            val tLive0 = System.nanoTime()
                            live = liv.predict(frame, f)
                            liveMs = (System.nanoTime() - tLive0) / 1_000_000.0
                        } catch (e: Exception) {}
                    }
                }

                // 总耗时 = 解码 + 检测 + 识别 + 活体
                val totalMs = decodeMs + detMs + embMs + liveMs
                // 返回格式: 人脸数,相似度,活体分,总耗时ms,脸x1,脸y1,脸x2,脸y2,解码ms,检测ms,识别ms,活体ms
                "${faces.size},$sim,$live,$totalMs,$box,$decodeMs,$detMs,$embMs,$liveMs"
            } catch (e: Exception) {
                Log.e("RecognizeService", "Binder 推理异常", e)
                "ERROR_${e.message}"
            } finally {
                semaphore.release()
            }
        }

        // 主进程调这个方法通知"要注册当前人脸"
        fun requestRegister() {
            needRegister = true
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}
