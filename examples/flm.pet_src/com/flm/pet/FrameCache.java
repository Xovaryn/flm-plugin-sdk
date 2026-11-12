package com.flm.pet;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 帧图片的按需解码 + LRU 缓存。
 *
 * <h3>为什么必须"按需"（这是"帧数无限制"的前提）</h3>
 * 旧实现 {@code reloadAnimFrames()} 一次把**所有帧**解码进 {@code Bitmap[]}，
 * 20 帧 × 512×512×4B ≈ 20 MB；千绘莉那种 21 帧 1319×1826 的包直接把内存打满 → 卡顿
 * （开发日志 §6.6 因此把千绘莉素材删了）。现在只有"即将显示的那几帧"在内存里。
 *
 * <h3>为什么解码要离开 UI 线程</h3>
 * 一张 1319×1826 的 PNG 解码要 30–80 ms，放主线程就是掉帧 / 卡桌面。
 * {@link #get} 只在缓存命中时同步返回；没命中就返回 null（继续用上一帧），
 * 同时把解码丢到单线程池，解完回调 {@link Sink#onFrameReady} 让动画下一拍自己取。
 *
 * <h3>这一轮（Q1）加了什么</h3>
 * <ul>
 *   <li><b>容量可调</b>（{@link #setMaxEntries}）：预算 = min(帧数+4, 96) 是**跟着包走的**，
 *       同一个缓存对象要能改。以前容量是 final，换包就只能重建。</li>
 *   <li><b>整批预解码</b>（{@link #decodeAll}）：换包 / 落定大小 / 开始播放时，
 *       后台把**全部帧按播放顺序**排进队列，让第一轮播放不再"等一张解一张"。</li>
 *   <li><b>世代号</b>（{@link #bumpEpoch}）：换包那一刻还在排队的旧任务是纯浪费
 *       （一张 4K PNG 要几十毫秒），打一个世代号让它们在真正解码前直接放弃。</li>
 * </ul>
 */
public final class FrameCache {

    public interface Sink {
        /** 解码完成（在后台线程回调，实现方自己去 post 到 UI 线程）。 */
        void onFrameReady(String key);
    }

    private final LinkedHashMap<String, Bitmap> cache =
            new LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
                /* ★ 淘汰由 {@link #putLocked} 统一做，这里恒返回 false。
                   为什么不让 LinkedHashMap 自己裁：它在移除 eldest 时我们拿不到机会
                   减掉 bytes 计数器，两张机制并行会算出错误的内存占用。 */
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Bitmap> e) {
                    return false;
                }
            };
    private final Set<String> pending = new HashSet<String>();
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    /** 容量上限（Q1：min(帧数+4, 96)）。非 final —— 换包后要能改。 */
    private volatile int maxEntries;
    /**
     * 内存上限（字节）。**这条比张数上限更要紧**。
     *
     * <p>为什么必须按字节而不是按张数：一张位图的字节数 = 档位² × 4。
     * 512 档是 1 MB/张，1024 档是 4 MB/张 —— 同样"96 张"，一个是 96 MB、
     * 一个是 384 MB。这台机器（FLM + 系统占着）可用内存经常只剩 300 MB 上下，
     * 按张数封顶等于没封顶，24 帧的大素材包能直接把进程顶到 OOM。
     */
    private volatile long maxBytes = DEFAULT_MAX_BYTES;
    /** 当前缓存占用的字节数（受 {@link #cache} 的锁保护）。 */
    private long bytes;
    /** 默认内存上限：36 MB。512 档约合 36 张，1024 档约合 9 张。 */
    public static final long DEFAULT_MAX_BYTES = 36L * 1024 * 1024;
    /** 解码档位的最长边（Q1：跟着 size 走，夹在 256..900）。 */
    private final int maxDim;
    private volatile Sink sink;
    /** 世代号：变了之后，已经在队列里的旧解码任务直接放弃（见 decodeAll/bumpEpoch）。 */
    private volatile int epoch;

    public FrameCache(int maxEntries, int maxDim) {
        this.maxEntries = maxEntries < 2 ? 2 : maxEntries;
        this.maxDim = maxDim < 64 ? 64 : maxDim;
    }

    public void setSink(Sink s) { sink = s; }

    public int maxDim() { return maxDim; }

    /** 当前容量上限（statusJson / 排障用）。 */
    public int capacity() { return maxEntries; }

    /** 当前内存占用（字节）与上限（排障用）。 */
    public long bytes() { synchronized (cache) { return bytes; } }

    public long maxBytes() { return maxBytes; }

    public void setMaxBytes(long v) {
        maxBytes = v < 4L * 1024 * 1024 ? 4L * 1024 * 1024 : v;
        synchronized (cache) { trimLocked(); }
    }

    /** 一张位图占多少字节（recycle 过的按 0 算）。 */
    private static long sizeOf(Bitmap b) {
        if (b == null) return 0;
        try { if (b.isRecycled()) return 0; return b.getByteCount(); } catch (Throwable t) { return 0; }
    }

    /**
     * 放一张进缓存，然后按「张数 + 字节」两条上限裁到合规。**所有 put 都必须走这里**
     * （直接 {@code cache.put} 会让 bytes 计数器失真，于是内存上限形同虚设）。
     */
    private void putLocked(String key, Bitmap b) {
        Bitmap old = cache.put(key, b);
        if (old != null) bytes -= sizeOf(old);
        bytes += sizeOf(b);
        trimLocked();
    }

    /** 按 LRU 顺序裁到两条上限以内。调用方必须已经 synchronized(cache)。 */
    private void trimLocked() {
        while ((cache.size() > maxEntries || bytes > maxBytes) && cache.size() > 1) {
            Iterator<java.util.Map.Entry<String, Bitmap>> it = cache.entrySet().iterator();
            if (!it.hasNext()) break;
            Bitmap b = it.next().getValue();
            it.remove();
            bytes -= sizeOf(b);
            try { if (b != null && !b.isRecycled()) b.recycle(); } catch (Throwable t) { }
        }
        if (bytes < 0) bytes = 0;
    }

    /**
     * 改容量上限，并按新上限裁掉最久没用的那几张。
     * 为什么允许缩容时立刻裁：从 300 帧的包换到 8 帧的包，不裁就会一直占着 96 张的内存。
     */
    public void setMaxEntries(int n) {
        int v = n < 2 ? 2 : n;
        synchronized (cache) {
            maxEntries = v;
            trimLocked();
        }
    }

    /** 打一个世代号：已经在排队的解码任务下一次检查时自己放弃（换包 / 换档时用）。 */
    public void bumpEpoch() { epoch++; }

    /** 当前世代号（{@link #decodeAll} 的批次标记）。 */
    public int epochNow() { return epoch; }

    /** 缓存命中就返回；没命中返回 null 并开始后台解码。 */
    public Bitmap get(File f) {
        if (f == null) return null;
        final String key = f.getAbsolutePath();
        synchronized (cache) {
            Bitmap b = cache.get(key);
            if (b != null && !b.isRecycled()) return b;
        }
        request(f);
        return null;
    }

    /** 预取（下一拍可能要用到的帧先解出来，避免"第一轮卡一下"）。 */
    public void prefetch(File f) {
        if (f == null) return;
        synchronized (cache) {
            if (cache.containsKey(f.getAbsolutePath())) return;
        }
        request(f);
    }

    /**
     * 整批预解码：把这一批文件**按给的顺序**排进单线程队列（顺序解，Q1）。
     *
     * <p>为什么要一个"批次"而不是让调用方自己 for {@link #prefetch}：
     * ① 队列是单线程的，先排进来的先解 —— 顺序解完才能叫"就绪"；
     * ② 批次带着世代号，换包时旧批次剩下的任务会立刻放弃，不会抢新包的解码时间。
     */
    public void decodeAll(File[] files, int gen) {
        if (files == null) return;
        for (int i = 0; i < files.length; i++) {
            if (gen != epoch) return;                  /* 期间换包了：这批作废 */
            prefetch(files[i]);
        }
    }

    /** 这一帧解出来了没有（不要为此触发解码）。 */
    public boolean has(File f) {
        if (f == null) return false;
        synchronized (cache) {
            Bitmap b = cache.get(f.getAbsolutePath());
            return b != null && !b.isRecycled();
        }
    }

    private void request(final File f) {
        final String key = f.getAbsolutePath();
        synchronized (pending) {
            if (pending.contains(key)) return;
            pending.add(key);
        }
        final int myEpoch = epoch;
        try {
            pool.execute(new Runnable() {
                public void run() {
                    Bitmap b = null;
                    /* ★ 世代不匹配就什么都别干：这一张属于已经换掉的包/档位，
                       解出来也要被清掉，白烧几十毫秒 CPU 还挤占新帧的排队位置。 */
                    if (myEpoch != epoch) {
                        synchronized (pending) { pending.remove(key); }
                        return;
                    }
                    try { b = decode(f, maxDim); } catch (Throwable t) { }
                    if (myEpoch != epoch) {
                        try { if (b != null && !b.isRecycled()) b.recycle(); } catch (Throwable t) { }
                        synchronized (pending) { pending.remove(key); }
                        return;
                    }
                    synchronized (cache) {
                        if (b != null) putLocked(key, b);
                    }
                    synchronized (pending) { pending.remove(key); }
                    Sink s = sink;
                    if (s != null) {
                        try { s.onFrameReady(key); } catch (Throwable t) { }
                    }
                }
            });
        } catch (Throwable t) {
            synchronized (pending) { pending.remove(key); }
        }
    }

    public void clear() {
        synchronized (cache) {
            for (Iterator<Bitmap> it = cache.values().iterator(); it.hasNext(); ) {
                Bitmap b = it.next();
                try { if (b != null && !b.isRecycled()) b.recycle(); } catch (Throwable t) { }
            }
            cache.clear();
            bytes = 0;
        }
        synchronized (pending) { pending.clear(); }
    }

    public int size() {
        synchronized (cache) { return cache.size(); }
    }

    public int pendingCount() {
        synchronized (pending) { return pending.size(); }
    }

    public void shutdown() {
        bumpEpoch();
        clear();
        try { pool.shutdownNow(); } catch (Throwable t) { }
    }

    /**
     * 丢掉缓存索引、但**不 recycle** 位图（软重建专用）。
     *
     * <p>为什么需要：改大小时 {@code PetLayer.Unit.bmp} 还指着旧位图继续画；旧缓存
     * 1.5 秒后若走 {@link #shutdown()}，会把那些位图 recycle 掉 —— onDraw 里
     * {@code b.isRecycled()} 命中，桌宠就在 1.5 秒那一刻突然消失（新档位还没解完时更明显）。
     * 这里只清索引和字节计数，位图由 Unit 的引用续命；等新图换上去后自然被 GC 回收。
     */
    public void abandon() {
        bumpEpoch();
        synchronized (cache) {
            cache.clear();
            bytes = 0;
        }
        synchronized (pending) { pending.clear(); }
        try { pool.shutdownNow(); } catch (Throwable t) { }
    }

    /** 最长边压到 maxDim（旧实现压 512，实测足够 300px 的桌宠，也压得住内存）。 */
    static Bitmap decode(File f, int maxDim) {
        if (f == null || !f.isFile()) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int w = o.outWidth, h = o.outHeight;
        if (w <= 0 || h <= 0) return null;
        int sample = 1;
        int maxSide = Math.max(w, h);
        while (maxSide / (sample * 2) >= maxDim) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
        if (b == null) return null;
        int bs = Math.max(b.getWidth(), b.getHeight());
        if (bs > maxDim) {
            float k = maxDim / (float) bs;
            Bitmap s = Bitmap.createScaledBitmap(b,
                    Math.max(1, (int) (b.getWidth() * k)),
                    Math.max(1, (int) (b.getHeight() * k)), true);
            if (s != b) { try { b.recycle(); } catch (Throwable t) { } }
            b = s;
        }
        return b;
    }
}
