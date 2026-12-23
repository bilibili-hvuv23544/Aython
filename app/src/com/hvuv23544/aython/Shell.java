package com.hvuv23544.aython;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 命令行主循环。
 *
 * 它只做四件事：打印提示符、读一行、分发给具体命令、把历史记录攒起来。
 * 所有命令都在这个后台线程上同步执行，所以命令里可以放心地弹阻塞对话框。
 */
public class Shell {

    static final String PROMPT_USER = "aython";

    final MainActivity act;
    final File home;                // 应用私有根目录，也就是「应用目录」
    final StorageGrants grants;

    private File cwd;               // 当前目录，始终在 home 之内
    private String cwdVirt;         // 非 null 表示当前在 storage/<name>[/...] 里
    private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
    private final List<String> hist = new ArrayList<>();
    private int histPos = 0;
    private volatile boolean exited = false;
    private volatile boolean interrupted = false;

    Shell(MainActivity act) {
        this.act = act;
        this.home = act.filesDir();
        this.cwd = home;
        this.grants = new StorageGrants(act);
    }

    /* ------------------------------------------------------------------ */

    void start() {
        loadHistory();
        if (!RuntimeInstaller.ensureInterpreter(act, this::write)) {
            write(Res.s(R.string.shell_01));
        }
        banner();
        String line;
        while (!exited) {
            prompt();
            try {
                line = lines.take();
            } catch (InterruptedException e) {
                break;
            }
            if (line == null || "\u0004".equals(line)) {   // ^D
                cmdExit(new String[]{"exit"});
                break;
            }
            interrupted = false;
            if (!line.trim().isEmpty()) {
                hist.add(line);
                histPos = hist.size();
                try {
                    int rc = exec(line);
                    if (rc != 0 && rc != 127) write("");
                } catch (Throwable t) {
                    err(Res.s(R.string.shell_02) + t + "\n");
                }
            }
        }
    }

    private void banner() {
        write(Ansi.fg(36, "Aython") + "  ·  CPython " + RuntimeInstaller.PY_VER + " / " + RuntimeInstaller.abi()
                + Res.s(R.string.shell_03));
    }

    void submitRaw(String line) {
        if (line == null) {
            lines.offer("\u0004");
            return;
        }
        lines.offer(line);
    }

    String history(int dir) {
        if (hist.isEmpty()) return null;
        histPos += dir;
        if (histPos < 0) histPos = 0;
        if (histPos > hist.size()) histPos = hist.size();
        return histPos == hist.size() ? "" : hist.get(histPos);
    }

    void interrupt() {
        interrupted = true;
    }

    boolean interrupted() { return interrupted; }

    void setExited() { exited = true; }

    /* ------------------------------------------------------------------ */
    /* 输出                                                                */
    /* ------------------------------------------------------------------ */

    void write(String s) {
        if (s == null || s.isEmpty()) return;
        if (redirectBuf != null) { redirectBuf.append(s); return; }
        act.write(s);
    }

    private StringBuilder redirectBuf;
    private DocFile redirectDoc;
    private File redirectFile;
    private boolean redirectAppend;

    /** 把后续输出重定向到 SAF 文档（storage 里的 > / >>） */
    void redirectToSafe(DocFile df, boolean append) {
        redirectBuf = new StringBuilder();
        redirectDoc = df;
        redirectFile = null;
        redirectAppend = append;
    }

    /** 把后续输出重定向到文件（bash 的 > / >>） */
    void redirectTo(File f, boolean append) {
        redirectBuf = new StringBuilder();
        redirectFile = f;
        redirectAppend = append;
    }

    void endRedirect() {
        if (redirectBuf == null) return;
        if (redirectDoc != null) {
            java.io.OutputStream o = redirectDoc.openOutput(redirectAppend);
            if (o != null) {
                try {
                    o.write(redirectBuf.toString().getBytes("UTF-8"));
                    o.flush();
                    o.close();
                } catch (Throwable ignored) {
                }
            }
            redirectBuf = null;
            redirectDoc = null;
            return;
        }
        try {
            File parent = redirectFile.getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream o = new FileOutputStream(redirectFile, redirectAppend);
            o.write(redirectBuf.toString().getBytes("UTF-8"));
            o.flush();
            o.close();
        } catch (Throwable ignored) {
        }
        redirectBuf = null;
        redirectFile = null;
        redirectDoc = null;
    }

    boolean redirecting() { return redirectBuf != null; }

    void err(String s) {
        // 错误一律红色；末尾补换行由 Ansi 之外的逻辑保证
        String body = s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
        act.write(Ansi.fg(31, body) + "\n");
    }

    /** 异步命令（比如等权限对话框）结束后收尾：补一个提示符，让用户能接着敲 */
    void afterAsync() {
        prompt();
    }

    private void prompt() {
        act.write(Ansi.fg(36, PROMPT_USER) + ":" + Ansi.fg(34, cwdDisplay()) + "$ ");
    }

    /* ------------------------------------------------------------------ */
    /* 路径                                                                */
    /* ------------------------------------------------------------------ */

    File cwd() { return cwd; }

    void setCwd(File f) { if (f != null) { cwd = f; cwdVirt = null; } }

    /** 进入 SAF 授权目录；cwd 同时复位到 home，本地命令不会跑偏 */
    void setCwdVirt(String virt) {
        cwdVirt = virt == null ? null : normalize(virt);
        cwd = home;
    }

    String cwdVirt() { return cwdVirt; }

    String cwdDisplay() {
        if (cwdVirt != null) return "~/" + cwdVirt;
        String rel = relPath(cwd);
        return rel.isEmpty() ? "~" : "~/" + rel;
    }

    /**
     * 把参数解析成虚拟 storage 路径。
     * null 参数表示「当前目录」——在 storage 里就是当前那个授权目录。
     * 返回 null 表示这是本地路径（应用目录内）。
     */
    String asStorage(String arg) {
        if (arg == null) return cwdVirt;
        String a = arg.startsWith("/") ? arg.substring(1) : arg;
        if ("storage".equals(a) || a.startsWith("storage/")) return normalize(a);
        if (cwdVirt != null && !a.startsWith("~")) return normalize(cwdVirt + "/" + a);
        return null;
    }

    /** 以应用根目录为基准解析（rm --app 用） */
    File resolveFromHome(String arg) {
        if (arg == null) return null;
        String a = arg;
        if (a.startsWith("~")) a = a.substring(1);
        while (a.startsWith("/")) a = a.substring(1);
        return resolveInHome(a.isEmpty() ? "/" : "/" + a);
    }

    String relPath(File f) {
        String root = home.getAbsolutePath();
        String p = f.getAbsolutePath();
        if (p.equals(root)) return "";
        if (p.startsWith(root + "/")) return p.substring(root.length() + 1);
        return p;
    }

    /** 把用户给的路径解析成 home 内的 File；不在 home 内则返回 null */
    File resolveInHome(String arg) {
        if (arg == null || arg.isEmpty() || "~".equals(arg)) return cwd;
        File base;
        if (arg.startsWith("/")) {
            base = new File(home, arg.startsWith("/") ? arg.substring(1) : arg);
        } else if (arg.startsWith("~")) {
            base = new File(home, arg.substring(1).replaceFirst("^/", ""));
        } else {
            base = new File(cwd, arg);
        }
        try {
            base = base.getCanonicalFile();
        } catch (IOException e) {
            return null;
        }
        String root = home.getAbsolutePath();
        String p = base.getAbsolutePath();
        if (p.equals(root) || p.startsWith(root + "/")) return base;
        return null;
    }

    /**
     * 虚拟 storage 路径：storage 或 storage/&lt;授权名&gt;[/...]。
     * 不是 storage 相关路径就返回 null。它不对应任何真实文件，专给 ls 用。
     */
    static String asStoragePath(String arg) {
        if (arg == null) return null;
        String a = arg.startsWith("/") ? arg.substring(1) : arg;
        a = normalize(a);
        if (a.equals("storage") || a.startsWith("storage/")) return a;
        return null;
    }

    static String normalize(String p) {
        List<String> out = new ArrayList<>();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
            } else out.add(seg);
        }
        return String.join("/", out);
    }

    /* ------------------------------------------------------------------ */
    /* 分发                                                                */
    /* ------------------------------------------------------------------ */

    int exec(String line) throws Exception {
        String[] a = split(line);
        if (a.length == 0) return 0;
        String cmd = a[0];
        String[] rest = new String[a.length - 1];
        System.arraycopy(a, 1, rest, 0, rest.length);

        switch (cmd) {
            case "ls":      return CmdLs.run(this, rest);
            case "cd":      return CmdCd.run(this, rest);
            case "get":     return CmdStorage.run(this, rest);
            case "pv":      return CmdPv.run(this, rest);
            case "rm":      return CmdRm.run(this, rest);
            case "exit":    return cmdExit(rest);
            case "unzip":   return CmdArchive.unzip(this, rest);
            case "zip":     return CmdArchive.zip(this, rest);
            case "tar":     return CmdArchive.tar(this, rest);
            case "file":    return CmdFile.run(this, rest);
            case "bash":    return CmdBash.run(this, rest);
            case "ffmpeg":  return CmdMedia.ffmpeg(this, rest);
            case "ffplay":  return CmdMedia.ffplay(this, rest);
            case "python":
            case "python3": return CmdPython.run(this, rest);
            case "pip":
            case "pip3":    return CmdPython.pip(this, rest);
            case "import":  return CmdPython.importFile(this, rest);
            case "coder":   return CmdCoder.run(this, rest);
            case "soft":
            case "softwrap": return cmdSoftWrap(rest);
            case "help":    return cmdHelp();
            case "clear":   act.clearTerm(); return 0;
            default:        return CmdBash.fallback(this, cmd, rest);
        }
    }

    private int cmdExit(String[] a) {
        saveHistory();
        write(Res.s(R.string.shell_04) + new File(home, ".history").getAbsolutePath() + "\n");
        setExited();
        act.runOnUiThread(() -> {
            act.getWindow().getDecorView().postDelayed(() -> act.finishAndRemoveTask(), 350);
        });
        return 0;
    }

    private int cmdSoftWrap(String[] a) {
        String arg = a.length == 0 ? "" : a[a.length - 1];
        boolean on;
        if ("-on".equals(arg) || "on".equals(arg)) on = true;
        else if ("-off".equals(arg) || "off".equals(arg)) on = false;
        else if (arg.isEmpty()) {
            write("soft wrap " + (act.softWrapOn() ? "-on" : "-off") + "\n");
            return 0;
        } else {
            write(Res.s(R.string.shell_05));
            return 2;
        }
        act.setSoftWrap(on);
        write("soft wrap " + (on ? "-on" : "-off") + Res.s(R.string.shell_06) + (on ? Res.s(R.string.shell_07) : Res.s(R.string.shell_08))
                + (on ? "" : Res.s(R.string.shell_09)) + "\n");
        return 0;
    }

    private int cmdHelp() {
        write(Res.s(R.string.shell_10)
                + Res.s(R.string.shell_11)
                + Res.s(R.string.shell_12)
                + Res.s(R.string.shell_12b)
                + Res.s(R.string.shell_13)
                + Res.s(R.string.shell_14)
                + "unzip <zip> [-d dir] | zip [-r] <out.zip> <path...> | tar -c|-x -f <tar> [path...]\n"
                + Res.s(R.string.shell_15)
                + Res.s(R.string.shell_16)
                + "python [script.py] [args] | pip <...>\n"
                + Res.s(R.string.shell_17)
                + Res.s(R.string.shell_18)
                + Res.s(R.string.shell_19)
                + Res.s(R.string.shell_20)
                + Res.s(R.string.shell_21));
        return 0;
    }

    /* ------------------------------------------------------------------ */
    /* 分词                                                                */
    /* ------------------------------------------------------------------ */

    static String[] split(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        char q = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote) {
                if (c == q) { quote = false; }
                else if (c == '\\' && q == '"' && i + 1 < s.length()) { cur.append(s.charAt(++i)); }
                else cur.append(c);
            } else if (c == '"' || c == '\'') {
                quote = true; q = c;
            } else if (c == '\\' && i + 1 < s.length()) {
                cur.append(s.charAt(++i));
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) { out.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    /* ------------------------------------------------------------------ */
    /* 历史                                                                */
    /* ------------------------------------------------------------------ */

    private File histFile() { return new File(home, ".history"); }

    private void loadHistory() {
        try {
            String all = AythonBridge.readText(histFile().getAbsolutePath());
            if (all == null) return;
            for (String l : all.split("\n")) if (!l.trim().isEmpty()) hist.add(l);
            histPos = hist.size();
        } catch (Throwable ignored) { }
    }

    void saveHistory() {
        try {
            FileOutputStream o = new FileOutputStream(histFile());
            StringBuilder sb = new StringBuilder();
            for (String h : hist) sb.append(h).append('\n');
            o.write(sb.toString().getBytes("UTF-8"));
            o.flush();
            o.close();
        } catch (Throwable ignored) { }
    }
}
