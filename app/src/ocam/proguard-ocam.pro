# 试用版和正式版会压缩、改名代码（R8）。下面这些是 C++ 那边按名字找的，不能改名、不能删。

# 我们自己的 JNI 入口（app/src/ocam/cpp/ocam_jni.cpp 里的 Java_app_ocam_mark_Native_…）
-keep class app.ocam.mark.Native { *; }

# OpenCV 官方安卓包没有自带规则。它的 Java 类只是 native 的外壳，C++ 那边会按名字回来找类、构造函数和字段。
-keep class org.opencv.** { *; }

# ONNX Runtime 的包自带的规则只保留了它的上报组件（已经在清单里去掉），跑模型用的类一条都没写。
# 它的 C++ 同样按名字找 Java 的类、方法和字段（OrtException、OnnxTensor、TensorInfo……）。
-keep class ai.onnxruntime.** { *; }
