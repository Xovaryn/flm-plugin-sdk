package com.flm.convert;

import android.widget.TextView;

import java.io.File;

/** 一个待转换文件的状态（移植自 4.0.0 的 `PetConvertPanel.FileItem`）。 */
final class Job {

    static final int WAIT = 0;
    static final int RUN = 1;
    static final int OK = 2;
    static final int ERR = 3;

    final File in;
    final String name;

    File out;
    int st = WAIT;
    String msg = "";

    /* 视图引用：列表重建时重新绑（进度圈是 Panel.Spin 自绘的，这里不需要 ProgressBar） */
    TextView statusView;

    Job(File f) {
        in = f;
        name = (f == null) ? "" : f.getName();
    }
}
