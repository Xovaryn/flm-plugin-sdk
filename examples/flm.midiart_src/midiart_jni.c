/* flm.midiart 的引擎桥（JNI + 一层很薄的 C）
 *
 * 为什么需要它：插件是 dex，跑在 FLM 进程里，但**引擎是 C++**。
 * Java 层没有任何公开接口能"建一条轨道并写 1000 个音符"。
 * 而 libFLM.so 是**未 strip 的**（13253 个导出符号，带完整 RTTI），
 * 所以这里走「dlopen 已加载的库 → dlsym 符号 → 直接调」这条路：
 * 不注入、不 hook 指令、不需要 frida、不需要 root。
 *
 * 三件事：
 *   1. 找对象：StudioUI::GetAppInst() → ui；*(ui+0x189f8) → CSequencer
 *      （这条链是反汇编里现成的，CreateChannel 自己就这么走，见 0xc2f908）
 *   2. 建轨道：CTracksEditor::CreateInstrumentChannel(module) —— 通道/模块/轨道/泳道
 *      一次建好，UI 自己会刷新。手搓 CSeqChannel::CreateTrack 得到的轨道没有泳道，
 *      会和主控轨叠在同一行（坑 168）。
 *   3. 静默：CreateInstrumentChannel+0x120 会 `bl ShowPresetPicker@plt` 弹预设浏览器。
 *      调用点**全部**经过 PLT（全库 18 处，无一例外），所以改写 .got.plt 的两项就
 *      能一次全拦，不需要碰代码段（不需要 mprotect +X，不触发 SELinux execmod）。
 *      CreateInstrumentChannel 不看这个调用的返回值，换成空函数行为完全不变。
 */
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <sys/mman.h>
#include <android/log.h>

#define TAG "FlmMidiArt"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)

#ifndef RTLD_NOLOAD
#define RTLD_NOLOAD 0x00004
#endif

/* ---- 5.0.3 引擎地址（文件内的虚拟地址，运行时 + base） ---- */
#define OFF_GET_APP_INST      0xbb5f60u   /* StudioUI* StudioUI::GetAppInst() */
#define OFF_CREATE_INSTR_CH   0xc2fe98u   /* void CTracksEditor::CreateInstrumentChannel(int) */
#define OFF_SEQ_PTR_FIELD     0x189f8u    /* StudioUI + 0x189f8 = CSequencer* */
#define OFF_TRACK_CREATE_NOTE 0xb0fed0u   /* CSeqTrack::CreateNoteAndUpdateClips(double,int,double,float) */
#define OFF_RACK_APPEND       0x644994u   /* CChannelRack::AppendNewModule(int role, unsigned id) */
#define OFF_RACK_DELETE       0x644730u
#define OFF_RACK_START        0x64552cu
#define OFF_RACK_NEXT         0x645560u
#define OFF_RACK_END          0x645584u
#define OFF_RACK_PLACE        0x646988u
#define OFF_RACK_UPDATE       0x644fb0u
#define OFF_SEQ_CHAN_BY_NUM   0xb27cf0u   /* CSequencer::GetChannelByNum(int) */
#define OFF_SEQ_SAVE_UNDO     0xb2baecu
#define OFF_CH_NAME           0xafe528u   /* CSeqChannel::GetName() */

/* ShowPresetPicker 的 GOT 槽（.got.plt，vaddr 0xdd28e8..0xddd460）
 *   ＞ <StudioUI::ShowPresetPicker(int, CMobileUIControl*, function<void(const CPreset&)>)>
 *     0xb96274，PLT 0xd67cb0 → adrp/add #0xba8 → GOT 0xdd4000+0xba8
 *   ＞ <StudioUI::ShowPresetPicker(int, const CPreset&, CMobileUIControl*, function<void(CPreset)>)>
 *     0xb96444，PLT 0xd68280 → adrp/add #0xe90 → GOT 0xdd4000+0xe90
 * 两项的初值分别是 base+0xb96274 / base+0xb96444（自检里校验，不符就不动手）。 */
#define OFF_GOT_PICKER_A      0xdd4ba8u
#define OFF_GOT_PICKER_B      0xdd4e90u
#define OFF_PICKER_A          0xb96274u
#define OFF_PICKER_B          0xb96444u

/* ------------------------------------------------------------------ 缓存 */

static void    *g_lib;
static uintptr_t g_base;
static uintptr_t g_end;

static void  *(*f_getInst)(void);
static void   (*f_createInstrCh)(void *ed, int module);
static void   (*f_createNote)(void *track, double beat, int note, double len, float vel);
static void  *(*f_rackAppend)(void *rack, int role, unsigned id);
static void   (*f_rackDelete)(void *rack, void *mod);
static void  *(*f_rackStart)(void *rack);
static void  *(*f_rackNext)(void *rack, void *mod);
static void   (*f_rackEnd)(void *rack);
static void   (*f_rackPlace)(void *rack);
static void   (*f_rackUpdate)(void *rack);
static void  *(*f_chanByNum)(void *seq, int num);
static void   (*f_saveUndo)(void *seq);
static void  *(*f_chName)(void *ch);

/* 抑制器：替换 ShowPresetPicker 的空函数。参数最多 4 个指针，返回 void —— 用一个
 * 宽签名的桩顶掉，调用方不读返回值（见 0xc2ffbc，紧接着就是析构 std::function）。 */
static int g_pickerHits;
static void picker_stub(void *a, void *b, void *c, void *d)
{
    (void)a; (void)b; (void)c; (void)d;
    g_pickerHits++;
}

static uintptr_t *g_gotA, *g_gotB;
static uintptr_t g_origA, g_origB;

/* ------------------------------------------------------------------ 工具 */

static int load_lib(void)
{
    if (g_lib) return 0;
    g_lib = dlopen("libFLM.so", RTLD_NOW | RTLD_NOLOAD);
    if (!g_lib) {
        char path[512]; path[0] = 0;
        FILE *f = fopen("/proc/self/maps", "r");
        if (f) {
            char line[1024];
            while (fgets(line, sizeof line, f)) {
                if (!strstr(line, "libFLM.so")) continue;
                char *p = strchr(line, '/');
                if (!p) continue;
                snprintf(path, sizeof path, "%s", p);
                char *nl = strchr(path, '\n'); if (nl) *nl = 0;
                break;
            }
            fclose(f);
        }
        if (!path[0]) return -1;
        g_lib = dlopen(path, RTLD_NOW);
        if (!g_lib) return -2;
    }
    g_base = 0; g_end = 0;
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return -3;
    char line[1024];
    while (fgets(line, sizeof line, f)) {
        if (!strstr(line, "libFLM.so")) continue;
        uintptr_t a = 0, b = 0;
        if (sscanf(line, "%lx-%lx", &a, &b) != 2) continue;
        if (!g_base || a < g_base) g_base = a;
        if (b > g_end) g_end = b;
    }
    fclose(f);
    if (!g_base) return -4;
    return 0;
}

#define SYM(var, type, name) do { \
    *(void **)(&var) = dlsym(g_lib, name); \
    if (!var) { LOGW("缺符号 %s", name); } \
} while (0)

static int bind_syms(void)
{
    SYM(f_getInst,      "ptr", "_ZN8StudioUI10GetAppInstEv");
    SYM(f_createInstrCh, "ptr", "_ZN13CTracksEditor23CreateInstrumentChannelEi");
    SYM(f_createNote,   "ptr", "_ZN9CSeqTrack24CreateNoteAndUpdateClipsEdidf");
    SYM(f_rackAppend,   "ptr", "_ZN12CChannelRack15AppendNewModuleEij");
    SYM(f_rackDelete,   "ptr", "_ZN12CChannelRack11DeleteModuleEP12CSoundModule");
    SYM(f_rackStart,    "ptr", "_ZN12CChannelRack15StartModuleEnumEv");
    SYM(f_rackNext,     "ptr", "_ZN12CChannelRack18ContinueModuleEnumEP12CSoundModule");
    SYM(f_rackEnd,      "ptr", "_ZN12CChannelRack13EndModuleEnumEv");
    SYM(f_rackPlace,    "ptr", "_ZN12CChannelRack12PlaceModulesEv");
    SYM(f_rackUpdate,   "ptr", "_ZN12CChannelRack14UpdateControlsEv");
    SYM(f_chanByNum,    "ptr", "_ZN10CSequencer15GetChannelByNumEi");
    SYM(f_saveUndo,     "ptr", "_ZN10CSequencer8SaveUndoEv");
    SYM(f_chName,       "ptr", "_ZN11CSeqChannel7GetNameEv");
    return (f_getInst && f_createInstrCh && f_createNote) ? 0 : -1;
}

/* Itanium C++ ABI：对象首字段 vptr 指向「第一个虚函数槽」，
 * 于是 vptr[-1] = type_info*，type_info{ vptr, const char* __type_name }。 */
static const char *rtti_name(const void *obj)
{
    if (!obj) return NULL;
    uintptr_t vptr = *(const uintptr_t *)obj;
    if (!vptr || (vptr >> 48)) return NULL;
    uintptr_t ti = ((const uintptr_t *)vptr)[-1];
    if (!ti || (ti >> 48)) return NULL;
    const char *n = *(const char **)(ti + 8);
    if (!n) return NULL;
    n = (const char *)((uintptr_t)n & ~(uintptr_t)1);
    return n;
}

static int rtti_is(const void *obj, const char *name)
{
    const char *n = rtti_name(obj);
    return n && strcmp(n, name) == 0;
}

/* ------------------------------------------------------------------ 抑制器 */

static int picker_off(void)
{
    if (g_gotA) return 0;
    uintptr_t *a = (uintptr_t *)(g_base + OFF_GOT_PICKER_A);
    uintptr_t *b = (uintptr_t *)(g_base + OFF_GOT_PICKER_B);
    /* 只认「初值确实是那两个函数」的槽，别的一律不碰 —— 宁可弹窗也不能把别的调用改坏 */
    if (*a != (g_base + OFF_PICKER_A) && *a != (uintptr_t)0) return -1;
    if (*b != (g_base + OFF_PICKER_B) && *b != (uintptr_t)0) return -2;
    g_gotA = a; g_gotB = b;
    g_origA = *a; g_origB = *b;
    return 0;
}

static int picker_off_on(void)
{
    int r = picker_off();
    if (r) return r;
    uintptr_t page = (uintptr_t)g_gotA & ~(uintptr_t)(getpagesize() - 1);
    if (mprotect((void *)page, getpagesize() * 2, PROT_READ | PROT_WRITE) != 0) {
        /* 两个槽可能不在一页，退化成各改各的 */
        uintptr_t p2 = (uintptr_t)g_gotB & ~(uintptr_t)(getpagesize() - 1);
        if (mprotect((void *)page, getpagesize(), PROT_READ | PROT_WRITE) != 0) return -3;
        if (p2 != page && mprotect((void *)p2, getpagesize(), PROT_READ | PROT_WRITE) != 0) return -4;
    }
    __builtin___clear_cache((char *)g_gotA, (char *)g_gotA + 8);
    *g_gotA = (uintptr_t)&picker_stub;
    *g_gotB = (uintptr_t)&picker_stub;
    return 0;
}

static void picker_off_off(void)
{
    if (!g_gotA) return;
    if (g_origA) *g_gotA = g_origA;
    if (g_origB) *g_gotB = g_origB;
    g_gotA = g_gotB = NULL;
}

/* ------------------------------------------------------------------ 对象 */

/* StudioUI 实例。GetAppInst() 是 static（反汇编 0xbb5f60 一行 ret 到 sAppInst），
 * 但它在 FLM 完全启动前返回 0 —— 调用方必须处理 null。 */
static void *app_ui(void)
{
    if (!f_getInst) return NULL;
    void *ui = f_getInst();
    if (!ui || (uintptr_t)ui >> 48) return NULL;
    return ui;
}

static void *sequencer(void)
{
    void *ui = app_ui();
    if (!ui) return NULL;
    void *sq = *(void **)((char *)ui + OFF_SEQ_PTR_FIELD);
    if (!sq || (uintptr_t)sq >> 48) return NULL;
    if (!rtti_is(sq, "10CSequencer")) return NULL;
    return sq;
}

/* CTracksEditor：在 StudioUI 对象体里按 RTTI 认人。
 * 跨度用 0x1A000 —— 因为 +0x189f8 这个字段本身证明对象至少有这么大。 */
static void *tracks_editor(void)
{
    void *ui = app_ui();
    if (!ui) return NULL;
    char *p = (char *)ui;
    for (size_t o = 0; o < 0x1A000; o += 8) {
        void *v = *(void **)(p + o);
        if (!v || (uintptr_t)v >> 48) continue;
        if (rtti_is(v, "13CTracksEditor")) return v;
    }
    return NULL;
}

/* ------------------------------------------------------------------ 自检 */

static char g_buf[4096];

JNIEXPORT jstring JNICALL
Java_com_flm_midiart_Native_selftest(JNIEnv *env, jclass cls)
{
    char *w = g_buf;
    size_t cap = sizeof g_buf;
    int n = 0;
#define A(...) do { if ((size_t)n < cap) n += snprintf(g_buf + n, cap - n, __VA_ARGS__); } while (0)
    g_buf[0] = 0;
    int r = load_lib();
    A("{\"load\":%d", r);
    if (r) { A("}"); goto out; }
    r = bind_syms();
    A(",\"bind\":%d,\"base\":\"0x%lx\",\"size\":\"0x%lx\"", r, (unsigned long)g_base,
      (unsigned long)(g_end - g_base));
    void *ui = app_ui();
    A(",\"ui\":%s", ui ? "1" : "0");
    if (ui) A(",\"uiCls\":\"%s\"", rtti_name(ui) ? rtti_name(ui) : "?");
    void *sq = sequencer();
    A(",\"seq\":%s", sq ? "1" : "0");
    if (sq) A(",\"seqCls\":\"%s\"", rtti_name(sq) ? rtti_name(sq) : "?");
    void *ed = tracks_editor();
    A(",\"ed\":%s", ed ? "1" : "0");
    if (ed) A(",\"edCls\":\"%s\"", rtti_name(ed) ? rtti_name(ed) : "?");
    /* GOT 槽校验 */
    if (g_base) {
        uintptr_t va = *(uintptr_t *)(g_base + OFF_GOT_PICKER_A);
        uintptr_t vb = *(uintptr_t *)(g_base + OFF_GOT_PICKER_B);
        A(",\"gotA\":\"0x%lx\",\"wantA\":\"0x%lx\",\"gotB\":\"0x%lx\",\"wantB\":\"0x%lx\"",
          (unsigned long)(va - g_base), (unsigned long)OFF_PICKER_A,
          (unsigned long)(vb - g_base), (unsigned long)OFF_PICKER_B);
    }
    A("}");
#undef A
out:
    (void)w;
    return (*env)->NewStringUTF(env, g_buf);
}

/* 供 frida 侧开发期直接调（返回 JSON 的 C 字符串，不需要 JNI） */
__attribute__((visibility("default")))
const char *midiart_selftest(void)
{
    char *w = g_buf;
    size_t cap = sizeof g_buf;
    int n = 0;
    g_buf[0] = 0;
    int r = load_lib();
    snprintf(g_buf, cap, "{\"load\":%d", r); n = (int)strlen(g_buf);
    if (!r) {
        r = bind_syms();
        n += snprintf(g_buf + n, cap - n, ",\"bind\":%d,\"base\":\"0x%lx\"", r, (unsigned long)g_base);
        void *ui = app_ui();
        n += snprintf(g_buf + n, cap - n, ",\"ui\":%d", ui ? 1 : 0);
        if (ui) n += snprintf(g_buf + n, cap - n, ",\"uiCls\":\"%s\"", rtti_name(ui) ? rtti_name(ui) : "?");
        void *sq = sequencer();
        n += snprintf(g_buf + n, cap - n, ",\"seq\":%d", sq ? 1 : 0);
        if (sq) n += snprintf(g_buf + n, cap - n, ",\"seqCls\":\"%s\"", rtti_name(sq) ? rtti_name(sq) : "?");
        void *ed = tracks_editor();
        n += snprintf(g_buf + n, cap - n, ",\"ed\":%d", ed ? 1 : 0);
        if (ed) n += snprintf(g_buf + n, cap - n, ",\"edCls\":\"%s\"", rtti_name(ed) ? rtti_name(ed) : "?");
        if (g_base) {
            uintptr_t va = *(uintptr_t *)(g_base + OFF_GOT_PICKER_A);
            uintptr_t vb = *(uintptr_t *)(g_base + OFF_GOT_PICKER_B);
            n += snprintf(g_buf + n, cap - n,
                 ",\"gotA\":\"0x%lx\",\"wantA\":\"0x%lx\",\"gotB\":\"0x%lx\",\"wantB\":\"0x%lx\"",
                 (unsigned long)(va - g_base), (unsigned long)OFF_PICKER_A,
                 (unsigned long)(vb - g_base), (unsigned long)OFF_PICKER_B);
        }
    }
    n += snprintf(g_buf + n, cap - n, "}");
    (void)w;
    return g_buf;
}
