package com.hvuv23544.aython;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 手写 ZIP 写入器。
 *
 * ZipOutputStream 做不到 APK 需要的两件事：
 *   1. STORED 条目的数据区 4 字节对齐（相当于 zipalign -p 4）
 *   2. 大文件不落地成内存里的 byte[]（.so 有 20+ MB）
 * 所以这里自己写 local header / central directory。
 *
 * 纯 JDK。
 */
public final class ZipWriter {

    /** 可重复打开的输入（asset 流只能开一次，这里每次重新取） */
    public interface StreamFactory { InputStream open() throws IOException; }

    private static final class Entry {
        String name;
        int method;
        long crc, size, csize, localOffset;
        byte[] payload;
        File src;               // 非空：直接从文件流式拷
        StreamFactory stream;   // 非空：从任意输入流式拷
    }

    private final OutputStream out;
    private final List<Entry> entries = new ArrayList<>();
    private long pos = 0;

    public ZipWriter(OutputStream out) {
        this.out = out;
    }

    /* ---------------- 添加条目 ---------------- */

    public void addBytes(String name, byte[] data, boolean store) throws IOException {
        Entry e = new Entry();
        e.name = name;
        e.crc = crc(data);
        e.size = data.length;
        byte[] def = store ? null : deflate(data);
        if (def != null && def.length < data.length) {
            e.method = 8;
            e.payload = def;
        } else {
            e.method = 0;
            e.payload = data;
        }
        e.csize = e.payload.length;
        writeEntry(e);
    }

    /** 直接从文件写入；store=true 时保持原样并做 4 字节对齐 */
    public void addFile(String name, File f, boolean store) throws IOException {
        Entry e = new Entry();
        e.name = name;
        e.size = f.length();
        e.crc = crcOfFile(f);
        if (store) {
            e.method = 0;
            e.csize = e.size;
            e.src = f;
            writeEntry(e);
        } else {
            byte[] data = readAll(f, e.size);
            addBytes(name, data, false);
        }
    }

    /** 从可重复打开的流写入（.so 走这条，全程不驻留内存） */
    public void addStream(String name, StreamFactory f, boolean store) throws IOException {
        if (!store) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            InputStream in = f.open();
            try {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            } finally {
                in.close();
            }
            addBytes(name, bo.toByteArray(), false);
            return;
        }
        CRC32 c = new CRC32();
        long size = 0;
        InputStream in = f.open();
        try {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) {
                c.update(buf, 0, r);
                size += r;
            }
        } finally {
            in.close();
        }
        Entry e = new Entry();
        e.name = name;
        e.method = 0;
        e.crc = c.getValue();
        e.size = size;
        e.csize = size;
        e.stream = f;
        writeEntry(e);
    }

    private void writeEntry(Entry e) throws IOException {
        byte[] n = e.name.getBytes("UTF-8");
        e.localOffset = pos;
        long need = pos + 30 + n.length;
        int pad = (int) ((4 - (need % 4)) % 4);

        ByteArrayOutputStream h = new ByteArrayOutputStream();
        le32(h, 0x04034b50);
        le16(h, 10);
        le16(h, 0x0800);          // UTF-8 文件名
        le16(h, e.method);
        le16(h, 0);               // 时间 0
        le16(h, 0x21);            // 日期 1980-01-01
        le32(h, e.crc);
        le32(h, e.csize);
        le32(h, e.size);
        le16(h, n.length);
        le16(h, pad);             // 对齐填充放在 extra 里
        h.write(n);
        for (int i = 0; i < pad; i++) h.write(0);

        out.write(h.toByteArray());
        pos += h.size();

        if (e.src != null) {
            InputStream in = new FileInputStream(e.src);
            try {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    pos += r;
                }
            } finally {
                in.close();
            }
        } else if (e.stream != null) {
            InputStream in = e.stream.open();
            try {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    pos += r;
                }
            } finally {
                in.close();
            }
        } else {
            out.write(e.payload);
            pos += e.payload.length;
        }
        entries.add(e);
    }

    /** 写中央目录，返回 ZIP 总字节数 */
    public long finish() throws IOException {
        long cdStart = pos;
        for (Entry e : entries) {
            byte[] n = e.name.getBytes("UTF-8");
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            le32(h, 0x02014b50);
            le16(h, 0x031E);
            le16(h, 10);
            le16(h, 0x0800);
            le16(h, e.method);
            le16(h, 0);
            le16(h, 0x21);
            le32(h, e.crc);
            le32(h, e.csize);
            le32(h, e.size);
            le16(h, n.length);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0);
            le16(h, 0);
            le32(h, 0);
            le32(h, e.localOffset);
            h.write(n);
            out.write(h.toByteArray());
            pos += h.size();
        }
        long cdSize = pos - cdStart;

        ByteArrayOutputStream e = new ByteArrayOutputStream();
        le32(e, 0x06054b50);
        le16(e, 0);
        le16(e, 0);
        le16(e, entries.size());
        le16(e, entries.size());
        le32(e, (int) cdSize);
        le32(e, (int) cdStart);
        le16(e, 0);
        out.write(e.toByteArray());
        pos += e.size();
        out.flush();
        return pos;
    }

    public long centralDirOffset() { return pos; }

    /** 关底层流，吞掉异常（写失败已经由调用方报过了） */
    public void closeQuietly() {
        try { out.close(); } catch (IOException ignored) { }
    }

    /* ---------------- 工具 ---------------- */

    public static byte[] crcBytes(byte[] d) {
        CRC32 c = new CRC32();
        c.update(d);
        return new byte[]{(byte) (c.getValue() >>> 24), (byte) (c.getValue() >>> 16),
                (byte) (c.getValue() >>> 8), (byte) c.getValue()};
    }

    private static long crc(byte[] d) {
        CRC32 c = new CRC32();
        c.update(d);
        return c.getValue();
    }

    public static long crcOfFile(File f) throws IOException {
        CRC32 c = new CRC32();
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) c.update(buf, 0, r);
        } finally {
            in.close();
        }
        return c.getValue();
    }

    public static byte[] readAll(File f, long size) throws IOException {
        if (size > Integer.MAX_VALUE - 8) throw new IOException(Res.s(R.string.zipwriter_01) + f);
        byte[] d = new byte[(int) size];
        InputStream in = new FileInputStream(f);
        try {
            int off = 0;
            while (off < d.length) {
                int r = in.read(d, off, d.length - off);
                if (r < 0) break;
                off += r;
            }
            if (off != d.length) {
                byte[] t = new byte[off];
                System.arraycopy(d, 0, t, 0, off);
                return t;
            }
            return d;
        } finally {
            in.close();
        }
    }

    private static byte[] deflate(byte[] raw) {
        Deflater d = new Deflater(Deflater.BEST_COMPRESSION, true);
        d.setInput(raw);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        byte[] buf = new byte[1 << 16];
        while (!d.finished()) {
            int n = d.deflate(buf);
            o.write(buf, 0, n);
        }
        d.end();
        return o.toByteArray();
    }

    private static void le16(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
    }

    private static void le32(ByteArrayOutputStream o, long v) {
        o.write((int) (v & 0xFF));
        o.write((int) ((v >>> 8) & 0xFF));
        o.write((int) ((v >>> 16) & 0xFF));
        o.write((int) ((v >>> 24) & 0xFF));
    }
}
