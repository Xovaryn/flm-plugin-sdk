/* 离线命令行：vocal_tool in.wav out_v.wav out_i.wav model.idx model.bin [fast|mid|fine] */
#include "vocal_core.h"
#include <time.h>

static void onp(int pct, void *c) { (void) c; fprintf(stderr, "\r进度 %3d%%", pct); fflush(stderr); }

static SepCfg cfg_of(const char *t, float g) {
    if (!t) return sep_cfg_for("mid", g);
    if (!strcmp(t, "fast") || !strcmp(t, "mid") || !strcmp(t, "fine")) return sep_cfg_for(t, g);
    /* 下面这些只给实测对比用，不对用户暴露 */
    if (!strcmp(t, "fastG75")) return sep_cfg_for("fast", 0.75f);
    if (!strcmp(t, "fastG6"))  return sep_cfg_for("fast", 0.60f);
    if (!strcmp(t, "g75"))     return sep_cfg_for("mid", 0.75f);
    if (!strcmp(t, "g60"))     return sep_cfg_for("mid", 0.60f);
    if (!strcmp(t, "ensG"))    return sep_cfg_for("fine", 0.75f);
    if (!strcmp(t, "ensG5"))   return sep_cfg_for("fine", 0.50f);
    SepCfg c = sep_cfg_for("mid", g);
    if (!strcmp(t, "fastH")) { c.hop = HOP * 2; }
    else if (!strcmp(t, "fast3")) { c.hop = HOP * 2; c.stride = 2; }
    else if (!strcmp(t, "ens")) { c.ens = 1; }
    return c;
}

int main(int argc, char **argv) {
    if (argc < 6) {
        fprintf(stderr, "用法：%s in.wav out_v.wav out_i.wav model.idx model.bin [fast|mid|fine] [gamma]\n", argv[0]);
        return 1;
    }
    Model m; int r;
    if (strstr(argv[5], ".onnx")) {
        const uint8_t *base = NULL; long len = 0;
        r = model_load_onnx(&m, argv[5], &base, &len);
        if (!r) fprintf(stderr, "onnx 直读 %ld 字节, %d 个张量\n", len, m.n);
    } else {
        r = model_load(&m, argv[4], argv[5]);
    }
    if (r) { fprintf(stderr, "模型加载失败 %d\n", r); return 2; }
    Audio a; memset(&a, 0, sizeof a);
    if ((r = wav_read(argv[1], &a))) { fprintf(stderr, "读 wav 失败 %d\n", r); return 3; }
    fprintf(stderr, "输入 %.1f 秒 / %ld 帧\n", a.frames / 44100.0, a.frames);

    float g = argc > 7 ? (float) atof(argv[7]) : 0.0f;
    SepCfg cfg = cfg_of(argc > 6 ? argv[6] : NULL, g);
    fprintf(stderr, "档位 %s：hop=%d stride=%d ens=%d gamma=%.2f\n",
            argc > 6 ? argv[6] : "mid", cfg.hop, cfg.stride, cfg.ens, cfg.gamma);

    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    r = sep_run_cfg(&m, &a, argv[2], argv[3], &cfg, onp, NULL);
    clock_gettime(CLOCK_MONOTONIC, &t1);
    double sec = (t1.tv_sec - t0.tv_sec) + (t1.tv_nsec - t0.tv_nsec) / 1e9;
    fprintf(stderr, "\r分离 %s，用时 %.1f 秒（音频 %.1f 秒，%.2fx 实时）\n",
            r ? "失败" : "完成", sec, a.frames / 44100.0, (a.frames / 44100.0) / sec);
    free(a.data);
    model_free(&m);
    return r;
}
