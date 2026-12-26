// 读写 JPEG 的系数。对应 tools/ocam_ref.py 的 load、write_jpg、luma、upright、coeff_delta 和 restore 里减补丁的那一步。
// libjpeg 出错时用 longjmp 跳回来，所以调用它的那几段代码里不放带析构函数的局部变量。
#include "ocam.h"

#include <algorithm>
#include <cmath>
#include <csetjmp>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>

extern "C" {
#include <jpeglib.h>
}

namespace ocam {
namespace {

struct Err {
    jpeg_error_mgr pub;
    jmp_buf jump;
    char msg[JMSG_LENGTH_MAX];
};

void on_error(j_common_ptr c) {
    Err* e = reinterpret_cast<Err*>(c->err);
    (*c->err->format_message)(c, e->msg);
    longjmp(e->jump, 1);
}
void on_message(j_common_ptr) {}                         // 什么都不往标准错误输出写
void on_emit(j_common_ptr c, int level) {
    if (level < 0) c->err->num_warnings++;
}
void on_progress(j_common_ptr c) {
    if (c->is_decompressor && reinterpret_cast<j_decompress_ptr>(c)->input_scan_number > kMaxScans) {
        Err* e = reinterpret_cast<Err*>(c->err);
        snprintf(e->msg, sizeof e->msg, "too many scans");
        longjmp(e->jump, 1);
    }
}
void setup(Err* e) {
    jpeg_std_error(&e->pub);
    e->pub.error_exit = on_error;
    e->pub.output_message = on_message;
    e->pub.emit_message = on_emit;
    e->msg[0] = 0;
}
template <class F>
bool guarded(Err* e, F f) {                             // f 里只能有普通的数和指针
    if (setjmp(e->jump)) return false;
    f();
    return true;
}

const int kRot[9] = {0, 0, 0, 2, 2, 1, 3, 3, 1};        // EXIF 方向 -> 逆时针转几个 90 度，和 ocam_ref.upright 一样
inline bool flipped(int o) { return o == 2 || o == 4 || o == 5 || o == 7; }
inline void to_upright(int o, int ws, int hs, int sy, int sx, int* uy, int* ux) {       // 传感器方向的一个点，转正以后在哪
    const int bx = flipped(o) ? ws - 1 - sx : sx;
    switch (kRot[o]) {
        case 0: *uy = sy; *ux = bx; break;
        case 1: *uy = ws - 1 - bx; *ux = sy; break;
        case 2: *uy = hs - 1 - sy; *ux = ws - 1 - bx; break;
        default: *uy = bx; *ux = hs - 1 - sy; break;
    }
}
void check_orientation(int o) {
    if (o < 1 || o > 8) throw Error{false, "方向只能是 1 到 8"};
}

}  // namespace

struct Jpg {
    std::vector<uint8_t> src;
    jpeg_decompress_struct d{};
    Err err{};
    jpeg_progress_mgr progress{};
    jvirt_barray_ptr* coef = nullptr;
    volatile bool created = false;                  // longjmp 回来以后还要读它，不是 volatile 的话值不确定
    std::vector<uint8_t> pix, body;                     // 解开的图（正立方向）；补丁的正文
    std::vector<float> res;                             // 改动图，和亮度图一样大
    int pw = 0, ph = 0, pch = 0, po = 1;
    ~Jpg() {
        if (created) jpeg_destroy_decompress(&d);
    }
};

namespace {

void check_header(const jpeg_decompress_struct& d) {
    const bool gray = d.num_components == 1 && d.jpeg_color_space == JCS_GRAYSCALE;
    const bool color = d.num_components == 3 && d.jpeg_color_space == JCS_YCbCr;
    if (d.data_precision != 8 || !(gray || color)) throw Error{true, "只支持 8 位的灰度或 YCbCr 的 JPEG"};
    if (d.image_width < 1 || d.image_height < 1 || d.image_width > static_cast<unsigned>(kMaxSide) || d.image_height > static_cast<unsigned>(kMaxSide) ||
        static_cast<int64_t>(d.image_width) * d.image_height > kMaxPixels)
        throw Error{true, "照片的尺寸超出范围"};
    if (d.comp_info[0].h_samp_factor != d.max_h_samp_factor || d.comp_info[0].v_samp_factor != d.max_v_samp_factor)
        throw Error{true, "亮度的点数比颜色少，不支持"};
}

void decode(const Jpg* j, int channels, int o, int wu, uint8_t* dst) {
    const int ws = static_cast<int>(j->d.image_width), hs = static_cast<int>(j->d.image_height);
    std::vector<uint8_t> line(static_cast<size_t>(ws) * channels);
    uint8_t* const lp = line.data();
    jpeg_decompress_struct d{};
    jpeg_progress_mgr progress{};
    progress.progress_monitor = on_progress;
    Err err;
    setup(&err);
    volatile bool created = false;                  // longjmp 回来以后还要读它，不是 volatile 的话值不确定
    const bool ok = guarded(&err, [&] {
        d.err = &err.pub;
        jpeg_create_decompress(&d);
        created = true;
        d.progress = &progress;
        jpeg_mem_src(&d, j->src.data(), static_cast<unsigned long>(j->src.size()));
        jpeg_read_header(&d, TRUE);
        d.out_color_space = channels == 1 ? JCS_GRAYSCALE : JCS_RGB;
        d.dct_method = JDCT_ISLOW;                      // 和 Pillow 一样
        jpeg_start_decompress(&d);
        while (d.output_scanline < d.output_height) {
            const int sy = static_cast<int>(d.output_scanline);
            JSAMPROW row = lp;
            jpeg_read_scanlines(&d, &row, 1);
            for (int sx = 0; sx < ws; sx++) {
                int uy, ux;
                to_upright(o, ws, hs, sy, sx, &uy, &ux);
                uint8_t* p = dst + (static_cast<size_t>(uy) * wu + ux) * channels;
                for (int c = 0; c < channels; c++) p[c] = lp[sx * channels + c];
            }
        }
        jpeg_finish_decompress(&d);
    });
    if (created) jpeg_destroy_decompress(&d);
    if (!ok) throw Error{true, err.msg};
}

JBLOCKROW block_row(Jpg* j, int by) {                    // 亮度的第 by 行方块，可以改
    JBLOCKARRAY rows = nullptr;
    if (!guarded(&j->err, [&] { rows = (j->d.mem->access_virt_barray)(reinterpret_cast<j_common_ptr>(&j->d), j->coef[0], static_cast<JDIMENSION>(by), 1, TRUE); }) || rows == nullptr)
        throw Error{true, j->err.msg};
    return rows[0];
}

struct Zig {                                            // 补丁里 64 个频率的顺序，和 ocam_ref.ZIG 一样：按 u + v 排，相同时按 u 排
    int pos[64];
    Zig() {
        int n = 0;
        for (int s = 0; s < 15; s++)
            for (int u = 0; u < 8; u++)
                if (s - u >= 0 && s - u < 8) pos[u * 8 + (s - u)] = n++;
    }
};
const Zig kZig;

}  // namespace

Jpg* jpg_open(const uint8_t* data, size_t n) {
    if (data == nullptr || n < 4 || n > kMaxJpegBytes) throw Error{true, "JPEG 的大小不对"};
    std::unique_ptr<Jpg> j(new Jpg);
    j->src.assign(data, data + n);
    setup(&j->err);
    Jpg* const p = j.get();
    if (!guarded(&p->err, [p] {
            p->d.err = &p->err.pub;
            jpeg_create_decompress(&p->d);
            p->created = true;
            jpeg_mem_src(&p->d, p->src.data(), static_cast<unsigned long>(p->src.size()));
            jpeg_read_header(&p->d, TRUE);
        }))
        throw Error{true, p->err.msg};
    check_header(p->d);
    p->progress.progress_monitor = on_progress;
    p->d.progress = &p->progress;
    if (!guarded(&p->err, [p] { p->coef = jpeg_read_coefficients(&p->d); }) || p->coef == nullptr) throw Error{true, p->err.msg};
    const jpeg_component_info& y = p->d.comp_info[0];
    if (y.quant_tbl_no < 0 || y.quant_tbl_no >= NUM_QUANT_TBLS || p->d.quant_tbl_ptrs[y.quant_tbl_no] == nullptr) throw Error{true, "没有亮度的量化表"};
    return j.release();
}

void jpg_close(Jpg* j) { delete j; }

Info jpg_info(const Jpg* j) {
    Info i{};
    const jpeg_component_info& y = j->d.comp_info[0];
    i.width = static_cast<int>(j->d.image_width);
    i.height = static_cast<int>(j->d.image_height);
    i.components = j->d.num_components;
    i.blocks_w = static_cast<int>(y.width_in_blocks);
    i.blocks_h = static_cast<int>(y.height_in_blocks);
    i.warnings = static_cast<int>(j->err.pub.num_warnings);
    for (int k = 0; k < 64; k++) i.q[k] = j->d.quant_tbl_ptrs[y.quant_tbl_no]->quantval[k];
    return i;
}

namespace {

// 写 JPEG 时的输出。不用库里的 jpeg_mem_dest：它扩容时会释放旧的那块内存，却要到正常结束才把新地址告诉我们，
// 中途出错的话我们手里的地址已经失效，再释放一次就是重复释放。这里直接写进一个 vector。
struct Sink {
    jpeg_destination_mgr pub{};
    std::vector<uint8_t> out;
};

void sink_fail(j_compress_ptr c, const char* why) {
    Err* e = reinterpret_cast<Err*>(c->err);
    snprintf(e->msg, sizeof e->msg, "%s", why);
    longjmp(e->jump, 1);                                       // 跳回 guarded，不会回来
}

bool sink_resize(Sink* s, size_t n) {                // C++ 的异常不能穿过 libjpeg 的 C 代码，在这里接住
    try { s->out.resize(n); return true; } catch (...) { return false; }
}

void sink_init(j_compress_ptr c) {
    Sink* s = reinterpret_cast<Sink*>(c->dest);
    if (!sink_resize(s, 1 << 16)) sink_fail(c, "内存不够");
    s->pub.next_output_byte = s->out.data();
    s->pub.free_in_buffer = s->out.size();
}

boolean sink_more(j_compress_ptr c) {                // 库在缓冲区写满时调用：整块都算写了，再翻一倍，最多到 kMaxJpegBytes
    Sink* s = reinterpret_cast<Sink*>(c->dest);
    const size_t old = s->out.size();
    if (old >= kMaxJpegBytes) sink_fail(c, "写出来的 JPEG 太大");
    if (!sink_resize(s, std::min(old * 2, kMaxJpegBytes))) sink_fail(c, "内存不够");
    s->pub.next_output_byte = s->out.data() + old;
    s->pub.free_in_buffer = s->out.size() - old;
    return TRUE;
}

void sink_done(j_compress_ptr c) {
    Sink* s = reinterpret_cast<Sink*>(c->dest);
    s->out.resize(s->out.size() - s->pub.free_in_buffer);
}

}  // namespace

std::vector<uint8_t> jpg_write(Jpg* j) {
    // 和 jpeglib 的 write_dct 做同样的事：照抄原文件的参数，标准的哈夫曼表，不是渐进式；分量的编号改成 0、1、2。
    // 不写 JFIF 和 Adobe 段：ocam_ref.write_jpg 反正会把所有 APP 段去掉。
    jpeg_compress_struct c{};
    Err err;
    setup(&err);
    const std::unique_ptr<Sink> sink(new Sink());   // 放在堆上：longjmp 回来以后还要用，不能是可能留在寄存器里的局部变量
    sink->pub.init_destination = sink_init;
    sink->pub.empty_output_buffer = sink_more;
    sink->pub.term_destination = sink_done;
    volatile bool created = false;                  // longjmp 回来以后还要读它，不是 volatile 的话值不确定
    const bool ok = guarded(&err, [&] {
        c.err = &err.pub;
        jpeg_create_compress(&c);
        created = true;
        c.dest = &sink->pub;
        jpeg_copy_critical_parameters(&j->d, &c);
        for (int i = 0; i < c.num_components; i++) c.comp_info[i].component_id = i;
        c.write_JFIF_header = FALSE;
        c.write_Adobe_marker = FALSE;
        jpeg_write_coefficients(&c, j->coef);
        jpeg_finish_compress(&c);
    });
    if (created) jpeg_destroy_compress(&c);
    if (!ok || sink->out.empty()) throw Error{true, ok ? "写不出 JPEG" : err.msg};
    return std::move(sink->out);
}

void jpg_decode(Jpg* j, int channels, int o) {
    check_orientation(o);
    if (channels != 1 && channels != 3) throw Error{false, "只能要 1 个或 3 个通道"};
    if (channels == 3 && j->d.num_components != 3) throw Error{true, "这张 JPEG 没有颜色"};
    const bool turned = kRot[o] & 1;
    const int w = static_cast<int>(turned ? j->d.image_height : j->d.image_width), h = static_cast<int>(turned ? j->d.image_width : j->d.image_height);
    j->res.clear();
    j->res.shrink_to_fit();
    j->pw = j->ph = j->pch = 0;
    j->pix.assign(static_cast<size_t>(w) * h * channels, 0);
    decode(j, channels, o, w, j->pix.data());
    j->pw = w;
    j->ph = h;
    j->pch = channels;
    j->po = o;
}

const std::vector<uint8_t>& jpg_pixels(const Jpg* j, int* w, int* h, int* channels) {
    if (j->pch == 0) throw Error{false, "还没有解开图像"};
    *w = j->pw;
    *h = j->ph;
    *channels = j->pch;
    return j->pix;
}

namespace {
void check_box(const Jpg* j, int x0, int y0, int x1, int y1) {
    if (j->pch == 0) throw Error{false, "还没有解开图像"};
    if (!(0 <= x0 && x0 < x1 && x1 <= j->pw && 0 <= y0 && y0 < y1 && y1 <= j->ph)) throw Error{false, "这一块超出了图像"};
}
}  // namespace

void jpg_cell(const Jpg* j, int x0, int y0, int x1, int y1, int channel, float* out) {
    check_box(j, x0, y0, x1, y1);
    if (channel < 0 || channel >= j->pch) throw Error{false, "没有这个通道"};
    shrink(j->pix.data() + (static_cast<size_t>(y0) * j->pw + x0) * j->pch + channel, j->pw * j->pch, j->pch, x1 - x0, y1 - y0, out);
}

void jpg_place(Jpg* j, const float* q, int x0, int y0, int x1, int y1, double sigma, int taper) {
    check_box(j, x0, y0, x1, y1);
    if (j->pch != 1) throw Error{false, "改动图要配亮度图"};
    if (!(sigma > 0.1 && sigma < 100) || taper < 0 || taper > 128) throw Error{false, "去接缝的参数不对"};
    place(q, jpg_residual(j).data(), j->pw, x0, y0, x1, y1, sigma, taper);
}

std::vector<float>& jpg_residual(Jpg* j) {
    if (j->pch != 1) throw Error{false, "改动图要配亮度图"};
    if (j->res.empty()) j->res.assign(static_cast<size_t>(j->pw) * j->ph, 0.f);
    return j->res;
}

void jpg_jnd(Jpg* j, float strength) {
    if (j->pch != 1 || j->res.empty()) throw Error{false, "还没有算改动图"};
    if (!(strength >= 0.f && strength <= 4.f)) throw Error{false, "强度不对"};
    apply_jnd(j->res.data(), j->pix.data(), j->pw, j->ph, strength);
}

void jpg_coefficients(Jpg* j, int16_t* out, size_t n) {
    const Info info = jpg_info(j);
    if (out == nullptr || n != static_cast<size_t>(info.blocks_w) * info.blocks_h * 64) throw Error{false, "放系数的位置大小不对"};
    for (int by = 0; by < info.blocks_h; by++) {
        const JBLOCKROW row = block_row(j, by);
        for (int bx = 0; bx < info.blocks_w; bx++)
            for (int i = 0; i < 64; i++) *out++ = row[bx][i];
    }
}

int jpg_embed(Jpg* j, uint8_t kout[64]) {
    if (j->pch != 1 || j->res.empty()) throw Error{false, "还没有算改动图"};
    const float* const res = j->res.data();
    const int w = j->pw, o = j->po;
    const Info info = jpg_info(j);
    const int ws = info.width, hs = info.height, bw = info.blocks_w, bh = info.blocks_h;
    const size_t nb = static_cast<size_t>(bw) * bh;
    int step[64];
    for (int i = 0; i < 64; i++) {
        if (info.q[i] < 1) throw Error{true, "量化表里有 0"};
        const int k = info.q[i] >= 3 ? 1 : info.q[i] == 2 ? 2 : 3;      // max(1, ceil(3 / Q))：每个系数的步长至少 3，补丁才小
        kout[i] = static_cast<uint8_t>(k);
        step[i] = info.q[i] * k;
    }
    double m[8][8];                                     // 8x8 的正交 DCT
    for (int u = 0; u < 8; u++)
        for (int x = 0; x < 8; x++) m[u][x] = (u == 0 ? std::sqrt(0.125) : 0.5) * std::cos((2 * x + 1) * u * M_PI / 16);
    std::vector<uint8_t> narrow(64 * nb, 0), wide;      // 一个字节一个数；碰到超过 127 的才换成两个字节
    for (int by = 0; by < bh; by++) {
        const JBLOCKROW row = block_row(j, by);
        for (int bx = 0; bx < bw; bx++) {
            double r[8][8], t[8][8];
            for (int u = 0; u < 8; u++) {
                const int sy = std::min(by * 8 + u, hs - 1);            // 超出画面的部分照抄最边上的点
                for (int v = 0; v < 8; v++) {
                    int uy, ux;
                    to_upright(o, ws, hs, sy, std::min(bx * 8 + v, ws - 1), &uy, &ux);
                    r[u][v] = res[static_cast<size_t>(uy) * w + ux];
                }
            }
            for (int u = 0; u < 8; u++)
                for (int v = 0; v < 8; v++) {
                    double s = 0;
                    for (int x = 0; x < 8; x++) s += r[u][x] * m[v][x];
                    t[u][v] = s;
                }
            JCOEF* const c = row[bx];
            const size_t at = static_cast<size_t>(by) * bw + bx;
            for (int u = 0; u < 8; u++)
                for (int v = 0; v < 8; v++) {
                    double s = 0;
                    for (int y = 0; y < 8; y++) s += m[u][y] * t[y][v];
                    const int i = u * 8 + v;
                    const double e0 = std::nearbyint(static_cast<double>(static_cast<float>(s)) / step[i]);        // 四舍六入五成双，和 numpy 的 rint 一样
                    int e = std::fabs(e0) <= 32767 ? static_cast<int>(e0) : 0;                // 太大的、不是数的（NaN）都当 0：直接转成整数是未定义的
                    const int c1 = c[i] + e * kout[i];
                    if (c1 > 1023 || c1 < -1023) e = 0;                 // 会超出 JPEG 范围的系数不改
                    if (e == 0) continue;
                    c[i] = static_cast<JCOEF>(c[i] + e * kout[i]);
                    const size_t p = kZig.pos[i] * nb + at;
                    if (wide.empty() && (e > 127 || e < -127)) {                // 和 ocam_ref.pack_patch 一样：绝对值超过 127 就用两个字节
                        wide.assign(2 * 64 * nb, 0);
                        for (size_t q = 0; q < 64 * nb; q++) {
                            const int16_t old = static_cast<int8_t>(narrow[q]);
                            wide[2 * q] = static_cast<uint8_t>(static_cast<uint16_t>(old) >> 8);
                            wide[2 * q + 1] = static_cast<uint8_t>(old);
                        }
                    }
                    if (wide.empty()) {
                        narrow[p] = static_cast<uint8_t>(static_cast<int8_t>(e));
                    } else {
                        wide[2 * p] = static_cast<uint8_t>(static_cast<uint16_t>(static_cast<int16_t>(e)) >> 8);
                        wide[2 * p + 1] = static_cast<uint8_t>(e);
                    }
                }
        }
    }
    const bool is_wide = !wide.empty();
    j->body = is_wide ? std::move(wide) : std::move(narrow);
    j->res = std::vector<float>();                      // 改动图和亮度图用完了，马上还掉：1200 万像素的照片能省 60 MB
    j->pix = std::vector<uint8_t>();
    j->pch = 0;
    return is_wide ? 1 : 0;
}

std::vector<uint8_t>& jpg_body(Jpg* j) {
    if (j->body.empty()) throw Error{false, "还没有补丁"};
    return j->body;
}

void jpg_body_alloc(Jpg* j, size_t n) {
    const Info info = jpg_info(j);
    const size_t nb = static_cast<size_t>(info.blocks_w) * info.blocks_h;
    if (n != 64 * nb && n != 128 * nb) throw Error{true, "补丁的尺寸和照片对不上"};
    j->body.assign(n, 0);
}

void jpg_unpatch(Jpg* j, bool wide, int bh, int bw, const uint8_t k[64]) {
    const Info info = jpg_info(j);
    const size_t nb = static_cast<size_t>(info.blocks_w) * info.blocks_h;
    if (bh != info.blocks_h || bw != info.blocks_w || j->body.size() != 64 * nb * (wide ? 2 : 1)) throw Error{true, "补丁的尺寸和照片对不上"};
    const uint8_t* const body = j->body.data();
    for (int by = 0; by < bh; by++) {
        const JBLOCKROW row = block_row(j, by);
        for (int bx = 0; bx < bw; bx++) {
            JCOEF* const c = row[bx];
            const size_t at = static_cast<size_t>(by) * bw + bx;
            for (int i = 0; i < 64; i++) {
                const size_t p = kZig.pos[i] * nb + at;
                const int e = wide ? static_cast<int16_t>(static_cast<uint16_t>(body[2 * p] << 8 | body[2 * p + 1])) : static_cast<int8_t>(body[p]);
                const int v = c[i] - e * k[i];
                if (v > 32767 || v < -32768) throw Error{true, "补丁和照片对不上"};
                c[i] = static_cast<JCOEF>(v);
            }
        }
    }
}

}  // namespace ocam
