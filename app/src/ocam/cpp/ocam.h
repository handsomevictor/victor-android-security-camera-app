// libocam 的内部接口。标准是 tools/ocam_ref.py：这里每个函数都对应它的一个函数，结果要对得上。
#pragma once
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace ocam {

struct Error {                                          // 只在我们自己的 C++ 代码里抛，绝不穿过 libjpeg 的 C 代码，也不出 JNI
    bool bad_data;                                      // true：文件本身是坏的；false：调用的人传错了参数
    std::string what;
};

constexpr size_t kMaxJpegBytes = 256u << 20;            // 一张 JPEG 最多 256 MB
constexpr int kMaxSide = 32768;
constexpr int64_t kMaxPixels = 120'000'000;             // 手机最大的是 5000 万像素，留一倍多的余量
constexpr int kMaxScans = 200;                          // 渐进式 JPEG 可以塞进无数遍扫描来拖死解码，超过就拒绝

struct Jpg;                                             // 一张打开的 JPEG：系数都在内存里

struct Info {
    int width, height, components, blocks_w, blocks_h, warnings;
    int q[64];                                          // 亮度的量化表，自然顺序 [u * 8 + v]
};

Jpg* jpg_open(const uint8_t* data, size_t n);
void jpg_close(Jpg* j);
Info jpg_info(const Jpg* j);
std::vector<uint8_t> jpg_write(Jpg* j);                 // 照现在的系数写成 JPEG：不带任何 APP 段，和 jpeglib 的 write_dct 去掉附加段以后逐字节相同
// 大块的内存（解开的图、改动图、补丁）都留在句柄里，不放到 Java 那边：安卓上 Java 的内存有上限
void jpg_decode(Jpg* j, int channels, int o);           // 解成正立方向：1 是亮度，3 是 RGB
const std::vector<uint8_t>& jpg_pixels(const Jpg* j, int* w, int* h, int* channels);
void jpg_cell(const Jpg* j, int x0, int y0, int x1, int y1, int channel, float* out);         // 这一块缩到 256x256，再除以 255
void jpg_place(Jpg* j, const float* q, int x0, int y0, int x1, int y1, double sigma, int taper);      // 网络的输出去接缝、放大，放进改动图的这一块
std::vector<float>& jpg_residual(Jpg* j);               // 改动图，和亮度图一样大；还没有就先开一张全 0 的
void jpg_jnd(Jpg* j, float strength);                   // 改动图乘上 JND 和强度
int jpg_embed(Jpg* j, uint8_t k[64]);                   // 把改动图改进亮度系数；返回 1 表示补丁要用两个字节一个数
void jpg_coefficients(Jpg* j, int16_t* out, size_t n);  // 亮度系数，一个方块 64 个，自然顺序。测试和自检用
std::vector<uint8_t>& jpg_body(Jpg* j);                 // 补丁的正文
void jpg_body_alloc(Jpg* j, size_t n);
void jpg_unpatch(Jpg* j, bool wide, int bh, int bw, const uint8_t k[64]);         // 从系数里减掉补丁

void shrink(const uint8_t* src, int stride, int step, int w, int h, float* dst);         // 缩到 256x256（和 Pillow 的 BILINEAR 相同），再除以 255
void place(const float* q, float* out, int w, int x0, int y0, int x1, int y1, double sigma, int taper);
void apply_jnd(float* out, const uint8_t* y, int w, int h, float strength);

}  // namespace ocam
