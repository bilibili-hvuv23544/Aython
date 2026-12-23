package com.hvuv23544.aython;

import java.io.File;
import java.io.FileInputStream;

/** file：靠魔数认类型，认不出来再退回「看着像不像文本」。 */
final class CmdFile {

    private CmdFile() {}

    static int run(Shell sh, String[] a) {
        if (a.length == 0) { sh.err(Res.s(R.string.cmdfile_01)); return 1; }
        int rc = 0;
        for (String p : a) {
            File f = sh.resolveInHome(p);
            if (f == null || !f.exists()) { sh.err(p + Res.s(R.string.cmdfile_02)); rc = 1; continue; }
            sh.write(p + ": " + describe(f) + "\n");
        }
        return rc;
    }

    static String describe(File f) {
        if (f.isDirectory()) return "directory";
        long len = f.length();
        if (len == 0) return "empty";
        byte[] h = new byte[(int) Math.min(512, len)];
        try {
            FileInputStream in = new FileInputStream(f);
            int off = 0, r;
            while (off < h.length && (r = in.read(h, off, h.length - off)) > 0) off += r;
            in.close();
        } catch (Throwable t) {
            return "unreadable";
        }
        String t = magic(h, len, f);
        return t + ", " + CmdLs.human(len);
    }

    private static String magic(byte[] h, long len, File f) {
        if (starts(h, 0x7F, 'E', 'L', 'F')) {
            boolean is64 = h[4] == 2;
            boolean shared = len > 17 && (h[16] == 3);
            String arch = arch(h[18], h[19]);
            return "ELF " + (is64 ? "64-bit" : "32-bit") + " " + arch
                    + (shared ? " shared object" : " executable");
        }
        if (starts(h, 'P', 'K', 3, 4)) return "Zip archive";
        if (starts(h, 0x1F, 0x8B)) return "gzip compressed";
        if (starts(h, '%', 'P', 'D', 'F')) return "PDF document";
        if (starts(h, 0x89, 'P', 'N', 'G')) return "PNG image";
        if (starts(h, 0xFF, 0xD8, 0xFF)) return "JPEG image";
        if (starts(h, 'G', 'I', 'F', '8')) return "GIF image";
        if (starts(h, 'R', 'I', 'F', 'F')) {
            if (h.length > 11 && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E')
                return "WAVE audio";
            if (h.length > 11 && h[8] == 'A' && h[9] == 'V' && h[10] == 'I') return "AVI video";
            return "RIFF container";
        }
        if (starts(h, 'I', 'D', '3')) return "MP3 audio (ID3)";
        if (h.length > 1 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) return "MP3 audio";
        if (h.length > 262 && h[257] == 'u' && h[258] == 's' && h[259] == 't'
                && h[260] == 'a' && h[261] == 'r') return "POSIX tar archive";
        if (starts(h, 'S', 'Q', 'L', 'i', 't', 'e', ' ', 'f')) return "SQLite 3 database";
        if (starts(h, 'd', 'e', 'x', '\n')) return "Dalvik dex";
        if (starts(h, 'O', 'g', 'g', 'S')) return "Ogg data";
        if (h.length > 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p')
            return "ISO Media (mp4/m4a/mov)";
        if (starts(h, 0xFD, '7', 'z', 'X', 'Z')) return "XZ compressed";
        if (starts(h, 'B', 'Z', 'h')) return "bzip2 compressed";
        if (starts(h, '{') || starts(h, '[')) {
            String s = head(h, 64).trim();
            if (s.startsWith("{") || s.startsWith("[")) return "JSON text";
        }
        if (starts(h, '<')) return "XML/HTML text";

        if (looksText(h)) {
            String head = head(h, 256);
            if (head.startsWith("#!")) {
                int nl = head.indexOf('\n');
                String interp = nl > 2 ? head.substring(2, nl).trim() : "?";
                if (interp.contains("python")) return "Python script (shebang: " + interp + ")";
                return "script (shebang: " + interp + ")";
            }
            if (head.contains("def ") || head.contains("import ")) return "Python/text";
            return "UTF-8 text";
        }
        return "data";
    }

    private static String arch(byte a, byte b) {
        int m = ((a & 0xFF)) | ((b & 0xFF) << 8);
        switch (m) {
            case 0x28: return "ARM";
            case 0xB7: return "AArch64";
            case 0x03: return "x86";
            case 0x3E: return "x86-64";
            default: return "arch#" + m;
        }
    }

    private static String head(byte[] h, int n) {
        return new String(h, 0, Math.min(n, h.length), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static boolean starts(byte[] h, int... sig) {
        if (h.length < sig.length) return false;
        for (int i = 0; i < sig.length; i++) if ((h[i] & 0xFF) != (sig[i] & 0xFF)) return false;
        return true;
    }

    private static boolean looksText(byte[] h) {
        int bad = 0;
        for (byte b : h) {
            int c = b & 0xFF;
            if (c == 0) return false;
            if (c < 9 || (c > 13 && c < 32)) bad++;
        }
        return bad * 20 < h.length;
    }
}
