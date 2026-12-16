/* ============================================================================
 * 桌宠 · 走带采样器（插件自带后端；manifest: "backend": {"file":"backend/transport.js"}）
 *
 * 一、为什么改成"读 op"而不是"挂钩子"
 *   5.0.4 那一版是插件自己去 libFLM.so 里按符号名拿 CSequencer 指针、按字段偏移读
 *   BPM(+0x330) 与播放头(+0x318)，还挂了 Start/Stop/ExecuteRenderPlan 三条钩子。
 *   这条路在 5.0.5 上没必要了：宿主的引擎桥（api.engine）已经把 211 条只读 op 摊开，
 *   其中 transport.state 就是"只读两个 double + 一个播放字节、不调任何引擎函数"，
 *   每 100 多毫秒读一次的成本可以忽略。
 *
 *   换来三件事：
 *     · 不再有"偏移写死"的病根 —— 偏移只活在宿主的 op 实现里，升级时由宿主统一维护；
 *     · 不再在渲染路径上留蹦床（旧版挂在 ExecuteRenderPlan 上）；
 *     · 拿不到数据时**能说清原因**（宿主没引擎桥 / 引擎没上电 / op 报错码），不再静默失效。
 *
 * 二、输出格式没变（小端 32 字节，读侧 com.flm.pet.Transport 不用改）
 *   0  : "FLMT"
 *   4  : u32 序号（单调递增；读侧靠它判断"有没有新记录"）
 *   8  : double bpm
 *   16 : double beat（拍）
 *   24 : u32 flags（bit0 = 在播）
 *   28 : u32 保留
 *   落点：<本插件 data 目录>/flm_transport.bin
 *
 * 三、采样节奏（把 op 调用当"贵操作"对待）
 *   在播 150ms / 空闲 700ms / 出错 3s 退避。桌宠的平滑不靠采样率：
 *   读侧 Transport.beatAt() 已经用 bpm 做线性外推，所以 150ms 一条足够。
 *
 * 四、失败语义（重要）
 *   引擎还没上电、没载工程、op 报错 —— 一律写 flags=0（"站住"），
 *   连续失败达到 MAX_FAIL 再写 bpm=0（"没有走带数据"，读侧会当成没数据）。
 *   绝不写"上一条的 bpm + 猜的播放态"，那会让桌宠在错误的位置上继续跑。
 * ========================================================================== */
exports.onAttach = function (api) {
  var TAG = '[flm.pet/transport]';

  /* 单例闸：面板「重载」会把本文件再跑一遍（packRun 先跑 backend）。
     不先收掉上一份，就会变成两条定时器同时写同一个文件：序号互相盖、读侧永远"有新记录"。
     stopAll 是函数声明（会提升），存在全局是为了让下一份能拿到上一份的闭包。 */
  try {
    if (typeof globalThis.__flmPetTransportStop === 'function') {
      try { globalThis.__flmPetTransportStop(); } catch (ePrev) { }
    }
  } catch (eG) { }

  var REC_LEN = 32;
  var TICK_PLAY = 150;        /* 在播：150ms 一条 */
  var TICK_IDLE = 700;        /* 空闲：700ms 一条（只要 BPM 变化能跟上就行） */
  /* ★ 2025-12-05：1.5s 太早 —— 引擎还没就绪时调 transport.state 会**卡住 JS 线程 3.3 秒**
     （宿主日志 engineSlow 实测 3278ms），把汉化 hook 的字体钩子从 ~1 秒推迟到 5 秒，
     结果引擎先建好字体、注入落空（真机症状：中文全空白，日志缺 stbtt#1）。
     推到 9 秒：那时引擎早起来了，一次调用几毫秒。 */
  var FIRST_DELAY = 9000;
  var FAIL_SLOW = 3000;       /* 出错退避 */
  var MAX_FAIL = 5;           /* 连续失败这么多次就不再假装有数据 */
  var LIVE_JUMP_BEATS = 1.5;  /* 两帧之间跳超过这么多拍 = 用户拖了播放头，不算"在播" */

  var S = {
    ok: false, err: '', src: 'engine',
    serial: 0, wrote: 0, calls: 0, fails: 0, lastErr: '',
    bpm: 0, beat: 0, playing: 0, jump: 0,
    at: 0, tick: 0
  };

  var timer = null;
  var timerMs = 0;
  var filePath = '';
  var lastBeat = -1;
  var lastMoveAt = 0;
  var fails = 0;

  function log(m) { try { api.panel.log(TAG + ' ' + m); } catch (e) { } }
  function nowMs() { return Date.now(); }
  function swErrSafe(e, w) { try { log(w + ' 失败：' + ((e && e.message) || e)); } catch (e2) { } }

  /* ---------------------------------------------------------------- 文件落点 */
  function dataPath() {
    try {
      var d = '';
      try { d = api.data.dir(); } catch (e0) { }
      if (!d) d = String(api.packDataDir || '');
      if (!d) d = String(api.packDir || '') + '/data';
      if (!d) return '';
      return d + '/flm_transport.bin';
    } catch (e) { return ''; }
  }

  /* 32 字节记录。DataView 默认大端，逐字段显式传小端；魔数按字节写。 */
  function writeRec(bpm, beat, flags) {
    if (!filePath) return false;
    try {
      var ab = new ArrayBuffer(REC_LEN);
      var dv = new DataView(ab);
      dv.setUint8(0, 0x46);                       /* F */
      dv.setUint8(1, 0x4C);                       /* L */
      dv.setUint8(2, 0x4D);                       /* M */
      dv.setUint8(3, 0x54);                       /* T */
      S.serial = (S.serial + 1) | 0;
      dv.setUint32(4, S.serial >>> 0, true);
      dv.setFloat64(8, bpm, true);
      dv.setFloat64(16, beat, true);
      dv.setUint32(24, flags >>> 0, true);
      dv.setUint32(28, 0, true);
      var f = new File(filePath, 'w');
      f.write(ab);
      f.flush();
      f.close();
      S.wrote++;
      S.at = nowMs();
      return true;
    } catch (e) {
      S.err = '写走带文件失败：' + ((e && e.message) || e);
      return false;
    }
  }

  /* ---------------------------------------------------------------- 读引擎 */
  function engineOk() {
    return !!(api && typeof api.engine === 'function' && typeof api.engine.value === 'function');
  }

  /* transport.state：只读 +0x330(tempo) / +0x318(song_beat) / +0x338(播放字节)，不调函数。
     回包 { tempo, beat, isPlaying|null }；失败抛带 code 的 Error（OP_NOT_FOUND / ENGINE_PATH_MISSING …）。 */
  function readState() {
    var st = api.engine.value('transport.state', {});
    if (!st || typeof st.tempo !== 'number' || typeof st.beat !== 'number') {
      throw new Error('transport.state 回包形状不对：' + JSON.stringify(st).slice(0, 120));
    }
    return st;
  }

  /* ---------------------------------------------------------------- 采样 */
  function schedule(ms) {
    S.tick = ms;
    if (timer !== null) { try { clearTimeout(timer); } catch (e) { } }
    timerMs = ms;
    timer = setTimeout(sample, ms);
  }

  function sample() {
    timer = null;
    if (!engineOk()) {
      S.err = '宿主没有引擎桥 api.engine（需要 5.0.5 移植版 M42 或更新）';
      S.playing = 0;
      schedule(FAIL_SLOW);
      return;
    }

    var st;
    try {
      st = readState();
      fails = 0; S.calls++; S.err = ''; S.lastErr = '';
    } catch (e) {
      fails++; S.fails++;
      S.lastErr = String((e && (e.code || e.message)) || e);
      S.playing = 0;
      /* 引擎没上电 / 没载工程：先"站住"，连续失败足够多再彻底归零 */
      if (fails >= MAX_FAIL) writeRec(0, 0, 0);
      else writeRec(S.bpm, S.beat, 0);
      schedule(FAIL_SLOW);
      return;
    }

    var bpm = st.tempo;
    var beat = st.beat;
    /* 换工程 / 切 BPM 的一瞬会给 0 或 NaN：收进来会污染后面所有换算（拍位变 NaN 就定格） */
    if (!(bpm > 0.5) || bpm > 1000 || !(beat >= 0) || beat > 1e9) { schedule(TICK_IDLE); return; }

    var now = nowMs();
    var ad = (lastBeat < 0) ? 0 : Math.abs(beat - lastBeat);
    var jump = (lastBeat >= 0) && ad > LIVE_JUMP_BEATS;
    var moved = (lastBeat >= 0) && ad > 1e-9 && !jump;
    lastBeat = beat;
    if (moved) lastMoveAt = now;
    if (jump) S.jump++;

    /* 播放状态：op 给的播放字节是硬事实；读不到（null）才退回"拍位在动" */
    var playing;
    if (st.isPlaying === true) playing = 1;
    else if (st.isPlaying === false) playing = 0;
    else playing = (now - lastMoveAt < 500) ? 1 : 0;

    S.ok = true;
    S.bpm = bpm;
    S.beat = beat;
    S.playing = playing;
    writeRec(bpm, beat, playing);
    schedule(playing ? TICK_PLAY : TICK_IDLE);
  }

  /* ---------------------------------------------------------------- 起停 */
  function stopAll() {
    if (timer !== null) { try { clearTimeout(timer); } catch (e) { } }
    timer = null;
    timerMs = 0;
    S.ok = false;
  }
  try { globalThis.__flmPetTransportStop = stopAll; } catch (eReg) { }

  /* 先落一条占位记录：读侧靠文件存在决定自己该看哪条路径。
     bpm=0 会被读侧的合理性检查丢掉（等于"没有数据"），所以它不制造假数据。 */
  filePath = dataPath();
  if (filePath) writeRec(0, 0, 0);
  else S.err = '拿不到插件数据目录（宿主没给 packDataDir）';

  if (!engineOk()) {
    S.err = '宿主没有引擎桥 api.engine（需要 5.0.5 移植版 M42 或更新）';
    log(S.err);
  }
  schedule(FIRST_DELAY);

  /* ---------------------------------------------------------------- 对外 */
  /* 状态 + 排障动作（pet.transport）。
     {do:'play'|'stop'} 走宿主 op（transport.play / transport.stop），**只给排障自检用**。 */
  try {
    api.op.register('pet.transport', function (args) {
      var doWhat = String((args && args.do) || '');
      if (doWhat === 'play' || doWhat === 'stop') {
        var called = false, why = '';
        try {
          if (!engineOk()) { why = '宿主没有引擎桥'; }
          else if (doWhat === 'play') { api.engine('transport.play', {}); called = true; }
          else { var r = api.engine('transport.stop', {}); called = !!(r && r.ok !== false); }
        } catch (e) { why = String((e && (e.code || e.message)) || e); }
        return { ok: called, called: doWhat, why: why, playing: S.playing, beat: S.beat, bpm: S.bpm };
      }
      return {
        ok: S.ok, src: S.src, err: S.err, lastErr: S.lastErr,
        calls: S.calls, fails: S.fails,
        serial: S.serial, wrote: S.wrote,
        bpm: S.bpm, beat: S.beat, playing: S.playing, jump: S.jump,
        ageMs: S.at ? (nowMs() - S.at) : -1, path: filePath, tick: timerMs
      };
    }, { desc: '走带采样器状态（5.0.5 版：读引擎桥 op）' });
  } catch (eR) { swErrSafe(eR, 'op.register'); }

  /* 让别的插件/调试能按名字拿到这个采样器（契约里的正规入口） */
  try {
    api.backend.register('pet.transport', {
      status: function () {
        return { ok: S.ok, src: S.src, bpm: S.bpm, beat: S.beat, playing: S.playing,
                 calls: S.calls, fails: S.fails, err: S.err };
      },
      stop: function () { stopAll(); return true; },
      restart: function () { stopAll(); fails = 0; schedule(FIRST_DELAY); return 1; }
    });
  } catch (eB) { swErrSafe(eB, 'backend.register'); }
};
