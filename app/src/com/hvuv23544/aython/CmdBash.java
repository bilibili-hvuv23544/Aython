package com.hvuv23544.aython;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 bash。
 *
 * 故意只做这几件事：逐行、`；` 分隔、`&&` / `||`、`> ` `>>` 重定向、`$VAR` 展开，
 * 外加 cd/pwd/echo/export/exit/true/false 几个内建。别的都没有——就是个能跑小脚本的壳。
 */
final class CmdBash {

    private final Shell sh;
    private final Map<String, String> vars = new HashMap<>();
    private int lastRc = 0;

    private CmdBash(Shell sh) {
        this.sh = sh;
        vars.put("HOME", sh.home.getAbsolutePath());
        vars.put("PWD", sh.home.getAbsolutePath());
        vars.put("USER", "py");
    }

    static int run(Shell sh, String[] a) {
        String script;
        if (a.length > 0 && ("-c".equals(a[0]) || "-e".equals(a[0])) && a.length > 1) {
            script = a[1];
        } else if (a.length > 0 && !a[0].startsWith("-")) {
            File f = sh.resolveInHome(a[0]);
            if (f == null || !f.exists()) { sh.err(Res.s(R.string.cmdbash_01) + a[0]); return 1; }
            script = AythonBridge.readText(f.getAbsolutePath());
            if (script == null) { sh.err(Res.s(R.string.cmdbash_02) + a[0]); return 1; }
        } else {
            sh.err(Res.s(R.string.cmdbash_03));
            return 1;
        }
        return new CmdBash(sh).execScript(script);
    }

    /** 未知命令的兜底：能认 .py 就跑，能认目录就提示，否则报错 */
    static int fallback(Shell sh, String cmd, String[] rest) {
        File f = sh.resolveInHome(cmd);
        if (f != null && f.exists()) {
            if (f.isDirectory()) { sh.err(cmd + Res.s(R.string.cmdbash_04)); return 1; }
            if (cmd.endsWith(".py")) return CmdPython.run(sh, prepend(cmd, rest));
            sh.err(cmd + Res.s(R.string.cmdbash_05));
            return 1;
        }
        sh.err(cmd + Res.s(R.string.cmdbash_06));
        return 127;
    }

    static String[] prepend(String head, String[] rest) {
        String[] out = new String[rest.length + 1];
        out[0] = head;
        System.arraycopy(rest, 0, out, 1, rest.length);
        return out;
    }

    /* ------------------------------------------------------------------ */

    int execScript(String script) {
        for (String raw : script.split("\n")) {
            if (sh.interrupted()) break;
            String line = stripComment(raw).trim();
            if (line.isEmpty()) continue;
            lastRc = execChain(line);
        }
        return lastRc;
    }

    private int execChain(String line) {
        List<String> parts = new ArrayList<>();
        List<String> ops = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean q = false;
        char qc = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q) {
                cur.append(c);
                if (c == qc) q = false;
                continue;
            }
            if (c == '"' || c == '\'') { q = true; qc = c; cur.append(c); continue; }
            if (c == ';') { parts.add(cur.toString()); ops.add(";"); cur.setLength(0); continue; }
            if ((c == '&' || c == '|') && i + 1 < line.length() && line.charAt(i + 1) == c) {
                parts.add(cur.toString()); ops.add(c == '&' ? "&&" : "||"); cur.setLength(0);
                i++;
                continue;
            }
            cur.append(c);
        }
        parts.add(cur.toString());

        int rc = 0;
        for (int i = 0; i < parts.size(); i++) {
            String stmt = parts.get(i).trim();
            String op = i == 0 ? ";" : ops.get(i - 1);
            if ("&&".equals(op) && rc != 0) continue;
            if ("||".equals(op) && rc == 0) continue;
            if (stmt.isEmpty()) continue;
            rc = execSimple(stmt);
            lastRc = rc;
        }
        return rc;
    }

    private int execSimple(String stmt) {
        String[] tok = Shell.split(stmt);
        if (tok.length == 0) return 0;

        // 重定向（本地文件或 storage 里的 SAF 文档）
        File redirect = null;
        DocFile redirectSafe = null;
        boolean append = false;
        List<String> keep = new ArrayList<>();
        for (int i = 0; i < tok.length; i++) {
            if ((">".equals(tok[i]) || ">>".equals(tok[i])) && i + 1 < tok.length) {
                append = ">>".equals(tok[i]);
                String p = expand(tok[++i]);
                String vp = sh.asStorage(p);
                if (vp != null) {
                    redirectSafe = sh.grants.resolveOrCreate(vp, "text/plain");
                    if (redirectSafe == null) { sh.err(Res.s(R.string.cmdbash_07) + p); return 1; }
                } else {
                    File f = sh.resolveInHome(p);
                    if (f == null) { sh.err(Res.s(R.string.cmdbash_08) + p); return 1; }
                    redirect = f;
                }
            } else if (tok[i].startsWith(">") && tok[i].length() > 1) {
                String p = tok[i].substring(1);
                if (p.startsWith(">")) { append = true; p = p.substring(1); }
                String vp2 = sh.asStorage(expand(p));
                if (vp2 != null) {
                    redirectSafe = sh.grants.resolveOrCreate(vp2, "text/plain");
                    if (redirectSafe == null) { sh.err(Res.s(R.string.cmdbash_07) + p); return 1; }
                } else {
                    File f = sh.resolveInHome(expand(p));
                    if (f == null) { sh.err(Res.s(R.string.cmdbash_09)); return 1; }
                    redirect = f;
                }
            } else keep.add(tok[i]);
        }
        if (keep.isEmpty()) {
            if (redirect != null) { try { redirect.createNewFile(); } catch (Throwable ignored) { } }
            return 0;
        }

        String cmd = expand(keep.get(0));
        List<String> args = new ArrayList<>();
        for (int i = 1; i < keep.size(); i++) args.add(expand(keep.get(i)));

        if (redirectSafe != null) sh.redirectToSafe(redirectSafe, append);
        else if (redirect != null) sh.redirectTo(redirect, append);
        int rc;
        try {
            rc = builtinOrDispatch(cmd, args);
        } finally {
            if (redirect != null || redirectSafe != null) sh.endRedirect();
        }
        return rc;
    }

    private int builtinOrDispatch(String cmd, List<String> args) {
        switch (cmd) {
            case "cd": {
                String t = args.isEmpty() ? null : args.get(0);
                return CmdCd.run(sh, t == null ? new String[0] : new String[]{t});
            }
            case "pwd":
                sh.write(sh.cwd().getAbsolutePath()
                        + (sh.cwdVirt() == null ? "" : "  (storage: " + sh.cwdVirt() + ")") + "\n");
                return 0;
            case "echo": {
                boolean nl = true;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < args.size(); i++) {
                    if (i == 0 && "-n".equals(args.get(i))) { nl = false; continue; }
                    if (sb.length() > 0) sb.append(' ');
                    String v = args.get(i);
                    if ("$?".equals(v)) v = String.valueOf(lastRc);
                    sb.append(v);
                }
                sh.write(sb + (nl ? "\n" : ""));
                return 0;
            }
            case "export":
                for (String kv : args) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) vars.put(kv.substring(0, eq), kv.substring(eq + 1));
                }
                return 0;
            case "true": case ":": return 0;
            case "false": return 1;
            case "exit": return 0;
            case "env":
                for (Map.Entry<String, String> e : vars.entrySet())
                    sh.write(e.getKey() + "=" + e.getValue() + "\n");
                return 0;
            default: {
                // NAME=value 赋值
                int eq = cmd.indexOf('=');
                if (eq > 0 && args.isEmpty() && isIdent(cmd.substring(0, eq))) {
                    vars.put(cmd.substring(0, eq), cmd.substring(eq + 1));
                    return 0;
                }
                String[] full = new String[args.size() + 1];
                full[0] = cmd;
                for (int i = 0; i < args.size(); i++) full[i + 1] = args.get(i);
                try {
                    return dispatch(full);
                } catch (Throwable t) {
                    sh.err("bash: " + t);
                    return 1;
                }
            }
        }
    }

    private static boolean isIdent(String s) {
        if (s.isEmpty()) return false;
        if (!Character.isLetter(s.charAt(0)) && s.charAt(0) != '_') return false;
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') return false;
        }
        return true;
    }

    private int dispatch(String[] a) throws Exception {
        // 直接复用主分发器；bash 里能用的命令和提示符下完全一致
        return sh.exec(join(a));
    }

    private static String join(String[] a) {
        StringBuilder sb = new StringBuilder();
        for (String s : a) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(s);
        }
        return sb.toString();
    }

    private String expand(String s) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '$' && i + 1 < s.length()) {
                if (s.charAt(i + 1) == '{') {
                    int end = s.indexOf('}', i + 1);
                    if (end > 0) {
                        String n = s.substring(i + 2, end);
                        String v = vars.get(n);
                        out.append(v == null ? "" : v);
                        i = end;
                        continue;
                    }
                }
                int j = i + 1;
                while (j < s.length() && (Character.isLetterOrDigit(s.charAt(j))
                        || s.charAt(j) == '_')) j++;
                if (j > i + 1) {
                    String n = s.substring(i + 1, j);
                    String v = vars.get(n);
                    out.append(v == null ? "" : v);
                    i = j - 1;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static String stripComment(String line) {
        boolean q = false;
        char qc = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (q) { if (c == qc) q = false; continue; }
            if (c == '"' || c == '\'') { q = true; qc = c; continue; }
            if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                return line.substring(0, i);
            }
        }
        return line;
    }
}
