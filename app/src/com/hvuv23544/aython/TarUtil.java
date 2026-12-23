package com.hvuv23544.aython;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 纯 Java 的 ustar 打包/解包。
 * 只支持普通文件和目录，不支持符号链接/硬链接（Android 上也没多大意义）。
 */
final class TarUtil {

    private static final int BLOCK = 512;
    private static final int RECORD = BLOCK * 20;

    private TarUtil() {}

    static int pack(File base, File out, File[] items) throws IOException {
        OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 65536);
        long total = 0;
        try {
            for (File it : items) total += writeEntry(os, base, it);
            byte[] zero = new byte[BLOCK];
            os.write(zero);
            os.write(zero);
            long rem = total % RECORD;
            if (rem != 0) os.write(new byte[(int) (RECORD - rem)]);
        } finally {
            os.close();
        }
        return 0;
    }

    private static long writeEntry(OutputStream os, File base, File f) throws IOException {
        String name = rel(base, f) + (f.isDirectory() ? "/" : "");
        long written = 0;
        if (f.isDirectory()) {
            written += header(os, name, 0, true, f.lastModified());
            File[] kids = f.listFiles();
            if (kids != null) {
                java.util.Arrays.sort(kids, (x, y) -> x.getName().compareTo(y.getName()));
                for (File k : kids) written += writeEntry(os, base, k);
            }
        } else {
            written += header(os, name, f.length(), false, f.lastModified());
            InputStream in = new BufferedInputStream(new FileInputStream(f), 65536);
            try {
                byte[] buf = new byte[65536];
                int r;
                while ((r = in.read(buf)) > 0) { os.write(buf, 0, r); written += r; }
            } finally {
                in.close();
            }
            int pad = (int) ((BLOCK - (f.length() % BLOCK)) % BLOCK);
            if (pad > 0) { os.write(new byte[pad]); written += pad; }
        }
        return written;
    }

    private static String rel(File base, File f) {
        String b = base.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.startsWith(b + "/")) p = p.substring(b.length() + 1);
        return p;
    }

    private static long header(OutputStream os, String name, long size, boolean dir, long mtime)
            throws IOException {
        byte[] h = new byte[BLOCK];
        put(h, 0, 100, name);
        put(h, 100, 8, dir ? "0000755" : "0000644");
        put(h, 108, 8, "0000000");
        put(h, 116, 8, "0000000");
        put(h, 124, 12, String.format(Locale.US, "%011o", size));
        put(h, 136, 12, String.format(Locale.US, "%011o", mtime / 1000));
        for (int i = 148; i < 156; i++) h[i] = ' ';
        put(h, 156, 1, dir ? "5" : "0");
        put(h, 257, 6, "ustar");
        put(h, 263, 2, "00");
        long sum = 0;
        for (byte b : h) sum += (b & 0xFF);
        put(h, 148, 8, String.format(Locale.US, "%06o", sum) + "\0 ");
        os.write(h);
        return BLOCK;
    }

    private static void put(byte[] h, int off, int len, String s) {
        byte[] b = s.getBytes();
        System.arraycopy(b, 0, h, off, Math.min(b.length, len));
    }

    static int unpack(File tar, File dest) throws IOException {
        dest.mkdirs();
        InputStream in = new BufferedInputStream(new FileInputStream(tar), 65536);
        int count = 0;
        try {
            byte[] h = new byte[BLOCK];
            while (true) {
                if (!readFully(in, h)) break;
                if (allZero(h)) break;
                String name = str(h, 0, 100);
                long size = parseOct(h, 124, 12);
                char type = (char) h[156];
                if (type == 0) type = '0';
                name = name.replace('\\', '/');
                if (name.contains("..")) throw new IOException(Res.s(R.string.cmdarchive_04) + name);
                File out = new File(dest, name);
                if (type == '5' || name.endsWith("/")) {
                    out.mkdirs();
                } else if (type == '0') {
                    File p = out.getParentFile();
                    if (p != null) p.mkdirs();
                    OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 65536);
                    try {
                        long left = size;
                        byte[] buf = new byte[65536];
                        while (left > 0) {
                            int want = (int) Math.min(buf.length, left);
                            int r = in.read(buf, 0, want);
                            if (r <= 0) throw new IOException(Res.s(R.string.tarutil_01));
                            os.write(buf, 0, r);
                            left -= r;
                        }
                    } finally {
                        os.close();
                    }
                    count++;
                    long pad = (BLOCK - (size % BLOCK)) % BLOCK;
                    if (pad > 0) skipFully(in, pad);
                    continue;
                }
                long pad = (BLOCK - (size % BLOCK)) % BLOCK;
                if (pad > 0) skipFully(in, pad);
            }
        } finally {
            in.close();
        }
        return count;
    }

    private static boolean readFully(InputStream in, byte[] h) throws IOException {
        int off = 0;
        while (off < h.length) {
            int r = in.read(h, off, h.length - off);
            if (r < 0) return off > 0 ? false : false;
            off += r;
        }
        return true;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        while (n > 0) {
            long s = in.skip(n);
            if (s <= 0) { if (in.read() < 0) return; s = 1; }
            n -= s;
        }
    }

    private static boolean allZero(byte[] h) {
        for (byte b : h) if (b != 0) return false;
        return true;
    }

    private static String str(byte[] h, int off, int len) {
        int end = off;
        while (end < off + len && h[end] != 0) end++;
        return new String(h, off, end - off);
    }

    private static long parseOct(byte[] h, int off, int len) {
        String s = str(h, off, len).trim();
        if (s.isEmpty()) return 0;
        try { return Long.parseLong(s, 8); } catch (Throwable t) { return 0; }
    }

    static String stamp() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
    }
}
