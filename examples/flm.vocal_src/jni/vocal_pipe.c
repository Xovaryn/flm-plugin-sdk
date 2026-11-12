/* 分离流水线：分块 STFT → UMX 掩码 → iSTFT 重叠相加 → 两个 WAV。
 * 内存只跟窗口和块大小有关，不随歌曲长度线性增长：输入信号 + 一个滑动窗口。
 *
 * 三档的差别全在 SepCfg（vocal_core.h）：
 *   快速 stride=2  网络隔帧推理，掩码在时间上线性插值 → 网络算力减半
 *   均衡 stride=1  每帧都推理，一遍
 *   精细 passes=2  在残差上再推一遍（把第一遍漏掉的人声捞回来），
 *                  合并掩码后做维纳式锐化 M²/(M²+(1-M)²)，压掉"音乐噪声"
 */
#include "vocal_core.h"

#define BLK      128          /* 一轮处理多少帧 */
#define CTX       64          /* 网络输入的左右上下文帧数 */
#define CTXBUF    (BLK + 2 * CTX)  /* 带上下文后的帧数上限 */

#define SEG      128          /* 保留给旧接口的段长（当前流程按 BLK 走） */
#define SEG_HOP   64

/* 中断钩子（见 vocal_core.h）。全局唯一：插件这边同一时刻只允许一个分离任务。 */
static SepAbortFn g_abort = NULL;
void sep_set_abort(SepAbortFn f) { g_abort = f; }

typedef struct {
    long base;                 /* acc 起点对应的全局样本号 */
    int  W;                    /* 窗口长度（样本） */
    float *acc;                /* 累加的 vovals 信号（加窗） */
    float *accw;               /* 窗口平方和，用于归一化 */
} Ola;

static void ola_init(Ola *o, int W) {
    o->W = W; o->base = 0;
    /* ★ 立体声：每个样本两个 float，所以是 W*2 */
    o->acc = (float *) calloc((long) W * 2, sizeof(float));
    o->accw = (float *) calloc((long) W * 2, sizeof(float));
}
static void ola_free(Ola *o) { free(o->acc); free(o->accw); }

/* 隔帧抽掉一半帧喂网络 */
static void gather_half(const float *src, int frames, int stride, int *outN, float *dst) {
    int nd = (frames + stride - 1) / stride;
    if (nd < 1) nd = 1;
    for (int j = 0; j < nd; j++) {
        long k = (long) j * stride;
        if (k >= frames) k = frames - 1;
        memcpy(dst + (long) j * 2 * NBIN, src + k * 2 * NBIN, sizeof(float) * 2 * NBIN);
    }
    *outN = nd;
}

SepCfg sep_cfg_for(const char *tier, float gamma) {
    SepCfg c = {HOP, 1, 0, 0.0f};
    if (tier) {
        /* 0.4.7：三档的 gamma 统一回到 1.00（模型原始掩码）。原先 fast=0.75 / fine=0.60
         * 是为了补偿"掩码被 x/std 归一化压平"那个 bug；修正归一化之后掩码本来就校准好了
         * （人声带保留 −2.5 dB、低频只漏 −15 dB），再抬只会把人声带推破。见 §18。 */
        if (!strcmp(tier, "fast")) { c.stride = 2; }
        else if (!strcmp(tier, "fine")) { c.ens = 1; }
    }
    if (gamma > 0.0f) c.gamma = gamma;   /* 用户手动值优先 */
    return c;
}

int sep_run_cfg(const Model *m, const Audio *a, const char *outV, const char *outI,
                const SepCfg *cfgIn, void (*prog)(int, void *), void *ctx) {
    SepCfg zero = {HOP, 1, 0, 0.0f};
    SepCfg cfg = cfgIn ? *cfgIn : zero;
    if (cfg.stride < 1) cfg.stride = 1;
    if (cfg.hop <= 0) cfg.hop = HOP;
    const int hop = cfg.hop;

    const long N = a->frames;
    const int  pad = NFFT / 2;
    const long padded = N + 2L * pad;
    /* 反射填充，和 torch.stft(center=True) 一致 */
    float *sig = (float *) malloc(sizeof(float) * padded * 2);
    for (long i = 0; i < padded; i++) {
        long s = i - pad;
        if (s < 0) s = -s;
        if (s >= N) s = 2 * (N - 1) - s;
        if (s < 0) s = 0;
        if (s >= N) s = N - 1;
        sig[i * 2] = a->data[s * 2];
        sig[i * 2 + 1] = a->data[s * 2 + 1];
    }
    const long T = (padded - NFFT) / hop + 1;   /* 帧数 */

    float *win = (float *) malloc(sizeof(float) * NFFT);
    for (int i = 0; i < NFFT; i++) win[i] = 0.5f - 0.5f * cosf(2.0f * (float) M_PI * i / NFFT);

    FftT fft; fft_init(&fft, NFFT);
    float *re = (float *) malloc(sizeof(float) * NFFT);
    float *im = (float *) malloc(sizeof(float) * NFFT);

    /* 当前带的复数谱 / 幅度 / 掩码：[CTXBUF][2][NBIN] */
    float *sre = (float *) malloc(sizeof(float) * (long) CTXBUF * 2 * NBIN);
    float *sim = (float *) malloc(sizeof(float) * (long) CTXBUF * 2 * NBIN);
    float *smag = (float *) malloc(sizeof(float) * (long) CTXBUF * 2 * NBIN);
    float *smsk = (float *) malloc(sizeof(float) * (long) CTXBUF * 2 * NBIN);
    /* 交给 iFFT 的那一块（块内局部坐标） */
    float *msk = (float *) malloc(sizeof(float) * (long) CTXBUF * 2 * NBIN);
    /* 快速档：隔帧抽样的输入/输出 */
    float *dmag = NULL, *dmask = NULL;
    /* 掩码置信度校正的查表：M^gamma，1024 级就够（掩码本身是软值） */
    float gtab[1024];
    if (cfg.gamma > 0.0f && cfg.gamma != 1.0f) {
        for (int i = 0; i < 1024; i++) gtab[i] = powf((float) i / 1023.0f, cfg.gamma);
    } else {
        for (int i = 0; i < 1024; i++) gtab[i] = (float) i / 1023.0f;
    }
    if (cfg.stride > 1 || cfg.ens) {
        long cap = (long) (CTXBUF / (cfg.stride > 1 ? cfg.stride : 2) + 2) * 2 * NBIN;
        dmag = (float *) malloc(sizeof(float) * cap);
        dmask = (float *) malloc(sizeof(float) * cap);
    }

    /* 累积窗口必须装得下一整块：一块 = BLK 帧 × hop 个样本，再加一个窗长的余量。
     * ★ 这里原来是 NFFT*2 = 8192，只有一整块的 1/16：块内 128 帧里只有头 8 帧落进窗口，
     *   其余全被 g>=ola.W 丢掉，刷出去的就是静音 —— 实测人声 92.8% 是静音、每 2.97 秒
     *   冒 0.19 秒，听感就是"打拍子/全是片段"。见设计文档 §18。 */
    Ola ola; ola_init(&ola, BLK * hop + 2 * NFFT);
    FILE *fv = NULL, *fi = NULL;
    long wrote = 0;

    /* 写 WAV 头（先占位，最后回填长度） */
    #define OPEN_WAV(fp, path) do {                                     \
        fp = fopen(path, "wb");                                         \
        if (!fp) return -10;                                            \
        uint8_t h[44]; memset(h, 0, 44);                                \
        memcpy(h, "RIFF", 4); memcpy(h + 8, "WAVEfmt ", 8);             \
        uint32_t fs = 16, br = 44100u * 4, dl = 0;                      \
        uint16_t pcm = 1, ch = 2, ba = 4, b16 = 16;                     \
        uint32_t sr = 44100;                                            \
        memcpy(h + 16, &fs, 4); memcpy(h + 20, &pcm, 2);                \
        memcpy(h + 22, &ch, 2); memcpy(h + 24, &sr, 4);                 \
        memcpy(h + 28, &br, 4); memcpy(h + 32, &ba, 2);                 \
        memcpy(h + 34, &b16, 2); memcpy(h + 36, "data", 4);             \
        memcpy(h + 40, &dl, 4); fwrite(h, 1, 44, fp);                   \
    } while (0)
    OPEN_WAV(fv, outV);
    OPEN_WAV(fi, outI);

    int16_t *pv = (int16_t *) malloc(sizeof(int16_t) * 8192);
    int16_t *pi = (int16_t *) malloc(sizeof(int16_t) * 8192);

    int aborted = 0;
    for (long b0 = 0; b0 < T; b0 += BLK) {
        /* 中断检查放在块边界：一块 BLK 帧 ≈ 几百毫秒的活，
           用户点取消后最多再等一块就返回（块内中断要考虑 OLA 缓冲的状态，不值得）。 */
        if (g_abort && g_abort()) { aborted = 1; break; }
        long bn = T - b0; if (bn > BLK) bn = BLK;

        /* ① 带上下文的复谱 + 幅度（以前这里先算了一遍块内谱，随后又被覆盖 —— 纯白算，已删） */
        long c0 = b0 - CTX, c1 = b0 + bn + CTX;
        if (c0 < 0) c0 = 0;
        if (c1 > T) c1 = T;
        int  cn2 = (int) (c1 - c0);
        for (long k = 0; k < cn2; k++) {
            long t = c0 + k;
            const float *src = sig + (t * hop) * 2;
            for (int c = 0; c < 2; c++) {
                for (int i = 0; i < NFFT; i++) { re[i] = src[i * 2 + c] * win[i]; im[i] = 0; }
                fft_forward(&fft, re, im);
                for (int b = 0; b < NBIN; b++) {
                    long o = ((k * 2 + c) * NBIN) + b;
                    sre[o] = re[b]; sim[o] = im[b];
                    smag[o] = sqrtf(re[b] * re[b] + im[b] * im[b]);
                }
            }
        }

        /* ② 掩码：整带一次过网络，左右各带 64 帧真实上下文（不重复帧、不靠平均）
         *    为什么这样做：BiLSTM 会把整段的状态混起来，之前用"重复边缘帧"顶上下文，
         *    结果整段掩码被压平，只在段边界留下尖峰。 */
        int nd = cn2;
        float *maskSrc = smsk;
        if (cfg.stride > 1) {
            gather_half(smag, cn2, cfg.stride, &nd, dmag);
            net_forward(m, dmag, nd, dmask, NULL);
            maskSrc = dmask;
        } else {
            net_forward(m, smag, cn2, smsk, NULL);
        }

        /* ②a2 精细档：多分辨率集成 —— 同一段音频按半速再推一遍（相当于时间分辨率减半的
         *     另一视角），把两个掩码平均。不同时间尺度上网络给的答案不完全一样，平均能压掉
         *     单次推理的抖动，实测比单遍干净。 */
        if (cfg.ens) {
            int nd2 = 0;
            gather_half(smag, cn2, 2, &nd2, dmag);
            net_forward(m, dmag, nd2, dmask, NULL);
            for (long k = 0; k < cn2; k++) {
                long j = k / 2, r = k % 2;
                long j2 = (j + 1 < nd2) ? j + 1 : j;
                float w = (float) r * 0.5f;
                const float *a0 = dmask + j * 2 * NBIN;
                const float *a1 = dmask + j2 * 2 * NBIN;
                float *d = smsk + k * 2 * NBIN;
                for (long i = 0; i < (long) 2 * NBIN; i++) {
                    float half = a0[i] * (1.0f - w) + a1[i] * w;
                    d[i] = 0.5f * (d[i] + half);
                }
            }
            maskSrc = smsk;
            nd = cn2;
        }

        /* ②a 掩码置信度校正：M^gamma。实测掩码整体偏保守（人声只剩混音的 12%），
         *    γ<1 把中间灰区往上抬，人声回收明显，代价是伴奏会多漏一点进人声。
         *    必须放在残差之前算，第二遍才知道"剩下的是不是真的人声"。 */
        if (cfg.gamma > 0.0f && cfg.gamma != 1.0f) {
            long tot = (long) nd * 2 * NBIN;
            for (long o = 0; o < tot; o++) {
                float M = maskSrc[o];
                if (M < 0) M = 0; else if (M > 1) M = 1;
                maskSrc[o] = gtab[(int) (M * 1023.0f + 0.5f)];
            }
        }

        /* ③ 取回块内那一截 */
        for (long k = 0; k < bn; k++) {
            long srcK = (b0 + k) - c0;
            float *dst = msk + k * 2 * NBIN;
            if (cfg.stride == 1) {
                memmove(dst, maskSrc + srcK * 2 * NBIN, sizeof(float) * 2 * NBIN);
            } else {
                long j = srcK / cfg.stride;
                long r = srcK % cfg.stride;
                long j2 = (j + 1 < nd) ? j + 1 : j;
                float w = (float) r / (float) cfg.stride;
                const float *a0 = maskSrc + j * 2 * NBIN;
                const float *a1 = maskSrc + j2 * 2 * NBIN;
                for (long i = 0; i < (long) 2 * NBIN; i++) dst[i] = a0[i] * (1.0f - w) + a1[i] * w;
            }
        }

        /* ④ 掩码上复数谱 → iFFT → 加窗累加到 OLA 窗口 */
        for (long k = 0; k < bn; k++) {
            long t = b0 + k;
            long off = t * hop;                    /* 该帧在 padded 里的起点 */
            long srcK = t - c0;
            for (int c = 0; c < 2; c++) {
                for (int b = 0; b < NBIN; b++) {
                    long o = ((k * 2 + c) * NBIN) + b;
                    float mk = msk[o];
                    long so = ((srcK * 2 + c) * NBIN) + b;
                    re[b] = sre[so] * mk; im[b] = sim[so] * mk;
                    if (b > 0 && b < NBIN - 1) { re[NFFT - b] = re[b]; im[NFFT - b] = -im[b]; }
                }
                fft_inverse(&fft, re, im);
                for (int i = 0; i < NFFT; i++) {
                    /* padded 坐标 → 原始信号坐标要减掉 pad，否则整段音频会平移 2048 个样本 */
                    long g = off + i - pad - ola.base; /* acc 下标 */
                    if (g < 0 || g >= ola.W) continue;
                    ola.acc[g * 2 + c] += re[i] * win[i];
                    ola.accw[g * 2 + c] += win[i] * win[i];
                }
            }
        }
        /* ⑤ 把已经完整的样本刷出去：所有帧处理到 b0+bn 时，样本 < (b0+bn)*HOP 之前都完整
         *    （帧 t 影响 [t*HOP, t*HOP+NFFT)） */
        long safe = (b0 + bn) * hop;               /* padded 坐标系里的安全点 */
        long safeSig = safe - pad;                  /* 原始信号坐标系 */
        if (safeSig > N) safeSig = N;
        long n = safeSig - wrote;
        long room = ola.base + ola.W - wrote;       /* 窗口里还能放多少 */
        if (n > room) n = room;
        while (n > 0) {
            long chunk = n > 4096 ? 4096 : n;
            for (long i = 0; i < chunk; i++) {
                long s = wrote + i;
                long g = s - ola.base;
                float w = ola.accw[g * 2];
                float inv = w > 1e-6f ? 1.0f / w : 0.0f;
                float v0 = ola.acc[g * 2] * inv;
                float v1 = ola.acc[g * 2 + 1] * inv;
                float x0 = a->data[s * 2], x1 = a->data[s * 2 + 1];
                pv[i * 2] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, v0)) * 32767.f);
                pv[i * 2 + 1] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, v1)) * 32767.f);
                pi[i * 2] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, x0 - v0)) * 32767.f);
                pi[i * 2 + 1] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, x1 - v1)) * 32767.f);
            }
            fwrite(pv, 2, chunk * 2, fv);
            fwrite(pi, 2, chunk * 2, fi);
            wrote += chunk;
            n -= chunk;
        }
        /* 一次滑窗到位（原来是每 4096 样本滑一次，白白多搬了三十几倍内存） */
        long shift = wrote - ola.base;
        if (shift > 0) {
            long keep = ola.W - shift;
            if (keep < 0) keep = 0;
            long drop = ola.W - keep;
            memmove(ola.acc,  ola.acc  + shift * 2, sizeof(float) * keep * 2);
            memmove(ola.accw, ola.accw + shift * 2, sizeof(float) * keep * 2);
            memset(ola.acc  + keep * 2, 0, sizeof(float) * drop * 2);
            memset(ola.accw + keep * 2, 0, sizeof(float) * drop * 2);
            ola.base = wrote;
        }
        if (prog) prog((int) (100.0 * (b0 + bn) / T), ctx);
    }

    /* 用户取消：把写了一半的文件删掉再走，返回码让上层区分"失败"和"取消"。
       不放任何进度/尾巴处理 —— 半首歌的 wav 比没有结果更糟（用户会当成品用）。 */
    if (aborted) {
        fclose(fv); fclose(fi);
        remove(outV); remove(outI);
        free(pv); free(pi);
        ola_free(&ola);
        free(sig); free(win); free(re); free(im);
        free(sre); free(sim); free(smag); free(smsk); free(msk);
        free(dmag); free(dmask);
        fft_free(&fft);
        return SEP_ABORTED;
    }

    /* 尾巴：把剩下的样本也写完 */
    while (wrote < N) {
        long n = N - wrote; if (n > 4096) n = 4096;
        for (long i = 0; i < n; i++) {
            long s = wrote + i;
            long g = s - ola.base;
            float v0 = 0, v1 = 0;
            if (g >= 0 && g < ola.W) {
                float w = ola.accw[g * 2];
                float inv = w > 1e-6f ? 1.0f / w : 0.0f;
                v0 = ola.acc[g * 2] * inv; v1 = ola.acc[g * 2 + 1] * inv;
            }
            float x0 = a->data[s * 2], x1 = a->data[s * 2 + 1];
            pv[i * 2] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, v0)) * 32767.f);
            pv[i * 2 + 1] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, v1)) * 32767.f);
            pi[i * 2] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, x0 - v0)) * 32767.f);
            pi[i * 2 + 1] = (int16_t) lrintf(fmaxf(-1.f, fminf(1.f, x1 - v1)) * 32767.f);
        }
        fwrite(pv, 2, n * 2, fv);
        fwrite(pi, 2, n * 2, fi);
        wrote += n;
    }

    /* 回填 RIFF/data 长度 */
    long dataBytes = wrote * 4;
    for (int pass = 0; pass < 2; pass++) {
        FILE *fp = pass ? fi : fv;
        fflush(fp);
        uint32_t dl = (uint32_t) dataBytes, riff = 36 + dl;
        fseek(fp, 4, SEEK_SET); fwrite(&riff, 4, 1, fp);
        fseek(fp, 40, SEEK_SET); fwrite(&dl, 4, 1, fp);
        fclose(fp);
    }
    free(pv); free(pi);
    ola_free(&ola);
    free(sig); free(win); free(re); free(im);
    free(sre); free(sim); free(smag); free(smsk); free(msk);
    free(dmag); free(dmask);
    fft_free(&fft);
    return 0;
}

/* 老接口：均衡档 */
int sep_run(const Model *m, const Audio *a, const char *outV, const char *outI,
            void (*prog)(int, void *), void *ctx) {
    return sep_run_cfg(m, a, outV, outI, NULL, prog, ctx);
}
