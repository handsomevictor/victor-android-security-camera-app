// 隐形水印的图像计算。对应 tools/ocam_ref.py 的 shrink、residual 里去接缝和放大的部分、jnd。
// 这里的数要和 Pillow、OpenCV 算出来的对得上，所以照着它们的算法写，不图快。
#include "ocam.h"

#include <algorithm>
#include <cmath>
#include <mutex>

namespace ocam {
namespace {

inline int reflect(int i, int n) {                      // OpenCV 默认的边界：BORDER_REFLECT_101
    if (n == 1) return 0;
    while (i < 0 || i >= n) i = i < 0 ? -i : 2 * n - 2 - i;
    return i;
}

struct Taps {                                           // Pillow 的 precompute_coeffs，三角形滤波（BILINEAR）
    int ksize = 0;
    std::vector<int> first, count;
    std::vector<double> k;
    Taps(int in, int out) {
        const double scale = static_cast<double>(in) / out, fs = scale < 1.0 ? 1.0 : scale, support = fs;
        ksize = static_cast<int>(std::ceil(support)) * 2 + 1;
        first.resize(out);
        count.resize(out);
        k.assign(static_cast<size_t>(out) * ksize, 0.0);
        for (int xx = 0; xx < out; xx++) {
            const double center = (xx + 0.5) * scale, ss = 1.0 / fs;
            int lo = static_cast<int>(center - support + 0.5), hi = static_cast<int>(center + support + 0.5);
            if (lo < 0) lo = 0;
            if (hi > in) hi = in;
            hi -= lo;
            double* w = &k[static_cast<size_t>(xx) * ksize];
            double sum = 0;
            for (int x = 0; x < hi; x++) {
                double t = (x + lo - center + 0.5) * ss;
                if (t < 0) t = -t;
                w[x] = t < 1.0 ? 1.0 - t : 0.0;
                sum += w[x];
            }
            if (sum != 0.0)
                for (int x = 0; x < hi; x++) w[x] /= sum;
            first[xx] = lo;
            count[xx] = hi;
        }
    }
};

}  // namespace

void shrink(const uint8_t* src, int stride, int step, int w, int h, float* dst) {
    const Taps tx(w, 256), ty(h, 256);
    std::vector<float> tmp(static_cast<size_t>(h) * 256);            // 先横着缩，中间结果存成单精度，再竖着缩：和 Pillow 的顺序一样
    for (int y = 0; y < h; y++) {
        const uint8_t* row = src + static_cast<size_t>(y) * stride;
        for (int xx = 0; xx < 256; xx++) {
            const double* k = &tx.k[static_cast<size_t>(xx) * tx.ksize];
            const uint8_t* p = row + static_cast<size_t>(tx.first[xx]) * step;
            double s = 0;
            for (int x = 0; x < tx.count[xx]; x++) s += p[static_cast<size_t>(x) * step] * k[x];
            tmp[static_cast<size_t>(y) * 256 + xx] = static_cast<float>(s);
        }
    }
    for (int yy = 0; yy < 256; yy++) {
        const double* k = &ty.k[static_cast<size_t>(yy) * ty.ksize];
        for (int xx = 0; xx < 256; xx++) {
            double s = 0;
            for (int y = 0; y < ty.count[yy]; y++) s += tmp[static_cast<size_t>(ty.first[yy] + y) * 256 + xx] * k[y];
            dst[yy * 256 + xx] = static_cast<float>(s) / 255.f;          // 网络要 0 到 1 的数
        }
    }
}

void place(const float* q, float* out, int w, int x0, int y0, int x1, int y1, double sigma, int taper) {
    const int n = 256;
    // 1. 减去自己的高斯模糊。核的大小和数值照 cv2.GaussianBlur(q, (0, 0), sigma) 对单精度图的算法
    const int ks = static_cast<int>(std::lrint(sigma * 8 + 1)) | 1, r = ks / 2;
    std::vector<float> g(ks);
    double sum = 0;
    for (int i = 0; i < ks; i++) sum += std::exp(-0.5 * (i - r) * (i - r) / (sigma * sigma));
    for (int i = 0; i < ks; i++) g[i] = static_cast<float>(std::exp(-0.5 * (i - r) * (i - r) / (sigma * sigma)) / sum);
    std::vector<float> a(n * n), b(n * n);
    for (int y = 0; y < n; y++)                         // 横向
        for (int x = 0; x < n; x++) {
            float s = g[r] * q[y * n + x];
            for (int i = 1; i <= r; i++) s += g[r + i] * (q[y * n + reflect(x - i, n)] + q[y * n + reflect(x + i, n)]);
            a[y * n + x] = s;
        }
    for (int y = 0; y < n; y++)                         // 纵向
        for (int x = 0; x < n; x++) {
            float s = g[r] * a[y * n + x];
            for (int i = 1; i <= r; i++) s += g[r + i] * (a[reflect(y - i, n) * n + x] + a[reflect(y + i, n) * n + x]);
            b[y * n + x] = s;
        }
    // 2. 四边渐弱到 0
    std::vector<float> ramp(n, 1.0f);
    for (int i = 0; i < taper && i < n; i++) ramp[i] = ramp[n - 1 - i] = static_cast<float>(.5 - .5 * std::cos(M_PI * (i + .5) / taper));
    for (int y = 0; y < n; y++)
        for (int x = 0; x < n; x++) a[y * n + x] = (q[y * n + x] - b[y * n + x]) * ramp[y] * ramp[x];
    // 3. 放大回这一块原来的大小，照 cv2.resize 的 INTER_LINEAR
    const int dw = x1 - x0, dh = y1 - y0;
    std::vector<int> xi(dw);
    std::vector<float> xf(dw), line0(dw), line1(dw);
    const double sx = static_cast<double>(n) / dw, sy = static_cast<double>(n) / dh;
    for (int dx = 0; dx < dw; dx++) {
        float f = static_cast<float>((dx + 0.5) * sx - 0.5);
        int i = static_cast<int>(std::floor(f));
        f -= i;
        if (i < 0) { i = 0; f = 0; }
        if (i >= n - 1) { i = n - 1; f = 0; }
        xi[dx] = i;
        xf[dx] = f;
    }
    auto hline = [&](int row, std::vector<float>& line) {
        const float* s = &a[row * n];
        for (int dx = 0; dx < dw; dx++) {
            const int i = xi[dx];
            line[dx] = i >= n - 1 ? s[i] : s[i] * (1.f - xf[dx]) + s[i + 1] * xf[dx];
        }
    };
    int have0 = -1, have1 = -1;
    for (int dy = 0; dy < dh; dy++) {
        float f = static_cast<float>((dy + 0.5) * sy - 0.5);
        const int i = static_cast<int>(std::floor(f));
        f -= i;
        const int r0 = std::clamp(i, 0, n - 1), r1 = std::clamp(i + 1, 0, n - 1);
        if (r0 != have0) {
            if (r0 == have1) std::swap(line0, line1), std::swap(have0, have1);
            else hline(r0, line0), have0 = r0;
        }
        if (r1 != have1) hline(r1, line1), have1 = r1;
        float* d = out + static_cast<size_t>(y0 + dy) * w + x0;
        for (int dx = 0; dx < dw; dx++) d[dx] = line0[dx] * (1.f - f) + line1[dx] * f;
    }
}

void apply_jnd(float* out, const uint8_t* y, int w, int h, float strength) {
    // 人眼能容忍的改动量，和 videoseal/modules/jnd.py 的 jnd_1_1 相同：亮度适应（5x5 加权平均）加对比掩蔽（Sobel）
    static std::vector<float> la_table, cm_table;       // 两项都只取决于整数，先算好
    static std::once_flag once;
    std::call_once(once, [] {
        la_table.resize(32 * 255 + 1);
        for (size_t i = 0; i < la_table.size(); i++) {
            const float la = static_cast<float>(i) / 32.f;
            la_table[i] = la <= 127.f ? 17.f * (1.f - std::sqrt(la / 127.f + 1e-5f)) : 0.0234375f * (la - 127.f) + 3.f;
        }
        cm_table.resize(2 * 1020 * 1020 + 1);
        for (size_t i = 0; i < cm_table.size(); i++) {
            const float cm = std::sqrt(static_cast<float>(i));
            cm_table[i] = 1.872f * std::pow(cm, 2.4f) / (cm * cm + 676.f);
        }
    });
    std::vector<int> col5(w), col3(w);
    for (int yy = 0; yy < h; yy++) {
        const uint8_t* r[5];
        for (int d = -2; d <= 2; d++) r[d + 2] = y + static_cast<size_t>(reflect(yy + d, h)) * w;
        for (int x = 0; x < w; x++) {
            col3[x] = r[1][x] + r[2][x] + r[3][x];
            col5[x] = col3[x] + r[0][x] + r[4][x];
        }
        float* o = out + static_cast<size_t>(yy) * w;
        for (int x = 0; x < w; x++) {
            const int a = reflect(x - 2, w), b = reflect(x - 1, w), c = reflect(x + 1, w), d = reflect(x + 2, w);
            const int s = col5[a] + col5[b] + col5[x] + col5[c] + col5[d] + col3[b] + col3[x] + col3[c] - 2 * r[2][x];
            const int gx = (r[1][c] - r[1][b]) + 2 * (r[2][c] - r[2][b]) + (r[3][c] - r[3][b]);
            const int gy = (r[3][b] - r[1][b]) + 2 * (r[3][x] - r[1][x]) + (r[3][c] - r[1][c]);
            const float la = la_table[s], cm = cm_table[gx * gx + gy * gy];
            const float jnd = std::max(la + cm - .3f * std::min(la, cm), 0.f);
            o[x] = o[x] * jnd * strength;
        }
    }
}

}  // namespace ocam
