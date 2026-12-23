package com.hvuv23544.aython;

import java.io.File;

/**
 * rm [-f] [--app] &lt;path...&gt;
 *
 * -f      不询问，直接删
 * --app   以应用根目录为基准
 * 删除应用根（/ 或空）时永远会二次确认，即使带了 -f。
 */
final class CmdRm {

    private CmdRm() {}

    static int run(Shell sh, String[] a) {
        boolean force = false, appBase = false;
        java.util.List<String> targets = new java.util.ArrayList<>();
        for (String s : a) {
            if ("-f".equals(s)) force = true;
            else if ("--app".equals(s)) appBase = true;
            else if ("-r".equals(s) || "-rf".equals(s) || "-fr".equals(s)) force = true;
            else if ("--".equals(s)) continue;
            else targets.add(s);
        }
        if (targets.isEmpty()) {
            sh.err(Res.s(R.string.cmdrm_01));
            return 1;
        }

        int rc = 0;
        for (String t : targets) {
            if (!appBase) {
                String virt = sh.asStorage(t);
                if (virt != null) { rc |= rmSafe(sh, virt, force); continue; }
            }
            File f = appBase ? sh.resolveFromHome(t) : sh.resolveInHome(t);
            if (f == null) {
                sh.err(Res.s(R.string.cmdrm_02) + t);
                rc = 1;
                continue;
            }
            boolean isRoot = f.getAbsolutePath().equals(sh.home.getAbsolutePath());
            if (isRoot) {
                if (!sh.act.confirmBlocking(Res.s(R.string.cmdrm_03),
                        Res.s(R.string.cmdrm_04))) {
                    sh.write(Res.s(R.string.cmdrm_05));
                    rc = 1;
                    continue;
                }
                rc = wipe(sh) ? 0 : 1;
                continue;
            }
            if (!f.exists()) {
                if (!force) sh.err(Res.s(R.string.cmdrm_06) + t);
                continue;
            }
            if (!force && !sh.act.confirmBlocking(Res.s(R.string.cmdrm_07), Res.s(R.string.cmdrm_08) + sh.relPath(f) + Res.s(R.string.cmdrm_09))) {
                sh.write(Res.s(R.string.cmdrm_10) + sh.relPath(f) + "\n");
                continue;
            }
            if (delete(sh, f)) sh.write(Res.s(R.string.cmdrm_11) + sh.relPath(f) + "\n");
            else { sh.err(Res.s(R.string.cmdrm_12) + sh.relPath(f)); rc = 1; }
        }
        return rc;
    }

    /** 清空应用目录，但保留 python/（解释器本体） */
    /** 删 SAF 授权目录里的东西（目录递归） */
    private static int rmSafe(Shell sh, String virt, boolean force) {
        if ("storage".equals(virt)) { sh.err(Res.s(R.string.cmdrm_13)); return 1; }
        DocFile df = sh.grants.resolve(virt);
        if (df == null) {
            if (!force) sh.err(Res.s(R.string.cmdrm_06) + virt);
            return force ? 0 : 1;
        }
        if (!force && !sh.act.confirmBlocking(Res.s(R.string.cmdrm_07), Res.s(R.string.cmdrm_14) + virt + Res.s(R.string.cmdrm_09))) {
            sh.write(Res.s(R.string.cmdrm_10) + virt + "\n");
            return 0;
        }
        if (df.delete()) { sh.write(Res.s(R.string.cmdrm_11) + virt + "\n"); return 0; }
        sh.err(Res.s(R.string.cmdrm_15) + virt);
        return 1;
    }

    private static boolean wipe(Shell sh) {
        File[] kids = sh.home.listFiles();
        boolean ok = true;
        if (kids != null) {
            for (File k : kids) {
                if ("python".equals(k.getName())) continue;
                if (!delete(sh, k)) ok = false;
            }
        }
        sh.write(ok ? Res.s(R.string.cmdrm_16) : Res.s(R.string.cmdrm_17));
        sh.setCwd(sh.home);
        return ok;
    }

    private static boolean delete(Shell sh, File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) delete(sh, k);
        }
        return f.delete();
    }
}
