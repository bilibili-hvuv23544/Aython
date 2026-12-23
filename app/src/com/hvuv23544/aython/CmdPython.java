package com.hvuv23544.aython;

import java.io.File;

/** python / pip / import file */
final class CmdPython {

    private CmdPython() {}

    static int run(Shell sh, String[] a) {
        if (a.length == 0) {
            sh.err(Res.s(R.string.cmdpython_01));
            return 1;
        }
        if ("-V".equals(a[0]) || "--version".equals(a[0])) {
            sh.write("Python " + RuntimeInstaller.PY_VER + " (Aython,\n"
                    + RuntimeInstaller.abi() + ", JNI embed)\n");
            return 0;
        }
        if ("-m".equals(a[0]) && a.length > 1) {
            return runModule(sh, a[1], java.util.Arrays.copyOfRange(a, 2, a.length));
        }
        if ("-c".equals(a[0]) && a.length > 1) {
            if (!ensure(sh)) return 1;
            return AythonBridge.runCode(a[1]) == 0 ? 0 : 1;
        }
        String virt = sh.asStorage(a[0]);
        if (virt != null) return runFromStorage(sh, virt, a);

        File f = sh.resolveInHome(a[0]);
        if (f == null || !f.exists()) { sh.err(Res.s(R.string.cmdpython_02) + a[0]); return 1; }
        if (!ensure(sh)) return 1;
        String args = String.join("\u0001", java.util.Arrays.copyOfRange(a, 1, a.length));
        sh.write("");
        int rc = AythonBridge.runFile(f.getAbsolutePath(), args);
        return rc == 0 ? 0 : 1;
    }

    /**
     * 跑 storage（SAF）里的脚本。
     *
     * SAF 只给流不给路径，而 python 要的是文件系统路径 + 正确的工作目录，
     * 所以先把脚本所在目录整棵镜像到缓存，再以镜像目录为 cwd 用 runpy 起脚本
     * —— 这样 `import 旁边的模块`、读同目录的数据文件都能正常工作。
     */
    private static int runFromStorage(Shell sh, String virt, String[] a) {
        DocFile df = sh.grants.resolve(virt);
        if (df == null) { sh.err(Res.s(R.string.cmdpython_02) + virt); return 1; }
        if (df.dir) { sh.err(Res.s(R.string.cmdpython_03) + virt); return 1; }
        if (!ensure(sh)) return 1;

        String parentVirt = virt.contains("/") ? virt.substring(0, virt.lastIndexOf('/')) : "storage";
        DocFile parent = "storage".equals(parentVirt) ? null : sh.grants.resolve(parentVirt);

        File cache = new File(sh.act.getCacheDir(), "run");
        deleteTree(cache);
        File mirrorRoot = new File(cache, "m");
        //noinspection ResultOfMethodCallIgnored
        mirrorRoot.mkdirs();

        File mirrorDir = mirrorRoot;
        if (parent != null) {
            sh.write(Res.s(R.string.cmdpython_04) + parentVirt + Res.s(R.string.cmdpython_05));
            mirrorDir = mirrorInto(parent, new File(mirrorRoot, "d"), new int[]{0}, new long[]{0});
            if (mirrorDir == null) { sh.err(Res.s(R.string.cmdpython_06)); return 1; }
        } else {
            copyDoc(df, mirrorDir);
        }

        File script = new File(mirrorDir, df.name);
        if (!script.isFile()) { sh.err(Res.s(R.string.cmdpython_07) + df.name); return 1; }

        String[] rest = java.util.Arrays.copyOfRange(a, 1, a.length);
        String argv = "python\u0001" + virt;
        for (String r : rest) argv += "\u0001" + r;

        String code = "import sys, os, runpy\n"
                + "sys.argv=" + pyList(argv) + "\n"
                + "os.chdir(" + pyStr(mirrorDir.getAbsolutePath()) + ")\n"
                + "sys.path.insert(0, " + pyStr(mirrorDir.getAbsolutePath()) + ")\n"
                + "runpy.run_path(" + pyStr(script.getAbsolutePath()) + ", run_name='__main__')\n";
        try {
            return AythonBridge.runCode(code) == 0 ? 0 : 1;
        } finally {
            deleteTree(cache);
        }
    }

    private static final int MIRROR_MAX_FILES = 20000;
    private static final long MIRROR_MAX_BYTES = 256L * 1024 * 1024;
    private static final long MIRROR_SKIP_BYTES = 8L * 1024 * 1024;   // 单个大文件不镜像

    /** 递归镜像目录；返回镜像目录，超限/失败返回 null */
    private static File mirrorInto(DocFile src, File dst, int[] counter, long[] bytes) {
        //noinspection ResultOfMethodCallIgnored
        dst.mkdirs();
        for (DocFile c : src.children()) {
            if (++counter[0] > MIRROR_MAX_FILES) return null;
            File target = new File(dst, c.name);
            if (c.dir) {
                if (mirrorInto(c, target, counter, bytes) == null) return null;
            } else {
                if (c.size > MIRROR_SKIP_BYTES) continue;      // 视频之类先跳过，不阻断
                long n = copyDoc(c, dst);
                if (n < 0) continue;                            // 单个文件失败也继续
                bytes[0] += n;
                if (bytes[0] > MIRROR_MAX_BYTES) return null;
            }
        }
        return dst;
    }

    /** 把一个 SAF 文档拷到本地目录，返回字节数；失败返回 -1 */
    private static long copyDoc(DocFile df, File dstDir) {
        java.io.InputStream in = df.openInput();
        if (in == null) return -1;
        File out = new File(dstDir, df.name);
        try {
            java.io.FileOutputStream o = new java.io.FileOutputStream(out);
            byte[] buf = new byte[65536];
            long total = 0;
            int r;
            while ((r = in.read(buf)) > 0) { o.write(buf, 0, r); total += r; }
            o.flush();
            o.close();
            return total;
        } catch (Throwable t) {
            return -1;
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static int runModule(Shell sh, String module, String[] rest) {
        if (!ensure(sh)) return 1;
        String argv = "python\u0001-m\u0001" + module;
        for (String r : rest) argv += "\u0001" + r;
        String code = "import sys,runpy\n"
                + "sys.argv=" + pyList(argv) + "\n"
                + "runpy.run_module(" + pyStr(module) + ", run_name='__main__', alter_sys=True)\n";
        return AythonBridge.runCode(code) == 0 ? 0 : 1;
    }

    private static String pyStr(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private static String pyList(String tabSeparated) {
        StringBuilder sb = new StringBuilder("[");
        String[] parts = tabSeparated.split("\u0001", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(pyStr(parts[i]));
        }
        return sb.append(']').toString();
    }

    /* ------------------------------ pip ------------------------------ */

    static int pip(Shell sh, String[] a) {
        if (!ensure(sh)) return 1;
        String argv = "pip";
        for (String s : a) argv += "\u0001" + s;
        String code = "import sys,runpy\n"
                + "sys.argv=" + pyList(argv) + "\n"
                + "runpy.run_module('pip', run_name='__main__', alter_sys=True)\n";
        return AythonBridge.runCode(code) == 0 ? 0 : 1;
    }

    /* --------------------------- import file ------------------------- */

    static int importFile(Shell sh, String[] a) {
        if (a.length > 0 && !"file".equals(a[0])) {
            // 也允许 import 直接带路径
            File f = sh.resolveInHome(a[0]);
            if (f != null && f.exists()) { sh.write(Res.s(R.string.cmdpython_08) + sh.relPath(f) + "\n"); return 0; }
        }
        sh.write(Res.s(R.string.cmdpython_09));
        String path = sh.act.pickFileBlocking("*/*");
        if (path == null) { sh.err(Res.s(R.string.cmdcd_08)); return 1; }
        File f = new File(path);
        sh.write(Res.s(R.string.cmdpython_10) + f.getName() + Res.s(R.string.cmdpython_11) + f.getName() + "\n");
        return 0;
    }

    private static boolean ensure(Shell sh) {
        if (AythonBridge.loaded) return true;
        if (AythonBridge.loadError != null) {
            sh.err(Res.s(R.string.cmdpython_12) + AythonBridge.loadError);
            return false;
        }
        sh.err(Res.s(R.string.cmdpython_13));
        return false;
    }
}
