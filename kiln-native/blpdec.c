/* BLP2 top-mip decoder for Kiln on Android (kilnlib/blp.py loads it with ctypes
   when numpy is not there). The same arithmetic as blp.py's numpy decoder, so the
   PNGs it writes are pixel-identical:
     RGB565 expands as v*255/31 and v*255/63, interpolations truncate,
     DXT1 punch-through when c0 <= c1, DXT3 alpha a4*255/15, DXT5 6/8-step ramps,
     palette alpha 1/4/8 bits (4-bit: low nibble first).
   int kiln_blp_decode(const uint8_t* data, size_t n, uint8_t* out, size_t cap, int* w, int* h)
     out == NULL: only *w/*h are filled. Returns 0, or a negative error. */
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define HDR 148 /* "<4sIBBBBII16I16I" */
#define HDR_FULL (HDR + 1024)

static uint32_t rd32(const uint8_t* p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }

static void expand565(unsigned c, int rgb[3]) {
    rgb[0] = ((c >> 11) & 0x1F) * 255 / 31;
    rgb[1] = ((c >> 5) & 0x3F) * 255 / 63;
    rgb[2] = (c & 0x1F) * 255 / 31;
}

/* one colour half (8 bytes) -> 16 RGB + transparent flags */
static void colour_block(const uint8_t* cb, int punch, uint8_t rgb[16][3], uint8_t transp[16]) {
    unsigned c0 = cb[0] | (cb[1] << 8), c1 = cb[2] | (cb[3] << 8);
    int p[4][3];
    expand565(c0, p[0]);
    expand565(c1, p[1]);
    int three = punch && c0 <= c1;
    for (int k = 0; k < 3; ++k) {
        if (three) {
            p[2][k] = (p[0][k] + p[1][k]) / 2;
            p[3][k] = 0;
        } else {
            p[2][k] = (2 * p[0][k] + p[1][k]) / 3;
            p[3][k] = (p[0][k] + 2 * p[1][k]) / 3;
        }
    }
    uint32_t bits = rd32(cb + 4);
    for (int i = 0; i < 16; ++i) {
        int idx = (bits >> (2 * i)) & 3;
        for (int k = 0; k < 3; ++k) rgb[i][k] = (uint8_t)p[idx][k];
        transp[i] = three && idx == 3;
    }
}

static void dxt5_alpha(const uint8_t* ab, uint8_t a[16]) {
    int a0 = ab[0], a1 = ab[1], r[8];
    r[0] = a0;
    r[1] = a1;
    if (a0 > a1) {
        for (int i = 0; i < 6; ++i) r[2 + i] = ((6 - i) * a0 + (1 + i) * a1) / 7;
    } else {
        for (int i = 0; i < 4; ++i) r[2 + i] = ((4 - i) * a0 + (1 + i) * a1) / 5;
        r[6] = 0;
        r[7] = 255;
    }
    uint64_t bits = 0;
    for (int i = 0; i < 6; ++i) bits |= (uint64_t)ab[2 + i] << (8 * i);
    for (int i = 0; i < 16; ++i) a[i] = (uint8_t)r[(bits >> (3 * i)) & 7];
}

static void dxt3_alpha(const uint8_t* ab, uint8_t a[16]) {
    for (int i = 0; i < 8; ++i) {
        a[2 * i] = (uint8_t)((ab[i] & 0x0F) * 255 / 15);
        a[2 * i + 1] = (uint8_t)((ab[i] >> 4) * 255 / 15);
    }
}

static void decode_dxt(const uint8_t* src, size_t size, int w, int h, int kind, uint8_t* out) {
    const int bw = (w + 3) / 4, bh = (h + 3) / 4, bs = kind == 1 ? 8 : 16;
    const size_t have = size / bs;
    memset(out, 0, (size_t)w * h * 4);  /* blocks past the end of the data stay zero */
    for (int by = 0; by < bh; ++by)
        for (int bx = 0; bx < bw; ++bx) {
            const size_t b = (size_t)by * bw + bx;
            if (b >= have) continue;
            const uint8_t* blk = src + b * bs;
            uint8_t rgb[16][3], tr[16], al[16];
            if (kind == 1) {
                colour_block(blk, 1, rgb, tr);
                for (int i = 0; i < 16; ++i) al[i] = tr[i] ? 0 : 255;
            } else {
                colour_block(blk + 8, 0, rgb, tr);
                if (kind == 3) dxt3_alpha(blk, al);
                else dxt5_alpha(blk, al);
            }
            for (int i = 0; i < 16; ++i) {
                const int x = bx * 4 + (i & 3), y = by * 4 + (i >> 2);
                if (x >= w || y >= h) continue;
                uint8_t* o = out + ((size_t)y * w + x) * 4;
                o[0] = rgb[i][0];
                o[1] = rgb[i][1];
                o[2] = rgb[i][2];
                o[3] = al[i];
            }
        }
}

static void decode_palette(const uint8_t* src, size_t size, int w, int h, const uint8_t* pal, int depth,
                           uint8_t* out) {
    const size_t n = (size_t)w * h;
    for (size_t i = 0; i < n; ++i) {
        const uint8_t idx = i < size ? src[i] : 0;
        const uint32_t c = rd32(pal + 4u * idx);
        uint8_t* o = out + i * 4;
        o[0] = (c >> 16) & 0xFF;
        o[1] = (c >> 8) & 0xFF;
        o[2] = c & 0xFF;
        const uint8_t* rest = src + n;
        const size_t rn = size > n ? size - n : 0;
        uint8_t a = 255;
        if (depth == 8) {
            a = i < rn ? rest[i] : 0;
        } else if (depth == 4) {
            const uint8_t ab = i / 2 < rn ? rest[i / 2] : 0;
            a = (i % 2 == 0) ? (ab & 0x0F) * 17 : (ab >> 4) * 17;
        } else if (depth == 1) {
            const uint8_t ab = i / 8 < rn ? rest[i / 8] : 0;
            a = ((ab >> (i % 8)) & 1) ? 255 : 0;
        }
        o[3] = a;
    }
}

int kiln_blp_decode(const uint8_t* d, size_t n, uint8_t* out, size_t cap, int* pw, int* ph) {
    if (n < HDR_FULL) return -1;
    if (memcmp(d, "BLP2", 4) != 0) return -2;
    const int comp = d[8], depth = d[9], enc = d[10];
    const uint32_t w = rd32(d + 12), h = rd32(d + 16);
    if (!(w > 0 && w <= 4096 && h > 0 && h <= 4096)) return -3;
    const uint32_t off = rd32(d + 20), size = rd32(d + 20 + 64);
    if ((uint64_t)off + size > n) return -4;
    *pw = (int)w;
    *ph = (int)h;
    if (!out) return 0;
    if (cap < (size_t)w * h * 4) return -5;
    const uint8_t* src = d + off;
    if (comp == 1) {
        decode_palette(src, size, (int)w, (int)h, d + HDR, depth, out);
    } else if (comp == 2) {
        int kind = 1;
        if (depth == 0 || enc == 0) kind = 1;
        else if (enc == 1) kind = 3;
        else if (enc == 7) kind = 5;
        decode_dxt(src, size, (int)w, (int)h, kind, out);
    } else {
        if (size < (uint64_t)w * h * 4) return -6;
        for (size_t i = 0; i < (size_t)w * h; ++i) {
            out[i * 4 + 0] = src[i * 4 + 2];
            out[i * 4 + 1] = src[i * 4 + 1];
            out[i * 4 + 2] = src[i * 4 + 0];
            out[i * 4 + 3] = src[i * 4 + 3];
        }
    }
    return 0;
}
