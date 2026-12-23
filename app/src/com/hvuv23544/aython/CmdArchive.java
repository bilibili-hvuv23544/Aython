package com.hvuv23544.aython;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** unzip / zip / tar 三个打包命令，全部纯 Java 实现。 */
final class CmdArchive {

    private CmdArchive() {}

    /* ---------------------------- unzip ---------------------------- */

    static int unzip(Shell sh, String[] a) {
        String zipPath = null, destPath = null;
        for (int i = 0; i < a.length; i++) {
            if ("-d".equals(a[i]) && i + 1 < a.length) destPath = a[++i];
            else if (zipPath == null) zipPath = a[i];
        }
        if (zipPath == null) { sh.err(Res.s(R.string.cmdarchive_01)); return 1; }
        File zip = sh.resolveInHome(zipPath);
        if (zip == null || !zip.exists()) { sh.err(Res.s(R.string.cmdarchive_02) + zipPath); return 1; }
        File dest = destPath == null ? sh.cwd() : sh.resolveInHome(destPath);
        if (dest == null) { sh.err(Res.s(R.string.cmdarchive_03)); return 1; }
        dest.mkdirs();

        int n = 0;
        long bytes = 0;
        try {
            ZipInputStream in = new ZipInputStream(
                    new BufferedInputStream(new FileInputStream(zip), 65536));
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = in.getNextEntry()) != null) {
                String name = e.getName().replace('\\', '/');
                if (name.contains("..")) throw new IOException(Res.s(R.string.cmdarchive_04) + name);
                File out = new File(dest, name);
                if (e.isDirectory()) {
                    out.mkdirs();
                } else {
                    File p = out.getParentFile();
                    if (p != null) p.mkdirs();
                    FileOutputStream fo = new FileOutputStream(out);
                    int r;
                    while ((r = in.read(buf)) > 0) { fo.write(buf, 0, r); bytes += r; }
                    fo.close();
                    n++;
                }
                in.closeEntry();
            }
            in.close();
        } catch (Throwable t) {
            sh.err("unzip: " + t.getMessage());
            return 1;
        }
        sh.write(Res.s(R.string.cmdarchive_05) + n + Res.s(R.string.cmdarchive_06) + CmdLs.human(bytes)
                + " → " + (sh.relPath(dest).isEmpty() ? "~" : "~/" + sh.relPath(dest)) + "\n");
        return 0;
    }

    /* ----------------------------- zip ----------------------------- */

    static int zip(Shell sh, String[] a) {
        boolean recursive = false;
        List<String> rest = new ArrayList<>();
        for (String s : a) {
            if ("-r".equals(s)) recursive = true;
            else rest.add(s);
        }
        if (rest.size() < 2) { sh.err(Res.s(R.string.cmdarchive_07)); return 1; }
        File out = sh.resolveInHome(rest.get(0));
        if (out == null) { sh.err(Res.s(R.string.cmdarchive_08)); return 1; }

        List<File> items = new ArrayList<>();
        for (int i = 1; i < rest.size(); i++) {
            File f = sh.resolveInHome(rest.get(i));
            if (f == null || !f.exists()) { sh.err(Res.s(R.string.cmdarchive_09) + rest.get(i)); return 1; }
            if (f.isDirectory() && !recursive) {
                sh.err("zip: " + rest.get(i) + Res.s(R.string.cmdarchive_10));
                return 1;
            }
            items.add(f);
        }

        int n = 0;
        long bytes = 0;
        try {
            ZipOutputStream zo = new ZipOutputStream(
                    new BufferedOutputStream(new FileOutputStream(out), 65536));
            byte[] buf = new byte[65536];
            for (File it : items) {
                long[] acc = new long[2];
                n += addToZip(zo, sh.home, it, buf, acc);
                bytes += acc[0];
            }
            zo.close();
        } catch (Throwable t) {
            sh.err("zip: " + t.getMessage());
            return 1;
        }
        sh.write(Res.s(R.string.cmdarchive_11) + n + Res.s(R.string.cmdarchive_12) + CmdLs.human(bytes) + " → " + sh.relPath(out) + "\n");
        return 0;
    }

    private static int addToZip(ZipOutputStream zo, File base, File f, byte[] buf, long[] acc)
            throws IOException {
        String name = rel(base, f) + (f.isDirectory() ? "/" : "");
        if (f.isDirectory()) {
            zo.putNextEntry(new ZipEntry(name));
            zo.closeEntry();
            int n = 0;
            File[] kids = f.listFiles();
            if (kids != null) {
                java.util.Arrays.sort(kids, (x, y) -> x.getName().compareTo(y.getName()));
                for (File k : kids) n += addToZip(zo, base, k, buf, acc);
            }
            return n;
        }
        zo.putNextEntry(new ZipEntry(name));
        FileInputStream in = new FileInputStream(f);
        int r;
        try {
            while ((r = in.read(buf)) > 0) { zo.write(buf, 0, r); acc[0] += r; }
        } finally {
            in.close();
        }
        zo.closeEntry();
        return 1;
    }

    private static String rel(File base, File f) {
        String b = base.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.startsWith(b + "/")) p = p.substring(b.length() + 1);
        return p;
    }

    /* ----------------------------- tar ----------------------------- */

    static int tar(Shell sh, String[] a) {
        boolean create = false, extract = false;
        String file = null;
        List<String> paths = new ArrayList<>();
        for (int i = 0; i < a.length; i++) {
            String s = a[i];
            if ("-c".equals(s) || "-cf".equals(s)) create = true;
            else if ("-x".equals(s) || "-xf".equals(s)) extract = true;
            else if ("-f".equals(s) && i + 1 < a.length) file = a[++i];
            else if (s.startsWith("-")) { /* 忽略 -v/-z 等 */ }
            else paths.add(s);
        }
        if (file == null) { sh.err(Res.s(R.string.cmdarchive_13)); return 1; }

        try {
            if (create) {
                File out = sh.resolveInHome(file);
                if (out == null) { sh.err(Res.s(R.string.cmdarchive_14)); return 1; }
                List<File> items = new ArrayList<>();
                if (paths.isEmpty()) items.add(sh.cwd());
                else for (String p : paths) {
                    File f = sh.resolveInHome(p);
                    if (f == null || !f.exists()) { sh.err(Res.s(R.string.cmdarchive_15) + p); return 1; }
                    items.add(f);
                }
                TarUtil.pack(sh.home, out, items.toArray(new File[0]));
                sh.write(Res.s(R.string.cmdarchive_11) + sh.relPath(out) + "\n");
                return 0;
            }
            if (extract) {
                File in = sh.resolveInHome(file);
                if (in == null || !in.exists()) { sh.err(Res.s(R.string.cmdarchive_15) + file); return 1; }
                File dest = paths.isEmpty() ? sh.cwd() : sh.resolveInHome(paths.get(0));
                if (dest == null) { sh.err(Res.s(R.string.cmdarchive_16)); return 1; }
                int n = TarUtil.unpack(in, dest);
                sh.write(Res.s(R.string.cmdarchive_17) + n + Res.s(R.string.cmdarchive_18));
                return 0;
            }
        } catch (Throwable t) {
            sh.err("tar: " + t.getMessage());
            return 1;
        }
        sh.err(Res.s(R.string.cmdarchive_13));
        return 1;
    }
}
