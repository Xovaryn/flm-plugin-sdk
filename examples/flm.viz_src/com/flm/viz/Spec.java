package com.flm.viz;

import java.io.File;
import java.io.RandomAccessFile;

final class Spec {

    static final int BANDS = 256;
    static final int REC_LEN = 16 + BANDS * 4;

    private final File file;
    private RandomAccessFile raf;
    private long lastSerial = -1;

    final float[] bands = new float[BANDS];
    boolean playing;

    int hookKind = -1;

    int rate;
    long serial;

    long at;

    Spec(File dataDir) {
        file = dataDir == null ? null : new File(dataDir, "viz_spec.bin");
    }

    synchronized boolean poll() {
        if (file == null) return false;
        try {
            if (raf == null) {
                if (!file.exists()) return false;
                raf = new RandomAccessFile(file, "r");
            }
            if (raf.length() < REC_LEN) return false;
            raf.seek(0);
            byte[] head = new byte[16];
            raf.readFully(head);
            if (head[0] != 'F' || head[1] != 'L' || head[2] != 'M' || head[3] != 'V') {

                return false;
            }
            long ser = u32(head, 4);
            if (ser == lastSerial) return false;

            byte[] body = new byte[BANDS * 4];
            raf.readFully(body);
            lastSerial = ser;
            serial = ser;
            at = android.os.SystemClock.elapsedRealtime();
            long fl = u32(head, 12);
            playing = (fl & 1) != 0;
            hookKind = (int) ((fl >>> 8) & 0xFF);
            rate = (int) ((fl >>> 16) & 0xFFFF);

            for (int i = 0; i < BANDS; i++) {
                int bits = (body[i * 4] & 0xFF)
                        | ((body[i * 4 + 1] & 0xFF) << 8)
                        | ((body[i * 4 + 2] & 0xFF) << 16)
                        | ((body[i * 4 + 3] & 0xFF) << 24);
                bands[i] = Float.intBitsToFloat(bits);
            }
            return true;
        } catch (Throwable t) {
            close();
            return false;
        }
    }

    private static long u32(byte[] b, int off) {
        long v = (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
        return v & 0xFFFFFFFFL;
    }

    void close() {
        if (raf != null) {
            try { raf.close(); } catch (Throwable t) { }
            raf = null;
        }
    }
}
