/* UMX 前向：gemv + 3 层 BiLSTM + 两次全连接。算子只有矩阵向量乘和逐元素，全部 NEON。 */
#include "vocal_core.h"
#include <arm_neon.h>

static inline float sigmoidf_(float x) { return 1.0f / (1.0f + expf(-x)); }


/* y[0..out) = W · x，W 行主序 [out][in]（LSTM 的 W/R 是这种布局，不是 [in][out]） */
static void gemv_row(const float *W, const float *x, float *y, int out, int in) {
    for (int o = 0; o < out; o++) {
        const float *wr = W + (long) o * in;
        float32x4_t acc = vdupq_n_f32(0.f);
        int i = 0;
        for (; i + 8 <= in; i += 8) {
            acc = vmlaq_f32(acc, vld1q_f32(wr + i),     vld1q_f32(x + i));
            acc = vmlaq_f32(acc, vld1q_f32(wr + i + 4), vld1q_f32(x + i + 4));
        }
        float s = vgetq_lane_f32(acc, 0) + vgetq_lane_f32(acc, 1)
                + vgetq_lane_f32(acc, 2) + vgetq_lane_f32(acc, 3);
        for (; i < in; i++) s += wr[i] * x[i];
        y[o] = s;
    }
}
/* y += W · x（行主序 [out][in]） */
static void gemv_row_acc(const float *W, const float *x, float *y, int out, int in) {
    for (int o = 0; o < out; o++) {
        const float *wr = W + (long) o * in;
        float32x4_t acc = vdupq_n_f32(0.f);
        int i = 0;
        for (; i + 8 <= in; i += 8) {
            acc = vmlaq_f32(acc, vld1q_f32(wr + i),     vld1q_f32(x + i));
            acc = vmlaq_f32(acc, vld1q_f32(wr + i + 4), vld1q_f32(x + i + 4));
        }
        float s = vgetq_lane_f32(acc, 0) + vgetq_lane_f32(acc, 1)
                + vgetq_lane_f32(acc, 2) + vgetq_lane_f32(acc, 3);
        for (; i < in; i++) s += wr[i] * x[i];
        y[o] += s;
    }
}

/* y[0..out) += x[0..in) · W，W 行主序 [in][out] */
static void gemv(const float *W, const float *x, float *y, int in, int out) {
    memset(y, 0, sizeof(float) * out);
    for (int i = 0; i < in; i++) {
        float xi = x[i];
        const float *wr = W + (long) i * out;
        float32x4_t xv = vdupq_n_f32(xi);
        int o = 0;
        for (; o + 8 <= out; o += 8) {
            vst1q_f32(y + o,     vmlaq_f32(vld1q_f32(y + o),     xv, vld1q_f32(wr + o)));
            vst1q_f32(y + o + 4, vmlaq_f32(vld1q_f32(y + o + 4), xv, vld1q_f32(wr + o + 4)));
        }
        for (; o < out; o++) y[o] += xi * wr[o];
    }
}
/* y += x·W（不清零） */
static void gemv_acc(const float *W, const float *x, float *y, int in, int out) {
    for (int i = 0; i < in; i++) {
        float xi = x[i];
        const float *wr = W + (long) i * out;
        float32x4_t xv = vdupq_n_f32(xi);
        int o = 0;
        for (; o + 8 <= out; o += 8) {
            vst1q_f32(y + o,     vmlaq_f32(vld1q_f32(y + o),     xv, vld1q_f32(wr + o)));
            vst1q_f32(y + o + 4, vmlaq_f32(vld1q_f32(y + o + 4), xv, vld1q_f32(wr + o + 4)));
        }
        for (; o < out; o++) y[o] += xi * wr[o];
    }
}

/* 一层双向 LSTM：in[T][din] → out[T][2*HID] */
static void lstm_layer(const Tn *W, const Tn *R, const Tn *B, int din, int T,
                       const float *in, float *out) {
    const int H = HID, G = 4 * H;
    float *h[2], *c[2], *g = (float *) malloc(sizeof(float) * G);
    for (int d = 0; d < 2; d++) {
        h[d] = (float *) calloc(H, sizeof(float));
        c[d] = (float *) calloc(H, sizeof(float));
    }
    for (int d = 0; d < 2; d++) {
        const float *Wd = W->data + (long) d * G * din;
        const float *Rd = R->data + (long) d * G * H;
        const float *Bd = B->data + (long) d * 2 * G;
        for (int k = 0; k < T; k++) {
            int t = d == 0 ? k : (T - 1 - k);
            gemv_row(Wd, in + (long) t * din, g, G, din);
            gemv_row_acc(Rd, h[d], g, G, H);
            for (int j = 0; j < G; j++) g[j] += Bd[j] + Bd[G + j];
            for (int j = 0; j < H; j++) {
                float i  = sigmoidf_(g[j]);
                float o  = sigmoidf_(g[H + j]);
                float f  = sigmoidf_(g[2 * H + j]);
                float cn = tanhf(g[3 * H + j]);
                c[d][j] = f * c[d][j] + i * cn;
                h[d][j] = o * tanhf(c[d][j]);
                out[(long) t * 2 * H + d * H + j] = h[d][j];
            }
        }
    }
    for (int d = 0; d < 2; d++) { free(h[d]); free(c[d]); }
    free(g);
}

/* BN + 可选 tanh/relu：直接算出 a/c 再作用 */
static void bn_apply(const Tn *w, const Tn *b, const Tn *mean, const Tn *var, float *x, int n) {
    const float eps = 1e-5f;
    for (int i = 0; i < n; i++) {
        float a = w->data[i] / sqrtf(var->data[i] + eps);
        x[i] = x[i] * a + (b->data[i] - mean->data[i] * a);
    }
}

void net_forward(const Model *m, const float *mag, int T, float *mask, const float *norm) {
    const int D0 = 2 * NIN;         /* 2974 */
    const int D1 = 512;
    const int DOUT = 2 * NBIN;      /* 4098 */

    float *x  = (float *) malloc(sizeof(float) * (long) T * D0);
    float *h  = (float *) malloc(sizeof(float) * (long) T * D1);
    float *l0 = (float *) malloc(sizeof(float) * (long) T * D1);   /* tanh(fc1) */
    float *lo = (float *) malloc(sizeof(float) * (long) T * D1);   /* lstm 输出 */
    float *cc = (float *) malloc(sizeof(float) * (long) T * 1024);
    float *o1 = (float *) malloc(sizeof(float) * (long) T * D1);
    float *o2 = (float *) malloc(sizeof(float) * (long) T * DOUT);

    /* ① 输入归一化：(x + input_mean) * input_scale，逐 bin 各一份 —— 这就是 UMX 官方的
     *    前处理（openunmix/model.py 里 SpectrogramNorm 那两步），必须用模型自带的统计量。
     *
     *   ★ 0.4.7 纠正：以前这里用"本曲每个 bin 的标准差"顶替，理由是觉得模型自带的
     *     input_mean≈0、input_scale 里有负数和 0 像是坏的。实测反了：
     *       模型自带统计 → 掩码 低频 0.002 / 人声带 0.103（选择性 51 倍）
     *       x/std 顶替   → 掩码 低频 0.009 / 人声带 0.002（人声带比低频还低，完全反了）
     *     也就是说"坏"的不是那两张表，是这个"修正"本身。见设计文档 §18。 */
    for (int t = 0; t < T; t++) {
        for (int c = 0; c < 2; c++) {
            const float *src = mag + ((long) t * 2 + c) * NBIN;
            float *dst = x + (long) t * D0 + (long) c * NIN;
            (void) norm;
            for (int b = 0; b < NIN; b++)
                dst[b] = (src[b] + m->input_mean->data[b]) * m->input_scale->data[b];
        }
    }
    /* ② fc1 + bn1 + tanh */
    for (int t = 0; t < T; t++) {
        gemv(m->fc1->data, x + (long) t * D0, h + (long) t * D1, D0, D1);
        bn_apply(m->bn1w, m->bn1b, m->bn1m, m->bn1v, h + (long) t * D1, D1);
        for (int i = 0; i < D1; i++) l0[(long) t * D1 + i] = tanhf(h[(long) t * D1 + i]);
    }
    /* ③ 3 层 BiLSTM：层间输入 512（两个方向拼起来） */
    lstm_layer(m->lw[0], m->lr[0], m->lb[0], D1, T, l0, lo);
    lstm_layer(m->lw[1], m->lr[1], m->lb[1], D1, T, lo, h);   /* 注意：要拷回 lo 再用 */
    memcpy(lo, h, sizeof(float) * (long) T * D1);
    lstm_layer(m->lw[2], m->lr[2], m->lb[2], D1, T, lo, h);
    memcpy(lo, h, sizeof(float) * (long) T * D1);

    /* ④ concat(tanh 输出, lstm 输出) → fc2 → bn2 → relu */
    for (int t = 0; t < T; t++) {
        memcpy(cc + (long) t * 1024, l0 + (long) t * D1, sizeof(float) * D1);
        memcpy(cc + (long) t * 1024 + D1, lo + (long) t * D1, sizeof(float) * D1);
        gemv(m->fc2->data, cc + (long) t * 1024, o1 + (long) t * D1, 1024, D1);
        bn_apply(m->bn2w, m->bn2b, m->bn2m, m->bn2v, o1 + (long) t * D1, D1);
        for (int i = 0; i < D1; i++) if (o1[(long) t * D1 + i] < 0) o1[(long) t * D1 + i] = 0;
    }
    /* ⑤ fc3 → bn3 → *output_scale + output_mean → relu → mask */
    for (int t = 0; t < T; t++) {
        float *y = o2 + (long) t * DOUT;
        gemv(m->fc3->data, o1 + (long) t * D1, y, D1, DOUT);
        bn_apply(m->bn3w, m->bn3b, m->bn3m, m->bn3v, y, DOUT);
        for (int c = 0; c < 2; c++) {
            for (int b = 0; b < NBIN; b++) {
                int i = c * NBIN + b;
                float v = y[i] * m->output_scale->data[b] + m->output_mean->data[b];
                mask[((long) t * 2 + c) * NBIN + b] = v > 0 ? v : 0.0f;
            }
        }
    }
    free(x); free(h); free(l0); free(lo); free(cc); free(o1); free(o2);
}
