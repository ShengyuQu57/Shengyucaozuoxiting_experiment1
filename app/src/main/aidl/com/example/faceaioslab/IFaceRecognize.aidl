package com.example.faceaioslab;

interface IFaceRecognize {
    // 主进程传 JPEG 字节数组给识别进程，返回结果字符串
    String recognizeImage(in byte[] jpeg);
}
