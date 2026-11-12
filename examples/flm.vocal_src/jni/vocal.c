/* JNI 门面：Java 那边只管传路径 + 收进度，重活都在 core/net/pipe 里。 */
#include "vocal_core.h"
#include <jni.h>
#include <time.h>

int  sep_run_cfg(const Model *m, const Audio *a, const char *outV, const char *outI,
                 const SepCfg *cfg, void (*prog)(int, void *), void *ctx);

/* 档位 → 参数：三档共用一份权重，差别只在算多少。
 * gamma 是"人声回收"：<1 把掩码往上抬，人声捞得更干净、伴奏里残留更少。
 * 用户在页面上手动调过就用手动值（g > 0），否则用档位默认。 */
static SepCfg cfg_of(const char *t, float g) {
    SepCfg c = {HOP, 1, 0, 0.0f};
    if (t) {
        if (!strcmp(t, "fast")) { c.stride = 2; }
        else if (!strcmp(t, "fine")) { c.ens = 1; }
    }
    if (g > 0.0f) c.gamma = g;
    return c;
}

typedef struct { Model m; int ok; char err[220]; const uint8_t *base; long len; } Handle;

static char gErr[220] = "";

/* 取消标志：Java 侧点「取消」→ Native.cancel() 置 1 → 流水线在下一个块边界退出。
   每次 run 进门前清零，跑完（无论成败）都清一次，避免上一轮的取消污染下一轮。 */
static volatile int gCancel = 0;
static int abort_cb(void) { return gCancel; }

JNIEXPORT void JNICALL Java_com_flm_vocal_Native_cancel(JNIEnv *e, jclass c) {
    (void) e; (void) c;
    gCancel = 1;
}

typedef struct { JNIEnv *e; jobject o; jmethodID m; } ProgCtx;
static void prog_cb(int pct, void *c) {
    ProgCtx *x = (ProgCtx *) c;
    if (x->m) (*x->e)->CallVoidMethod(x->e, x->o, x->m, (jint) pct);
}

static void seterr(const char *fmt, const char *a, const char *b) {
    snprintf(gErr, sizeof gErr, fmt, a ? a : "", b ? b : "");
}

JNIEXPORT jstring JNICALL Java_com_flm_vocal_Native_version(JNIEnv *e, jclass c) {
    char buf[160];
    snprintf(buf, sizeof buf, "libvocal %s · UMX umxhq · NFFT %d / HOP %d / BINS %d",
             VERSION_STR, NFFT, HOP, NBIN);
    return (*e)->NewStringUTF(e, buf);
}

JNIEXPORT jstring JNICALL Java_com_flm_vocal_Native_lastError(JNIEnv *e, jclass c) {
    return (*e)->NewStringUTF(e, gErr);
}

JNIEXPORT jlong JNICALL Java_com_flm_vocal_Native_open(JNIEnv *e, jclass c, jstring onnx) {
    const char *op = (*e)->GetStringUTFChars(e, onnx, NULL);
    Handle *h = (Handle *) calloc(1, sizeof(Handle));
    int r = model_load_onnx(&h->m, op, &h->base, &h->len);
    (*e)->ReleaseStringUTFChars(e, onnx, op);
    if (r != 0) {
        snprintf(gErr, sizeof gErr, "模型加载失败（错误码 %d）", r);
        h->ok = 0;
        snprintf(h->err, sizeof h->err, "%s", gErr);
        return (jlong) 0;
    }
    h->ok = 1;
    gErr[0] = 0;
    return (jlong) (intptr_t) h;
}

JNIEXPORT jstring JNICALL Java_com_flm_vocal_Native_cfg(JNIEnv *e, jclass c, jstring tier) {
    const char *tp = tier ? (*e)->GetStringUTFChars(e, tier, NULL) : NULL;
    SepCfg g = cfg_of(tp, 0.0f);
    char buf[96];
    if (g.ens) snprintf(buf, sizeof buf, "多分辨率集成 + 掩码校正");
    else if (g.stride > 1) snprintf(buf, sizeof buf, "隔帧推理 · 算力减半");
    else snprintf(buf, sizeof buf, "逐帧推理");
    if (tp) (*e)->ReleaseStringUTFChars(e, tier, tp);
    return (*e)->NewStringUTF(e, buf);
}

/* 档位默认的人声回收量（Java 侧拿来显示"跟随档位"时的数值） */
JNIEXPORT jfloat JNICALL Java_com_flm_vocal_Native_tierGamma(JNIEnv *e, jclass c, jstring tier) {
    const char *tp = tier ? (*e)->GetStringUTFChars(e, tier, NULL) : NULL;
    SepCfg g = cfg_of(tp, 0.0f);
    if (tp) (*e)->ReleaseStringUTFChars(e, tier, tp);
    return (jfloat) (g.gamma > 0.0f ? g.gamma : 1.0f);
}

JNIEXPORT jint JNICALL Java_com_flm_vocal_Native_run(JNIEnv *e, jclass c, jlong hh,
                                                     jstring in, jstring outV, jstring outI,
                                                     jstring tier, jfloat guser, jobject progress) {
    Handle *h = (Handle *) (intptr_t) hh;
    if (!h || !h->ok) { seterr("模型没加载成功", NULL, NULL); return -1; }
    const char *ip = (*e)->GetStringUTFChars(e, in, NULL);
    const char *vp = (*e)->GetStringUTFChars(e, outV, NULL);
    const char *xip = (*e)->GetStringUTFChars(e, outI, NULL);
    const char *tp = tier ? (*e)->GetStringUTFChars(e, tier, NULL) : NULL;

    Audio a;
    memset(&a, 0, sizeof a);
    int r = wav_read(ip, &a);
    if (r != 0) {
        (*e)->ReleaseStringUTFChars(e, in, ip);
        (*e)->ReleaseStringUTFChars(e, outV, vp);
        (*e)->ReleaseStringUTFChars(e, outI, xip);
        if (tp) (*e)->ReleaseStringUTFChars(e, tier, tp);
        seterr("读不了输入音频 %d（只接受 WAV）", NULL, NULL);
        snprintf(h->err, sizeof h->err, "%s", gErr);
        return -2;
    }

    jclass pc = NULL; jmethodID pm = NULL;
    if (progress) {
        pc = (*e)->GetObjectClass(e, progress);
        pm = (*e)->GetMethodID(e, pc, "p", "(I)V");
    }
    ProgCtx ctx = { e, progress, pm };
    SepCfg g = cfg_of(tp, (float) guser);
    gCancel = 0;
    sep_set_abort(abort_cb);
    r = sep_run_cfg(&h->m, &a, vp, xip, &g, progress ? prog_cb : NULL, &ctx);
    sep_set_abort(NULL);
    gCancel = 0;

    (*e)->ReleaseStringUTFChars(e, in, ip);
    (*e)->ReleaseStringUTFChars(e, outV, vp);
    (*e)->ReleaseStringUTFChars(e, outI, xip);
    if (tp) (*e)->ReleaseStringUTFChars(e, tier, tp);
    free(a.data);
    if (r == SEP_ABORTED) {
        snprintf(gErr, sizeof gErr, "已取消");
        snprintf(h->err, sizeof h->err, "%s", gErr);
        return -4;                       /* 取消：Java 侧回到 idle，不报错 */
    }
    if (r != 0) { seterr("分离失败 %d（写不了输出文件？）", NULL, NULL); return -3; }
    return 0;
}

JNIEXPORT void JNICALL Java_com_flm_vocal_Native_close(JNIEnv *e, jclass c, jlong hh) {
    Handle *h = (Handle *) (intptr_t) hh;
    if (!h) return;
    model_free(&h->m);
    free(h);
}

/* 自检保留：512³ matmul 吞吐，用来判断这台机器大概多久能跑完一首歌 */
JNIEXPORT jdouble JNICALL Java_com_flm_vocal_Native_bench(JNIEnv *e, jclass c, jint iters) {
    const int N = 512;
    float *A = (float *) malloc(sizeof(float) * N * N);
    float *B = (float *) malloc(sizeof(float) * N * N);
    float *C = (float *) calloc(N * N, sizeof(float));
    for (int i = 0; i < N * N; i++) { A[i] = (i % 17) * 0.01f; B[i] = (i % 13) * 0.02f; }
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    for (int it = 0; it < iters; it++)
        for (int i = 0; i < N; i++)
            for (int k = 0; k < N; k++) {
                float a = A[i * N + k];
                const float *bp = B + k * N; float *cp = C + i * N;
                for (int j = 0; j < N; j++) cp[j] += a * bp[j];
            }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    double ms = (t1.tv_sec - t0.tv_sec) * 1000.0 + (t1.tv_nsec - t0.tv_nsec) / 1e6;
    free(A); free(B); free(C);
    return ms;
}
