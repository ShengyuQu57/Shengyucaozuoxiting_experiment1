package com.example.faceaioslab

import android.app.ActivityManager
import android.os.Bundle
import android.os.Process
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class SystemStatusActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this)
        tv.textSize = 16f
        tv.setPadding(40, 80, 40, 40)
        setContentView(tv)

        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val processes = am.runningAppProcesses

        val sb = StringBuilder()
        sb.append("===== 系统状态 =====\n\n")
        sb.append("当前页面 PID: ").append(Process.myPid()).append("\n\n")

        sb.append("===== 本应用所有进程（含内存占用）=====\n")
        for (p in processes) {
            if (p.processName.contains("faceaioslab")) {
                // 获取该进程的 PSS 内存占用（单位 KB，转成 MB）
                val memInfo = am.getProcessMemoryInfo(intArrayOf(p.pid))
                val pssMB = memInfo[0].totalPss / 1024.0
                val nativeMB = memInfo[0].nativePss / 1024.0
                val dalvikMB = memInfo[0].dalvikPss / 1024.0
                sb.append("PID = ").append(p.pid)
                sb.append(" | 进程名 = ").append(p.processName)
                sb.append("\n   PSS总内存 = ").append(String.format("%.1f", pssMB)).append(" MB")
                sb.append(" (Native=").append(String.format("%.1f", nativeMB)).append("MB")
                sb.append(" Dalvik=").append(String.format("%.1f", dalvikMB)).append("MB)")
                sb.append(" | 重要性 = ").append(p.importance).append("\n")
            }
        }

        sb.append("\n===== 系统总内存 =====\n")
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalMB = mi.totalMem / (1024.0 * 1024.0)
        val availMB = mi.availMem / (1024.0 * 1024.0)
        sb.append("总内存 = ").append(String.format("%.0f", totalMB)).append(" MB")
        sb.append(" | 可用内存 = ").append(String.format("%.0f", availMB)).append(" MB")
        sb.append(" | 低内存阈值 = ").append(String.format("%.0f", mi.threshold / (1024.0 * 1024.0))).append(" MB\n")

        sb.append("\n===== 信号量说明 =====\n")
        sb.append("InferenceService 使用 Semaphore(1, true)\n")
        sb.append("P 操作 = semaphore.acquire()\n")
        sb.append("V 操作 = semaphore.release()\n")
        sb.append("同一时刻只允许 1 个推理请求执行\n")

        tv.text = sb.toString()
    }
}
