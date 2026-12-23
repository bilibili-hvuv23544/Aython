package com.hvuv23544.aython;

import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.File;

/** cd / get storage / pv app-storage 三个目录相关命令。 */
final class CmdCd {

    private CmdCd() {}

    static int run(Shell sh, String[] a) {
        String target = a.length > 0 ? a[0] : null;
        if (target == null || "-".equals(target)) { sh.setCwd(sh.home); return 0; }

        String virt = sh.asStorage(target);
        if (virt != null) {
            if ("storage".equals(virt)) {
                // cd .. 退到 storage 根，就等于回应用目录
                sh.setCwd(sh.home);
                return 0;
            }
            DocFile df = sh.grants.resolve(virt);
            if (df == null) { sh.err(Res.s(R.string.cmdcd_01) + virt + Res.s(R.string.cmdcd_02)); return 1; }
            if (!df.dir) { sh.err(Res.s(R.string.cmdcd_03) + virt); return 1; }
            sh.setCwdVirt(virt);
            return 0;
        }

        File dir = sh.resolveInHome(target);
        if (dir == null) { sh.err(Res.s(R.string.cmdcd_04)); return 1; }
        if (!dir.exists()) { sh.err(Res.s(R.string.cmdcd_05) + target); return 1; }
        if (!dir.isDirectory()) { sh.err(Res.s(R.string.cmdcd_03) + target); return 1; }
        sh.setCwd(dir);
        return 0;
    }
}

final class CmdStorage {

    private CmdStorage() {}

    static int run(Shell sh, String[] a) {
        if (a.length == 0 || !"storage".equals(a[0])) {
            sh.err(Res.s(R.string.cmdcd_06));
            return 1;
        }
        // get storage --pm：申请存储权限，把 /storage/emulated/0 直接挂进来
        if (a.length >= 2 && "--pm".equals(a[1])) return pm(sh);

        sh.write(Res.s(R.string.cmdcd_07));
        String uri = sh.act.pickTreeBlocking();
        if (uri == null) { sh.err(Res.s(R.string.cmdcd_08)); return 1; }
        String name = sh.grants.add(Uri.parse(uri));
        sh.write(Res.s(R.string.cmdcd_09) + name + "\n"
                + Res.s(R.string.cmdcd_10) + name + "\n"
                + Res.s(R.string.cmdcd_11) + name + "\n"
                + Res.s(R.string.cmdcd_12) + name + "/xxx.py\n");
        return 0;
    }

    /** 共享存储：走 Android 的存储权限，而不是 SAF 选择器 */
    private static int pm(Shell sh) {
        sh.write(Res.s(R.string.cmdcd_20));      // 正在申请存储权限…
        sh.act.requestSharedStorage((ok, name) -> {
            if (ok) {
                sh.write(Res.s(R.string.cmdcd_21) + name + "\n"
                        + Res.s(R.string.cmdcd_22) + name + "\n"
                        + Res.s(R.string.cmdcd_23) + name + "\n");
            } else {
                sh.err(Res.s(R.string.cmdcd_24));
            }
            sh.afterAsync();
        });
        return 0;
    }
}

final class CmdPv {

    private CmdPv() {}

    static int run(Shell sh, String[] a) {
        if (a.length == 0 || !"app-storage".equals(a[0])) {
            sh.err(Res.s(R.string.cmdcd_13));
            return 1;
        }
        try {
            Uri root = DocumentsContract.buildRootUri(AppFilesProvider.AUTHORITY,
                    AppFilesProvider.ROOT_ID);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(root, DocumentsContract.Root.MIME_TYPE_ITEM);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            sh.act.openUri(i);
            sh.write(Res.s(R.string.cmdcd_14) + root + "\n");
            return 0;
        } catch (Throwable t) {
            sh.err(Res.s(R.string.cmdcd_15) + t + Res.s(R.string.cmdcd_16));
            return 1;
        }
    }
}
