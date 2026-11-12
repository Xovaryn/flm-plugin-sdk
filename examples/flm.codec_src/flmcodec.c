/* flm.codec 的 JNI 中转层（几 KB）：
 *   插件包把 libffmpegjni.so 当"数据文件"带着 → 这里 dlopen 它（绝对路径）
 *   → 取出它导出的 Java_com_imageline_FLM_PetFFmpeg_run → 转发。
 * 为什么需要这一层：ffmpeg 那个 .so 的 JNI 符号名绑死在宿主的 PetFFmpeg 类上，
 * 插件自己的类名对不上；dlopen 后按符号名转发就与类名无关了。
 */
#include <jni.h>
#include <dlfcn.h>

typedef jint (*run_fn)(JNIEnv *, jclass, jobjectArray);

static void *g_handle = 0;
static run_fn g_run = 0;
static int g_err = 0;

/* 返回 0 = 就绪；1 = dlopen 失败；2 = 找不到符号 */
JNIEXPORT jint JNICALL
Java_com_flm_codec_Native_load(JNIEnv *env, jclass cls, jstring path) {
    if (g_run) return 0;
    const char *p = (*env)->GetStringUTFChars(env, path, 0);
    if (!p) { g_err = 3; return 3; }
    if (!g_handle) {
        g_handle = dlopen(p, RTLD_NOW | RTLD_GLOBAL);
        if (!g_handle) { (*env)->ReleaseStringUTFChars(env, path, p); g_err = 1; return 1; }
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    g_run = (run_fn) dlsym(g_handle, "Java_com_imageline_FLM_PetFFmpeg_run");
    if (!g_run) { g_err = 2; return 2; }
    return 0;
}

/* 就绪返回 0，否则回 -1 */
JNIEXPORT jint JNICALL
Java_com_flm_codec_Native_ready(JNIEnv *env, jclass cls) {
    return g_run ? 0 : -1;
}

/* 转一次：等价于 4.0.0 的 PetFFmpeg.run(argv) */
JNIEXPORT jint JNICALL
Java_com_flm_codec_Native_run(JNIEnv *env, jclass cls, jobjectArray argv) {
    if (!g_run) return -1000 - g_err;
    return g_run(env, cls, argv);
}
