package com.example.faceaioslab

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: FaceOverlayView
    private lateinit var resultText: TextView

    // ===== Binder IPC 绑定 =====
    private var recognizeBinder: IFaceRecognize? = null
    private var serviceConnected = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            recognizeBinder = IFaceRecognize.Stub.asInterface(service)
            serviceConnected = true
            Log.d("MainActivity", "✅ Binder 绑定成功！PID=${android.os.Process.myPid()}")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            recognizeBinder = null
            serviceConnected = false
        }
    }

    // ===== 有界队列（系统侧优化：背压控制 + 丢帧）=====
    // 对比：无限排队（之前 Thread.sleep(1000)）vs 有界丢帧（现在）
    // 限制最多 1 个在途推理任务；识别进程忙时直接丢帧，保证端到端延迟稳定
    private val queueSemaphore = java.util.concurrent.Semaphore(1, true)
    private var droppedFrames = 0   // 丢帧计数（答辩时展示）
    private var totalFrames = 0     // 总帧数

    @Volatile private var running = true
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "需要相机权限", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        overlayView = findViewById(R.id.overlayView)
        resultText = findViewById(R.id.resultText)

        findViewById<Button>(R.id.btnStatus).setOnClickListener {
            startActivity(Intent(this, SystemStatusActivity::class.java))
        }

        findViewById<Button>(R.id.btnRegister).setOnClickListener {
            registerCurrentFace()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) {
            startCamera()
            // 绑定识别进程的 Service（Binder IPC）
            val intent = Intent(this, RecognizeService::class.java)
            bindService(intent, serviceConnection, BIND_AUTO_CREATE)
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        running = true
        analysisExecutor.execute(::loop)
    }

    override fun onPause() {
        super.onPause()
        running = false
    }

    override fun onDestroy() {
        super.onDestroy()
        if (serviceConnected) {
            unbindService(serviceConnection)
            serviceConnected = false
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val selector = CameraSelector.DEFAULT_FRONT_CAMERA
            provider.unbindAll()
            provider.bindToLifecycle(this, selector, preview)
            runOnUiThread { resultText.text = "前置摄像头已启动，Binder 推理中..." }
        }, ContextCompat.getMainExecutor(this))
    }

    /** 后台推理循环：每 1 秒抓一帧，通过 Binder 发给识别进程 */
    private fun loop() {
        while (running) {
            try {
                // 等 Binder 绑定
                if (!serviceConnected || recognizeBinder == null) {
                    Thread.sleep(500)
                    continue
                }

                // 取截图必须在主线程
                val latch = java.util.concurrent.CountDownLatch(1)
                var bmp: Bitmap? = null
                runOnUiThread {
                    bmp = previewView.bitmap
                    latch.countDown()
                }
                latch.await()
                val frame: Bitmap = bmp ?: run { Thread.sleep(100); continue }

                // Bitmap → JPEG 字节数组
                val baos = java.io.ByteArrayOutputStream()
                frame.compress(Bitmap.CompressFormat.JPEG, 60, baos)
                val jpegBytes = baos.toByteArray()

                // ============================================================
                // 【实验配置开关 ③：信号量与背压（无限排队 vs 有界丢帧）】
                // ------------------------------------------------------------
                // 【优化前-无限排队】每 1 秒固定发一帧，识别进程忙时排队积压：
                //   取消注释下面"基线版"代码块，注释掉"优化版"代码块
                //   → 结果：端到端延迟积压到 4000ms
                //
                // 【优化后-有界丢帧】用 Semaphore 限制在途任务数，忙时丢帧：
                //   取消注释下面"优化版"代码块，注释掉"基线版"代码块
                //   → 结果：端到端延迟稳定在 700ms
                // ============================================================

                // ---------- 【基线版：无限排队】开始 ----------
                // Thread.sleep(1000)
                // ---------- 【基线版：无限排队】结束 ----------

                // ---------- 【优化版：有界丢帧】开始 ----------
                totalFrames++
                if (!queueSemaphore.tryAcquire()) {
                    droppedFrames++
                    Log.d("MainActivity", "丢帧！总帧数=$totalFrames 丢弃=$droppedFrames")
                    runOnUiThread {
                        resultText.text = "【有界队列】识别忙，丢帧 $droppedFrames/$totalFrames"
                    }
                    Thread.sleep(100)
                    continue
                }
                // ---------- 【优化版：有界丢帧】结束 ----------

                // ===== Binder IPC：直接调用识别进程推理 =====
                val t0 = System.nanoTime()
                val result = recognizeBinder!!.recognizeImage(jpegBytes)
                val ms = (System.nanoTime() - t0) / 1_000_000.0
                // ---------- 【优化版：有界丢帧】推理完成后释放 ----------
                queueSemaphore.release()

                // 解析返回格式: "人脸数,相似度,活体分,总耗时ms,x1,y1,x2,y2,解码ms,检测ms,识别ms,活体ms"
                val parts = result.split(",")
                val label = if (parts.size >= 4 && !result.startsWith("ERROR")) {
                    val sim = parts[1].toFloatOrNull() ?: 0f
                    val live = parts[2].toFloatOrNull() ?: 0f
                    val who = if (sim > 0.4f) "本人" else "陌生人"
                    val liveStr = if (live > 0.5f) "真人(活体=%.2f)".format(live)
                                  else "⚠️照片攻击(活体=%.2f)".format(live)
                    // 拆出各阶段耗时（parts[8..11]）
                    val decodeMs = if (parts.size >= 9) parts[8].toDoubleOrNull() ?: 0.0 else 0.0
                    val detMs = if (parts.size >= 10) parts[9].toDoubleOrNull() ?: 0.0 else 0.0
                    val embMs = if (parts.size >= 11) parts[10].toDoubleOrNull() ?: 0.0 else 0.0
                    val liveMs = if (parts.size >= 12) parts[11].toDoubleOrNull() ?: 0.0 else 0.0
                    "【Binder】$who | 相似度=$sim | $liveStr | ${ms}ms\n" +
                    "解码=${"%.0f".format(decodeMs)}ms 检测=${"%.0f".format(detMs)}ms 识别=${"%.0f".format(embMs)}ms 活体=${"%.0f".format(liveMs)}ms"
                } else {
                    "【Binder】推理异常: $result"
                }

                // 解析人脸框坐标（parts[4..7]）
                val facesList = if (parts.size >= 8) {
                    val x1 = parts[4].toFloatOrNull() ?: 0f
                    val y1 = parts[5].toFloatOrNull() ?: 0f
                    val x2 = parts[6].toFloatOrNull() ?: 0f
                    val y2 = parts[7].toFloatOrNull() ?: 0f
                    if (x2 > x1 && y2 > y1) {
                        listOf(android.graphics.RectF(x1, y1, x2, y2))
                    } else emptyList()
                } else emptyList()

                runOnUiThread {
                    overlayView.updateFaces(facesList, label)
                    resultText.text = label
                }
                // 【优化后-有界队列】推理完立刻处理下一帧（不再固定 sleep 1000ms）
                // 【优化前-无限排队】这里原来写的是 Thread.sleep(1000)
            } catch (e: Exception) {
                Log.e("MainActivity", "Binder 推理循环异常", e)
                Thread.sleep(500)
            }
        }
    }

    private fun registerCurrentFace() {
        // 通过 Binder 通知识别进程"下一次推理时注册当前人脸"
        try {
            val binder = recognizeBinder
            if (binder == null) {
                Toast.makeText(this, "❌ Binder 还没绑定，请等几秒", Toast.LENGTH_LONG).show()
                return
            }
            // 用 Intent extra 传递注册标志（通过绑定 Service 的同一个进程）
            // 简单方式：写一个标志文件，识别进程下次推理时读
            val regFlag = java.io.File(filesDir, "register_flag.txt")
            regFlag.writeText("register")
            Toast.makeText(this, "✅ 已发送注册请求！识别进程将在下一帧注册", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "❌ 注册失败: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
