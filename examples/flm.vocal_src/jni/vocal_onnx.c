/* 直接读 .onnx：只取 initializer（权重）。省掉中间格式，也让用户下的就是上游那个文件。
 * protobuf 只用 varint + length-delimited 两件事，手写足够。 */
#include "vocal_core.h"

typedef struct { const uint8_t *p; long n; } Buf;

static long vint(Buf *b, long *i) {
    long r = 0, s = 0;
    while (*i < b->n) {
        uint8_t c = b->p[(*i)++];
        r |= (long) (c & 0x7f) << s;
        if (!(c & 0x80)) break;
        s += 7;
    }
    return r;
}
/* 读一个字段头，返回 field 号；wire 类型写回 wt */
static long fhead(Buf *b, long *i, int *wt) {
    long k = vint(b, i);
    *wt = (int) (k & 7);
    return k >> 3;
}
static void skip(Buf *b, long *i, int wt) {
    if (wt == 0) vint(b, i);
    else if (wt == 1) *i += 8;
    else if (wt == 5) *i += 4;
    else if (wt == 2) { long l = vint(b, i); *i += l; }
    else *i = b->n;
}

/* TensorProto：dims(1) data_type(2) float_data(4) name(8) raw_data(9) */
static int read_tensor(Buf *b, long start, long end, const uint8_t *base, Tn *out) {
    Buf t = { b->p, end };
    long i = start;
    long rawOff = -1, rawLen = 0;
    float *fl = NULL; long nfl = 0;
    out->ndim = 0; out->name[0] = 0;
    while (i < end) {
        int wt; long f = fhead(&t, &i, &wt);
        if (f == 1) {
            if (wt == 0) { if (out->ndim < 4) out->dims[out->ndim] = (int) vint(&t, &i); out->ndim++; }
            else { long l = vint(&t, &i); long e = i + l; while (i < e) { int d = (int) vint(&t, &i); if (out->ndim < 4) out->dims[out->ndim] = d; out->ndim++; } }
        } else if (f == 2) {
            long dt = vint(&t, &i);
            if (dt != 1) return -1;            /* 只支持 float32 */
        } else if (f == 4) {
            long l = vint(&t, &i); long e = i + l;
            nfl = (e - i) / 4;
            fl = (float *) (base + i);          /* 直接指进文件，天然对齐由上层保证 */
            i = e;
        } else if (f == 8) {
            long l = vint(&t, &i);
            long cp = l < 39 ? l : 39;
            memcpy(out->name, base + i, cp); out->name[cp] = 0;
            i += l;
        } else if (f == 9) {
            rawLen = vint(&t, &i);
            rawOff = i;
            i += rawLen;
        } else skip(&t, &i, wt);
    }
    long cnt = 1;
    for (int d = 0; d < out->ndim; d++) cnt *= out->dims[d];
    out->count = cnt;
    if (rawOff >= 0 && rawLen >= cnt * 4) out->data = (float *) (base + rawOff);
    else if (fl && nfl >= cnt) out->data = fl;
    else return -2;
    return 0;
}

int model_load_onnx(Model *m, const char *path, const uint8_t **mapBase, long *mapLen) {
    memset(m, 0, sizeof(*m));
    FILE *f = fopen(path, "rb");
    if (!f) return -1;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    uint8_t *buf = (uint8_t *) malloc(sz + 16);   /* 多留一点，避免尾部越界读 */
    if (!buf || fread(buf, 1, sz, f) != (size_t) sz) { fclose(f); free(buf); return -2; }
    fclose(f);
    *mapBase = buf; *mapLen = sz;

    Buf b = { buf, sz };
    long i = 0;
    long gStart = -1, gEnd = -1;
    while (i < sz) {
        int wt; long fld = fhead(&b, &i, &wt);
        if (fld == 7 && wt == 2) { long l = vint(&b, &i); gStart = i; gEnd = i + l; i = gEnd; }
        else skip(&b, &i, wt);
    }
    if (gStart < 0) { free(buf); return -3; }

    Buf g = { buf, gEnd };
    long j = gStart;
    int n = 0;
    while (j < gEnd && n < 32) {
        int wt; long fld = fhead(&g, &j, &wt);
        if (fld == 5 && wt == 2) {
            long l = vint(&g, &j);
            if (read_tensor(&g, j, j + l, buf, &m->t[n]) == 0) n++;
            j += l;
        } else skip(&g, &j, wt);
    }
    m->n = n;
    m->blob = (float *) buf;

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
    if (!m->input_mean || !m->input_scale || !m->fc1 || !m->fc2 || !m->fc3 || !m->output_mean ||
        !m->bn1w || !m->bn2w || !m->bn3w || !m->lw[0]) return -7;
    return 0;
}
