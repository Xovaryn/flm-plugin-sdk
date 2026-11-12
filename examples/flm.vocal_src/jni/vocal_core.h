/* 共享头：FFT / WAV / 模型 / LSTM 的基础设施。 */
#ifndef VOCAL_CORE_H
#define VOCAL_CORE_H
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>

#define VERSION_STR "1.0.0"
#define NFFT 4096
#define HOP  1024
#define NBIN 2049      /* n_fft/2+1 */
#define NIN  1487      /* 模型输入只吃前 1487 个 bin */
#define HID  256       /* LSTM hidden */
#define NLAY 3

typedef struct {
    int   ndim;
    int   dims[4];
    long  offset;      /* 相对 .bin 起点，字节 */
    long  count;       /* 元素数 */
    float *data;       /* 载入后指向 mmap/堆内存 */
    char  name[40];
} Tn;

typedef struct {
    float *blob;       /* umxhq.bin 全量映射 */
    long   blobBytes;
    Tn     t[32];
    int    n;
    /* 按名字找好的常用张量 */
    Tn *input_mean, *input_scale, *output_mean, *output_scale;
    Tn *fc1, *fc2, *fc3;
    Tn *bn1w, *bn1b, *bn1m, *bn1v;
    Tn *bn2w, *bn2b, *bn2m, *bn2v;
    Tn *bn3w, *bn3b, *bn3m, *bn3v;
    Tn *lw[NLAY], *lr[NLAY], *lb[NLAY];
} Model;

/* WAV */
typedef struct {
    int    channels, bits, sampleRate;
    long   frames;
    float *data;       /* 交错立体声后统一下来 */
} Audio;

int  wav_read(const char *path, Audio *a);          /* 任意 PCM → 44.1k 立体声 float */
int  wav_write16(const char *path, const float *st, long frames, int channels, int sr);

/* FFT：radix-2，NFFT 固定 */
typedef struct { float *cos, *sin; int n; } FftT;
void fft_init(FftT *f, int n);
void fft_free(FftT *f);
void fft_forward(FftT *f, float *re, float *im);     /* in-place */
void fft_inverse(FftT *f, float *re, float *im);     /* in-place，已含 1/N */

/* 模型 */
int  model_load(Model *m, const char *idxPath, const char *binPath);
int  model_load_onnx(Model *m, const char *onnxPath, const uint8_t **mapBase, long *mapLen);
Tn  *model_find(Model *m, const char *name);
void model_free(Model *m);

/* 神经网络单段前向：mag 为 [frames][2][NBIN] 交错，输出 mask 同形状 */
void net_forward(const Model *m, const float *mag, int frames, float *mask, const float *norm);

/* 分离档位参数：三档共用一份权重，差别只在算多少。
 *   hop     STFT 帧移（0 = 1024 默认；2048 = 分析和合成都省一半，实测会明显掉人声）
 *   stride  网络推理的帧步长（2 = 隔帧推理，掩码在时间上线性插值）→ 快速档
 *   ens     多分辨率集成：全速与半速各推一遍再平均 → 精细档（实测最稳）
 *   gamma   <1 时把掩码往上抬（模型整体偏保守）→ 精细档用 0.6
 * 两遍残差、维纳锐化、频带限幅都实测过，收益是零或负的，已删（见设计文档 §7.5）。 */
typedef struct { int hop, stride, ens; float gamma; } SepCfg;

int  sep_run_cfg(const Model *m, const Audio *a, const char *outV, const char *outI,
                 const SepCfg *cfg, void (*prog)(int, void *), void *ctx);

/* 外部中断：装一个钩子，它在每个块边界被调用一次，返回非 0 就中止分离
   （用户在"分离中"点了取消）。中止时 sep_run_cfg 删掉已经写了一半的两个 wav
   并返回 SEP_ABORTED，绝不留下"半首歌"的结果文件让人试听。
   传 NULL 卸载。CLI 不装钩子就永远返回 0。 */
#define SEP_ABORTED (-20)
typedef int (*SepAbortFn)(void);
void sep_set_abort(SepAbortFn f);

/* 档位 → 参数。JNI 和离线 CLI 都从这里取，避免两边参数漂移（踩过：CLI 的 fast 少了 gamma）。 */
SepCfg sep_cfg_for(const char *tier, float gamma);

#endif
