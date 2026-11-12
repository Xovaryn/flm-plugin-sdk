/* FFT / WAV / 模型装载 / UMX 前向 —— 全部纯 C，只用 libc + libm。 */
#include "vocal_core.h"
#include <arm_neon.h>

/* ------------------------------ FFT ------------------------------ */
void fft_init(FftT *f, int n) {
    f->n = n;
    f->cos = (float *) malloc(sizeof(float) * n / 2);
    f->sin = (float *) malloc(sizeof(float) * n / 2);
    for (int i = 0; i < n / 2; i++) {
        f->cos[i] = cosf(2.0f * (float) M_PI * i / n);
        f->sin[i] = sinf(2.0f * (float) M_PI * i / n);
    }
}
void fft_free(FftT *f) { free(f->cos); free(f->sin); f->cos = f->sin = NULL; }

void fft_forward(FftT *f, float *re, float *im) {
    int n = f->n;
    /* 位反转置换 */
    for (int i = 1, j = 0; i < n; i++) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
    }
    for (int len = 2; len <= n; len <<= 1) {
        int half = len >> 1, step = n / len;
        for (int i = 0; i < n; i += len) {
            for (int k = 0; k < half; k++) {
                float wr = f->cos[k * step], wi = -f->sin[k * step];
                int a = i + k, b = a + half;
                float xr = re[b] * wr - im[b] * wi;
                float xi = re[b] * wi + im[b] * wr;
                re[b] = re[a] - xr; im[b] = im[a] - xi;
                re[a] += xr;        im[a] += xi;
            }
        }
    }
}
void fft_inverse(FftT *f, float *re, float *im) {
    int n = f->n;
    for (int i = 0; i < n; i++) im[i] = -im[i];
    fft_forward(f, re, im);
    float s = 1.0f / n;
    for (int i = 0; i < n; i++) { re[i] *= s; im[i] = -im[i] * s; }
}

/* ------------------------------ WAV ------------------------------ */
static int rd32(const uint8_t *p) { return p[0] | (p[1] << 8) | (p[2] << 16) | (p[3] << 24); }
static int rd16(const uint8_t *p) { return p[0] | (p[1] << 8); }

int wav_read(const char *path, Audio *a) {
    FILE *fp = fopen(path, "rb");
    if (!fp) return -1;
    fseek(fp, 0, SEEK_END);
    long sz = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    uint8_t *buf = (uint8_t *) malloc(sz);
    if (!buf || fread(buf, 1, sz, fp) != (size_t) sz) { fclose(fp); free(buf); return -2; }
    fclose(fp);
    if (sz < 44 || memcmp(buf, "RIFF", 4) || memcmp(buf + 8, "WAVE", 4)) { free(buf); return -3; }

    int ch = 0, bits = 0, sr = 0, fmt = 0;
    long dataOff = -1, dataLen = 0;
    for (long p = 12; p + 8 <= sz; ) {
        int len = rd32(buf + p + 4);
        if (!memcmp(buf + p, "fmt ", 4)) {
            fmt = rd16(buf + p + 8);
            ch = rd16(buf + p + 10);
            sr = rd32(buf + p + 12);
            bits = rd16(buf + p + 22);
        } else if (!memcmp(buf + p, "data", 4)) {
            dataOff = p + 8;
            dataLen = len;
            if (dataOff + dataLen > sz) dataLen = sz - dataOff;
            break;
        }
        p += 8 + len + (len & 1);
    }
    if (dataOff < 0 || ch < 1 || ch > 2 || bits == 0) { free(buf); return -4; }

    int bps = bits / 8;
    long n = dataLen / (bps * ch);
    float *tmp = (float *) malloc(sizeof(float) * n * 2);
    const uint8_t *d = buf + dataOff;
    for (long i = 0; i < n; i++) {
        float v[2] = { 0, 0 };
        for (int c = 0; c < ch; c++) {
            const uint8_t *q = d + (i * ch + c) * bps;
            float x = 0;
            if (fmt == 3 && bits == 32) { float f; memcpy(&f, q, 4); x = f; }
            else if (bits == 16) x = (int16_t) (q[0] | (q[1] << 8)) / 32768.0f;
            else if (bits == 24) { int32_t s = (q[0] | (q[1] << 8) | (q[2] << 16)); if (s & 0x800000) s -= 0x1000000; x = s / 8388608.0f; }
            else if (bits == 32) x = (int32_t) rd32(q) / 2147483648.0f;
            else if (bits == 8)  x = (q[0] - 128) / 128.0f;
            v[c] = x;
        }
        tmp[i * 2] = v[0];
        tmp[i * 2 + 1] = (ch == 2) ? v[1] : v[0];
    }
    free(buf);

    /* 重采样到 44100（线性插值；输入多为 44.1/48k，误差可忽略） */
    if (sr != 44100 && sr > 0) {
        double ratio = 44100.0 / sr;
        long on = (long) (n * ratio);
        float *out = (float *) malloc(sizeof(float) * on * 2);
        for (long i = 0; i < on; i++) {
            double sp = i / ratio;
            long i0 = (long) sp; double fr = sp - i0;
            long i1 = i0 + 1 < n ? i0 + 1 : n - 1;
            for (int c = 0; c < 2; c++)
                out[i * 2 + c] = (float) (tmp[i0 * 2 + c] * (1 - fr) + tmp[i1 * 2 + c] * fr);
        }
        free(tmp);
        tmp = out; n = on;
    }
    a->channels = 2; a->bits = 16; a->sampleRate = 44100; a->frames = n; a->data = tmp;
    return 0;
}

int wav_write16(const char *path, const float *st, long frames, int channels, int sr) {
    FILE *fp = fopen(path, "wb");
    if (!fp) return -1;
    uint32_t dataBytes = (uint32_t) (frames * channels * 2);
    uint8_t h[44];
    memcpy(h, "RIFF", 4); uint32_t riff = 36 + dataBytes; memcpy(h + 4, &riff, 4);
    memcpy(h + 8, "WAVEfmt ", 8);
    uint32_t fmtsz = 16; memcpy(h + 16, &fmtsz, 4);
    uint16_t pcm = 1; memcpy(h + 20, &pcm, 2);
    uint16_t ch16 = (uint16_t) channels; memcpy(h + 22, &ch16, 2);
    uint32_t sr32 = (uint32_t) sr; memcpy(h + 24, &sr32, 4);
    uint32_t br = sr32 * channels * 2; memcpy(h + 28, &br, 4);
    uint16_t ba = (uint16_t) (channels * 2); memcpy(h + 32, &ba, 2);
    uint16_t b16 = 16; memcpy(h + 34, &b16, 2);
    memcpy(h + 36, "data", 4); memcpy(h + 40, &dataBytes, 4);
    fwrite(h, 1, 44, fp);
    int16_t *pcmbuf = (int16_t *) malloc(sizeof(int16_t) * 4096 * channels);
    long done = 0;
    while (done < frames) {
        long n = frames - done; if (n > 4096) n = 4096;
        for (long i = 0; i < n * channels; i++) {
            float v = st[(done * channels) + i];
            if (v > 1.0f) v = 1.0f; else if (v < -1.0f) v = -1.0f;
            pcmbuf[i] = (int16_t) lrintf(v * 32767.0f);
        }
        fwrite(pcmbuf, sizeof(int16_t), n * channels, fp);
        done += n;
    }
    free(pcmbuf);
    fclose(fp);
    return 0;
}

/* ------------------------------ 模型 ------------------------------ */
Tn *model_find(Model *m, const char *name) {
    for (int i = 0; i < m->n; i++) if (!strcmp(m->t[i].name, name)) return &m->t[i];
    return NULL;
}

int model_load(Model *m, const char *idxPath, const char *binPath) {
    memset(m, 0, sizeof(*m));
    FILE *fi = fopen(idxPath, "rb");
    if (!fi) return -1;
    char magic[4];
    if (fread(magic, 1, 4, fi) != 4 || memcmp(magic, "VMD1", 4)) { fclose(fi); return -2; }
    int32_t n = 0;
    if (fread(&n, 4, 1, fi) != 1 || n <= 0 || n > 32) { fclose(fi); return -3; }
    m->n = n;
    for (int i = 0; i < n; i++) {
        Tn *t = &m->t[i];
        if (fread(t->name, 1, 40, fi) != 40) { fclose(fi); return -4; }
        t->name[39] = 0;
        if (fread(&t->ndim, 4, 1, fi) != 1) { fclose(fi); return -4; }
        if (fread(t->dims, 4, 4, fi) != 4) { fclose(fi); return -4; }
        if (fread(&t->offset, 8, 1, fi) != 1) { fclose(fi); return -4; }
        if (fread(&t->count, 8, 1, fi) != 1) { fclose(fi); return -4; }
    }
    fclose(fi);

    FILE *fb = fopen(binPath, "rb");
    if (!fb) return -5;
    fseek(fb, 0, SEEK_END);
    m->blobBytes = ftell(fb);
    fseek(fb, 0, SEEK_SET);
    m->blob = (float *) malloc(m->blobBytes);
    if (!m->blob || fread(m->blob, 1, m->blobBytes, fb) != (size_t) m->blobBytes) { fclose(fb); return -6; }
    fclose(fb);
    for (int i = 0; i < n; i++) m->t[i].data = (float *) ((char *) m->blob + m->t[i].offset);

    m->input_mean = model_find(m, "m.input_mean");
    m->input_scale = model_find(m, "m.input_scale");
    m->output_mean = model_find(m, "m.output_mean");
    m->output_scale = model_find(m, "m.output_scale");
    m->fc1 = model_find(m, "onnx::MatMul_511");
    m->fc2 = model_find(m, "onnx::MatMul_643");
    m->fc3 = model_find(m, "onnx::MatMul_644");
    m->bn1w = model_find(m, "m.bn1.weight"); m->bn1b = model_find(m, "m.bn1.bias");
    m->bn1m = model_find(m, "m.bn1.running_mean"); m->bn1v = model_find(m, "m.bn1.running_var");
    m->bn2w = model_find(m, "m.bn2.weight"); m->bn2b = model_find(m, "m.bn2.bias");
    m->bn2m = model_find(m, "m.bn2.running_mean"); m->bn2v = model_find(m, "m.bn2.running_var");
    m->bn3w = model_find(m, "m.bn3.weight"); m->bn3b = model_find(m, "m.bn3.bias");
    m->bn3m = model_find(m, "m.bn3.running_mean"); m->bn3v = model_find(m, "m.bn3.running_var");
    m->lw[0] = model_find(m, "onnx::LSTM_555"); m->lr[0] = model_find(m, "onnx::LSTM_556"); m->lb[0] = model_find(m, "onnx::LSTM_554");
    m->lw[1] = model_find(m, "onnx::LSTM_598"); m->lr[1] = model_find(m, "onnx::LSTM_599"); m->lb[1] = model_find(m, "onnx::LSTM_597");
    m->lw[2] = model_find(m, "onnx::LSTM_641"); m->lr[2] = model_find(m, "onnx::LSTM_642"); m->lb[2] = model_find(m, "onnx::LSTM_640");
    if (!m->input_mean || !m->input_scale || !m->fc1 || !m->fc2 || !m->fc3 || !m->output_mean || !m->bn1w || !m->lw[0])
        return -7;
    return 0;
}
void model_free(Model *m) { free(m->blob); m->blob = NULL; }
