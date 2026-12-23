package com.hvuv23544.aython;

import java.io.File;
import java.util.List;

/** ls：列出目录，并在应用根目录挂一个虚拟 storage/。 */
final class CmdLs {

    private CmdLs() {}

    static int run(Shell sh, String[] a) {
        String target = null;
        int idx = 0;
        if (a.length > 0 && "-l".equals(a[0])) idx = 1;
        if (a.length > idx) target = a[idx];

        String virt = sh.asStorage(target);
        if (virt != null) return listStorage(sh, virt);

        File dir = sh.resolveInHome(target);
        if (dir == null) { sh.err(Res.s(R.string.cmdls_01)); return 1; }
        if (!dir.exists()) { sh.err(Res.s(R.string.cmdls_02) + (target == null ? "" : target)); return 1; }
        if (!dir.isDirectory()) { sh.write(sh.relPath(dir) + "\n"); return 0; }

        File[] kids = dir.listFiles();
        if (kids == null) { sh.err(Res.s(R.string.cmdls_03)); return 1; }
        java.util.Arrays.sort(kids, (x, y) -> x.getName().compareToIgnoreCase(y.getName()));

        StringBuilder sb = new StringBuilder();
        for (File f : kids) sb.append(row(f.isDirectory(), size(f), f.getName())).append('\n');
        if (sh.relPath(dir).isEmpty()) {
            sb.append(row(true, -1, "storage")).append(Res.s(R.string.cmdls_04));
        }
        if (sb.length() == 0) sb.append(Res.s(R.string.cmdls_05));
        sh.write(sb.toString());
        return 0;
    }

    private static int listStorage(Shell sh, String virt) {
        if ("storage".equals(virt)) {
            List<StorageGrants.Grant> gs = sh.grants.list();
            StringBuilder sb = new StringBuilder();
            if (gs.isEmpty()) {
                sb.append(Res.s(R.string.cmdls_06));
            } else {
                for (StorageGrants.Grant g : gs) sb.append(row(true, -1, g.name)).append('\n');
            }
            sh.write(sb.toString());
            return 0;
        }
        DocFile df = sh.grants.resolve(virt);
        if (df == null) { sh.err(Res.s(R.string.cmdls_07) + virt); return 1; }
        if (!df.dir) { sh.write(df.name + "\n"); return 0; }
        StringBuilder sb = new StringBuilder();
        for (DocFile c : df.children()) sb.append(row(c.dir, -1, c.name)).append('\n');
        if (sb.length() == 0) sb.append(Res.s(R.string.cmdls_05));
        sh.write(sb.toString());
        return 0;
    }

    static String row(boolean dir, long size, String name) {
        String type = Ansi.fg(dir ? 34 : 37, dir ? "d" : "-");
        String sz = dir ? "     -" : human(size);
        // 目录蓝、普通文件默认色、脚本绿——终端里一眼能分开
        String nm = dir ? Ansi.fg(34, name + "/")
                : (name.endsWith(".py") ? Ansi.fg(32, name) : name);
        return type + "  " + pad(sz, 7) + "  " + nm;
    }

    static String pad(String s, int n) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < n) sb.append(' ');
        return sb.toString();
    }

    static String human(long n) {
        if (n < 0) return "?";
        if (n < 1024) return n + "B";
        double v = n / 1024.0;
        String[] u = {"K", "M", "G"};
        for (String x : u) {
            if (v < 1024) return String.format(java.util.Locale.US, "%.1f%s", v, x);
            v /= 1024.0;
        }
        return String.format(java.util.Locale.US, "%.1fT", v);
    }

    private static long size(File f) {
        try { return f.isDirectory() ? -1 : f.length(); } catch (Throwable t) { return -1; }
    }
}
