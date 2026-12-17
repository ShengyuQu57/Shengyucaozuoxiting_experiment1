# FaceAIOsLab — 基于 Android 的离线人脸识别 App

> 操作系统综合实验期末大作业：双进程 IPC + 三模型推理 + 有界队列背压

---

## 项目简介

一个完全离线（不联网）的 Android 人脸识别 App，基于 **ONNX Runtime** 在手机端运行三个深度学习模型：

| 模型 | 作用 | 文件 | 大小 |
|---|---|---|---|
| **SCRFD** | 人脸检测（定位人脸框） | `scrfd_2.5g.onnx` | 16 MB |
| **EdgeFace** | 人脸特征提取（112×112 → 512 维向量） | `edgeface.onnx` | 166 MB |
| **MiniFASNetV2** | 活体检测（防照片/屏幕攻击） | `minifasnet.onnx` | 1.67 MB |

---

## 操作系统核心设计

### 1. 双进程架构（Binder IPC）

```
主进程 :app（PID 23197）              识别进程 :recognize（PID 23274）
├─ CameraX 预览                        ├─ SCRFD 人脸检测
├─ JPEG 压缩                           ├─ EdgeFace 特征提取
└─ UI 渲染（人脸框 + 文字）  ◄──────►  └─ MiniFASNet 活体检测
           Binder IPC（AIDL）
```

- **AIDL 接口**：`IFaceRecognize.aidl`，方法 `String recognizeImage(in byte[] jpeg)`
- **故障隔离**：识别进程崩溃不影响 UI 预览

### 2. 信号量保护临界区

```kotlin
private val semaphore = Semaphore(1, true)   // permits=1, 公平模式

semaphore.acquire()          // P 操作
try {
    // ORT 推理临界区（非线程安全）
} finally {
    semaphore.release()      // V 操作（finally 保证不泄漏）
}
```

### 3. 有界队列背压（Backpressure）

```kotlin
if (!queueSemaphore.tryAcquire()) {
    droppedFrames++          // 识别进程忙时直接丢帧
    continue                 // 不排队，防止 P95 爆炸
}
```

---

## 实验数据（四版本对照）

| 指标 | 版本 1 基线 | 版本 4 全优化 | 变化 |
|---|---|---|---|
| 端到端延迟 | 729.4 ms | **371.9 ms** | **↓49%** |
| 有效 FPS | 1.37 | **2.69** | **↑96%** |
| 总内存 | 618.4 MB | 540.0 MB | ↓13% |
| 相似度 | 0.880 | 0.874 | ↓0.7%（可接受） |

**优化方向**：
- 模型侧：SCRFD 输入分辨率 640×640 → 320×320（检测加速 4.3 倍）
- 系统侧：有界队列 + tryAcquire（P95 尾部延迟更稳定）

---

## 失败案例（实测证伪）

| 优化方向 | 实测结果 | 原因 |
|---|---|---|
| FP16 量化配置 | 690ms → 702ms（无加速） | 骁龙 8 Gen 3 CPU 无 FP16 硬件指令 |
| NNAPI 加速器 | 709ms（无加速） | SCRFD 后处理不兼容 NNAPI 算子 |

> 验证实验要求原话：「不能预设量化一定加速，须明确硬件/算子兼容性」

---

## 项目结构

```
FaceAIOsLab/
├── app/src/main/
│   ├── aidl/com/example/faceaioslab/
│   │   └── IFaceRecognize.aidl      # Binder IPC 接口
│   ├── java/com/example/faceaioslab/
│   │   ├── MainActivity.kt           # 主进程：CameraX + UI
│   │   ├── RecognizeService.kt       # 识别进程：模型推理
│   │   ├── FaceDetector.kt           # SCRFD 封装
│   │   ├── EmbeddingExtractor.kt     # EdgeFace 封装
│   │   ├── LivenessDetector.kt       # MiniFASNet 封装
│   │   ├── FaceOverlayView.kt         # 人脸框绘制
│   │   └── SystemStatusActivity.kt   # 系统状态页（PID/内存）
│   └── assets/                        # 模型文件（未上传，见下）
├── 实验报告_第二版.html               # 完整实验报告
└── build.gradle.kts
```

---

## 模型文件说明（重要）

三个 ONNX 模型文件（共 184 MB）**未上传到 GitHub**，原因：
- `edgeface.onnx` 166 MB 超过 GitHub 单文件 100 MB 限制

**获取方式**：
1. 从本地 `app/src/main/assets/` 目录直接复制
2. 或使用 Git LFS 管理

---

## 技术栈

- **语言**：Kotlin
- **CameraX**：前置摄像头实时预览
- **ONNX Runtime 1.20**：端侧模型推理
- **AIDL**：跨进程通信
- **Semaphore**：临界区保护
- **minSdk 24 / targetSdk 37**

---

## 测试设备

- vivo V2425A（骁龙 8 Gen 3，Android 14）
