package com.hvuv23544.aython;

import android.content.res.AssetManager;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * coder —— 把一个 .py 打包成独立的 Android APK。
 *
 * 全程在设备上完成，不用 aapt2 / d8 / apksigner：
 *   AndroidManifest.xml  → 手写二进制 XML（Axml）
 *   classes.dex          → 直接搬 Aython 自己那份（同一套 Java 层，tkinter/pip/ffmpeg 都在）
 *   lib/&lt;abi&gt;/*.so       → assets/coder-lib 里预置的解释器 + JNI 胶水
 *   签名                 → 手写 v1（JAR）签名，targetSdk 29 够用
 *
 * 用法：
 *   coder build hello.py
 *   coder build --pkg com.me.hello --abi arm64-v8a --name Hello hello.py
 *   coder build --sign ~/my.p12 --alias me --pass secret hello.py
 */
final class CmdCoder {

    private static final String[] ALL_ABIS = {"arm64-v8a", "armeabi-v7a", "armeabi"};
    private static final String LIBDIR = "coder-lib";
    private static final String DEFAULT_ALIAS = "aython-general";
    private static final String DEFAULT_PASS = "1234";
    private static final String DEFAULT_PKG = "com.hvuv23544.aython.app";

    /* android:* 属性在资源表里的 id */
    private static final int A_NAME = 0x01010003;
    private static final int A_LABEL = 0x01010001;
    private static final int A_VERSION_CODE = 0x0101021b;
    private static final int A_VERSION_NAME = 0x0101021c;
    private static final int A_MIN_SDK = 0x0101020c;
    private static final int A_TARGET_SDK = 0x01010270;
    private static final int A_EXPORTED = 0x01010010;
    private static final int A_HAS_CODE = 0x0101000c;
    private static final int A_ALLOW_BACKUP = 0x01010280;
    private static final int A_EXTRACT_NATIVE = 0x010104ea;
    private static final int A_ICON = 0x01010002;

    private CmdCoder() {}

    /* ------------------------------------------------------------------ */
    /* 入口                                                                */
    /* ------------------------------------------------------------------ */

    static int run(Shell sh, String[] a) throws Exception {
        if (a.length == 0 || "help".equals(a[0]) || "-h".equals(a[0])) {
            usage(sh);
            return a.length == 0 ? 2 : 0;
        }
        try {
            switch (a[0]) {
                case "build": return build(sh, Arrays.copyOfRange(a, 1, a.length));
                case "info": return info(sh);
                default:
                    sh.err(Res.s(R.string.cmdcoder_01) + a[0] + Res.s(R.string.cmdcoder_02));
                    return 2;
            }
        } catch (IllegalArgumentException e) {
            sh.err("coder: " + e.getMessage());
            return 2;
        }
    }

    private static void usage(Shell sh) {
        sh.write(Res.s(R.string.cmdcoder_03)
                + Res.s(R.string.cmdcoder_04)
                + Res.s(R.string.cmdcoder_05)
                + "\n"
                + Res.s(R.string.cmdcoder_06)
                + Res.s(R.string.cmdcoder_07) + DEFAULT_PKG + Res.s(R.string.cmdcoder_08)
                + Res.s(R.string.cmdcoder_09)
                + Res.s(R.string.cmdcoder_10)
                + Res.s(R.string.cmdcoder_11)
                + Res.s(R.string.cmdcoder_12) + DEFAULT_ALIAS + "\n"
                + Res.s(R.string.cmdcoder_13) + DEFAULT_PASS + "\n"
                + Res.s(R.string.cmdcoder_14)
                + Res.s(R.string.cmdcoder_15)
                + Res.s(R.string.cmdcoder_16));
    }

    private static int info(Shell sh) throws Exception {
        AssetManager am = sh.act.getAssets();
        sh.write(Res.s(R.string.cmdcoder_17));
        for (String abi : ALL_ABIS) {
            String[] files = safeList(am, LIBDIR + "/" + abi);
            if (files.length == 0) {
                sh.write("  " + pad(abi, 12) + Res.s(R.string.cmdcoder_18));
                continue;
            }
            StringBuilder sb = new StringBuilder();
            for (String f : files) sb.append(f).append(' ');
            sh.write("  " + pad(abi, 12) + sb + "\n");
        }
        String[] dex = safeList(am, "coder");
        sh.write(Res.s(R.string.cmdcoder_19) + (Arrays.asList(dex).contains("classes.dex") ? Res.s(R.string.cmdcoder_20) : Res.s(R.string.cmdcoder_21)) + "\n");
        File p12 = new File(sh.home, "general.p12");
        sh.write(Res.s(R.string.cmdcoder_22) + p12.getAbsolutePath() + (p12.exists() ? Res.s(R.string.cmdcoder_23) : Res.s(R.string.cmdcoder_24)) + "\n");
        sh.write(Res.s(R.string.cmdcoder_25) + DEFAULT_ALIAS + Res.s(R.string.cmdcoder_26) + DEFAULT_PASS + "\n");
        return 0;
    }

    /* ------------------------------------------------------------------ */
    /* build                                                               */
    /* ------------------------------------------------------------------ */

    private static final class Item {
        final String name;              // zip 内路径
        final ZipWriter.StreamFactory src;
        final boolean store;
        byte[] digest;

        Item(String name, ZipWriter.StreamFactory src, boolean store) {
            this.name = name;
            this.src = src;
            this.store = store;
        }
    }

    private static int build(Shell sh, String[] args) throws Exception {
        String pkg = null, nameOpt = null, signOpt = null;
        String alias = DEFAULT_ALIAS, pass = DEFAULT_PASS;
        String abiOpt = null, scriptArg = null, outOpt = null;
        boolean withFfmpeg = true;
        List<String> extras = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String s = args[i];
            switch (s) {
                case "--pkg":  pkg = need(args, ++i, s); break;
                case "--abi":  abiOpt = need(args, ++i, s); break;
                case "--name": nameOpt = need(args, ++i, s); break;
                case "--sign": signOpt = need(args, ++i, s); break;
                case "--alias": alias = need(args, ++i, s); break;
                case "--pass": pass = need(args, ++i, s); break;
                case "--add":  extras.add(need(args, ++i, s)); break;
                case "--out":  outOpt = need(args, ++i, s); break;
                case "--no-ffmpeg": withFfmpeg = false; break;
                case "-h":
                case "--help": usage(sh); return 0;
                default:
                    if (s.startsWith("--")) { sh.err(Res.s(R.string.cmdcoder_27) + s); return 2; }
                    if (scriptArg != null) { sh.err(Res.s(R.string.cmdcoder_28) + s); return 2; }
                    scriptArg = s;
            }
        }
        if (scriptArg == null) { usage(sh); return 2; }

        // ---- 定位脚本（本地或 storage 授权目录） ----
        File script = sh.resolveInHome(scriptArg);
        File scriptTmp = null;
        if (script == null || !script.isFile()) {
            String virt = sh.asStorage(scriptArg);
            DocFile df = virt == null ? null : sh.grants.resolve(virt);
            if (df == null || df.dir) {
                sh.err(Res.s(R.string.cmdcoder_29) + scriptArg);
                return 1;
            }
            scriptTmp = new File(sh.act.getCacheDir(), "coder-src.py");
            try (InputStream in = df.openInput(); FileOutputStream out = new FileOutputStream(scriptTmp)) {
                pipe(in, out);
            }
            script = scriptTmp;
        }

        String base = script.getName();
        if (base.endsWith(".py")) base = base.substring(0, base.length() - 3);
        final String appName = nameOpt != null ? nameOpt : base;
        final String fqcn = pkg != null ? pkg : DEFAULT_PKG + "." + sanitize(base);
        if (!validPkg(fqcn)) {
            sh.err(Res.s(R.string.cmdcoder_30) + fqcn);
            return 2;
        }

        List<String> abis = resolveAbis(sh.act.getAssets(), abiOpt);
        if (abis.isEmpty()) {
            sh.err(Res.s(R.string.cmdcoder_31) + LIBDIR + Res.s(R.string.cmdcoder_32));
            return 1;
        }

        // ---- 收集条目 ----
        AssetManager am = sh.act.getAssets();
        List<Item> items = new ArrayList<>();

        for (final String abi : abis) {
            List<String> libs = new ArrayList<>();
            String interp = "lib" + libName(abi) + ".so";
            libs.add(interp);
            libs.add("libaython.so");
            if (withFfmpeg) libs.add("libffmpeg.so");
            for (final String lib : libs) {
                final String asset = LIBDIR + "/" + abi + "/" + lib;
                if (!assetExists(am, asset)) {
                    if (lib.startsWith("libffmpeg")) continue;
                    sh.err(Res.s(R.string.cmdcoder_33) + asset);
                    return 1;
                }
                items.add(new Item("lib/" + abi + "/" + lib, () -> am.open(asset), true));
            }
        }

        // dex：直接复用 Aython 自己那份
        if (!assetExists(am, "coder/classes.dex")) {
            sh.err(Res.s(R.string.cmdcoder_34));
            return 1;
        }
        items.add(new Item("classes.dex", () -> am.open("coder/classes.dex"), false));

        // 资源骨架：把本体的 resources.arsc + res/** 一起搬过去，
        // 这样生成的应用也能用 R.string / R.mipmap（图标、界面文案都靠它）
        if (assetExists(am, "coder/base/resources.arsc")) {
            collectBase(am, "coder/base", "", items);
        } else {
            sh.err("coder: 缺少 coder/base/resources.arsc，生成的应用没有图标/文案（重建 Aython 可修复）");
        }

        // AndroidManifest
        byte[] manifest = manifest(fqcn, appName);
        items.add(new Item("AndroidManifest.xml", () -> new java.io.ByteArrayInputStream(manifest), false));

        // Python 运行时（stdlib + app 层：boot / tkinter / pip）
        collectAssetTree(am, "py", items);
        if (items.size() < 4) {
            sh.err(Res.s(R.string.cmdcoder_35));
            return 1;
        }

        // 脚本本体 + 额外文件
        final File fScript = script;
        items.add(new Item("assets/coder/main.py", () -> new FileInputStream(fScript), false));
        for (String e : extras) {
            File ef = sh.resolveInHome(e);
            if (ef == null || !ef.isFile()) { sh.err(Res.s(R.string.cmdcoder_36) + e); return 1; }
            final File fef = ef;
            items.add(new Item("assets/coder/files/" + ef.getName(), () -> new FileInputStream(fef), false));
        }

        // ---- 摘要（签名清单要先生成） ----
        sh.write(Res.s(R.string.cmdcoder_37) + appName + "\n");
        sh.write(Res.s(R.string.cmdcoder_38) + fqcn + "\n");
        sh.write("    ABI  " + String.join(" ", abis) + "\n");
        sh.write(Res.s(R.string.cmdcoder_39));
        Map<String, byte[]> digests = new LinkedHashMap<>();
        for (Item it : items) {
            it.digest = sha256(it.src);
            digests.put(it.name, it.digest);
        }

        // ---- 签名件 ----
        File p12 = signOpt == null ? new File(sh.home, "general.p12") : sh.resolveInHome(signOpt);
        if (p12 == null || !p12.isFile()) {
            sh.err(Res.s(R.string.cmdcoder_40) + (signOpt == null ? "~/general.p12" : signOpt));
            sh.err(Res.s(R.string.cmdcoder_41));
            return 1;
        }
        Map<String, byte[]> sigFiles;
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (FileInputStream in = new FileInputStream(p12)) {
                ks.load(in, pass.toCharArray());
            }
            PrivateKey key = (PrivateKey) ks.getKey(alias, pass.toCharArray());
            if (key == null) { sh.err(Res.s(R.string.cmdcoder_42) + alias + Res.s(R.string.cmdcoder_43)); return 1; }
            X509Certificate cert = (X509Certificate) ks.getCertificate(alias);
            if (cert == null) { sh.err(Res.s(R.string.cmdcoder_42) + alias + Res.s(R.string.cmdcoder_44)); return 1; }
            sigFiles = V1Signer.makeSignatureFiles(digests, key, cert);
            sh.write(Res.s(R.string.cmdcoder_45) + p12.getName() + " / " + alias + "\n");
        } catch (Throwable t) {
            sh.err(Res.s(R.string.cmdcoder_46) + t);
            return 1;
        }

        // ---- 写 APK ----
        File outBase = outOpt == null ? null : sh.resolveInHome(outOpt);
        File outDir = outBase != null ? outBase : new File(sh.home, "build");
        if (!outDir.exists() && !outDir.mkdirs()) { sh.err(Res.s(R.string.cmdcoder_47) + outDir); return 1; }
        File out = new File(outDir, base + ".apk");
        File part = new File(outDir, base + ".apk.part");

        long written;
        ZipWriter zw = null;
        try {
            zw = new ZipWriter(new BufferedOutputStream(new FileOutputStream(part), 1 << 16));
            zw.addBytes("META-INF/MANIFEST.MF", sigFiles.get("META-INF/MANIFEST.MF"), false);
            zw.addBytes("META-INF/CERT.SF", sigFiles.get("META-INF/CERT.SF"), false);
            zw.addBytes("META-INF/CERT.RSA", sigFiles.get("META-INF/CERT.RSA"), false);
            for (Item it : items) zw.addStream(it.name, it.src, it.store);
            written = zw.finish();
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            sh.err(Res.s(R.string.cmdcoder_48) + t);
            return 1;
        } finally {
            if (zw != null) zw.closeQuietly();
        }

        if (out.exists() && !out.delete()) { sh.err(Res.s(R.string.cmdcoder_49) + out); return 1; }
        if (!part.renameTo(out)) { sh.err(Res.s(R.string.cmdcoder_50) + part); return 1; }

        sh.write("[✓] " + out.getAbsolutePath() + "\n");
        sh.write("    " + fmt(written) + "  " + items.size() + Res.s(R.string.cmdcoder_51) + abis.size() + " ABI\n");
        sh.write(Res.s(R.string.cmdcoder_52) + out.getAbsolutePath() + "\"\n");
        if (scriptTmp != null) //noinspection ResultOfMethodCallIgnored
            scriptTmp.delete();
        return 0;
    }

    /* ------------------------------------------------------------------ */
    /* 清单                                                                */
    /* ------------------------------------------------------------------ */

    private static byte[] manifest(String pkg, String label) throws IOException {
        Axml x = new Axml("manifest");
        x.attrPlain("package", pkg);
        x.attrInt(A_VERSION_CODE, "versionCode", 1);
        x.attrString(A_VERSION_NAME, "versionName", "1.0");

        x.start("uses-sdk").attrInt(A_MIN_SDK, "minSdkVersion", 24)
                .attrInt(A_TARGET_SDK, "targetSdkVersion", 29).end();

        x.start("uses-permission").attrString(A_NAME, "name", "android.permission.INTERNET").end();
        x.start("uses-permission").attrString(A_NAME, "name", "android.permission.ACCESS_NETWORK_STATE").end();

        x.start("application")
                .attrString(A_LABEL, "label", label)
                .attrRef(A_ICON, "icon", R.mipmap.ic_launcher)
                .attrBool(A_HAS_CODE, "hasCode", true)
                .attrBool(A_ALLOW_BACKUP, "allowBackup", false)
                .attrBool(A_EXTRACT_NATIVE, "extractNativeLibs", true);

        x.start("activity")
                .attrString(A_NAME, "name", "com.hvuv23544.aython.MainActivity")
                .attrBool(A_EXPORTED, "exported", true);
        x.start("intent-filter");
        x.start("action").attrString(A_NAME, "name", "android.intent.action.MAIN").end();
        x.start("category").attrString(A_NAME, "name", "android.intent.category.LAUNCHER").end();
        x.end();   // intent-filter
        x.end();   // activity
        x.end();   // application
        return x.build();
    }

    /* ------------------------------------------------------------------ */
    /* 工具                                                                */
    /* ------------------------------------------------------------------ */

    private static String need(String[] a, int i, String opt) {
        if (i >= a.length) throw new IllegalArgumentException(opt + Res.s(R.string.cmdcoder_53));
        return a[i];
    }

    static String sanitize(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) b.append(c);
            else if (c >= 'A' && c <= 'Z') b.append(Character.toLowerCase(c));
            else b.append('_');
        }
        if (b.length() == 0) b.append("app");
        if (Character.isDigit(b.charAt(0))) b.insert(0, 'a');
        return b.toString();
    }

    private static boolean validPkg(String p) {
        if (p == null || p.isEmpty()) return false;
        String[] seg = p.split("\\.", -1);
        if (seg.length < 2) return false;
        for (String s : seg) {
            if (s.isEmpty()) return false;
            char c0 = s.charAt(0);
            if (!Character.isLetter(c0) && c0 != '_') return false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (!Character.isLetterOrDigit(c) && c != '_') return false;
            }
        }
        return true;
    }

    static String libName(String abi) {
        switch (abi) {
            case "arm64-v8a": return "armv8a";
            case "armeabi-v7a": return "armv7a";
            case "armeabi": return "armeabi";
            default: return abi;
        }
    }

    private static List<String> resolveAbis(AssetManager am, String opt) {
        List<String> want = new ArrayList<>();
        if (opt == null) want.addAll(Arrays.asList(ALL_ABIS));
        else for (String s : opt.split(",")) {
            String v = s.trim();
            if (!v.isEmpty()) want.add(v);
        }
        List<String> ok = new ArrayList<>();
        for (String abi : want) {
            if (assetExists(am, LIBDIR + "/" + abi + "/lib" + libName(abi) + ".so")) ok.add(abi);
        }
        return ok;
    }

    /** 把 assets/coder/base 下的东西搬到 APK 顶层（resources.arsc、res/…） */
    private static void collectBase(AssetManager am, String dir, String prefix, List<Item> items)
            throws IOException {
        String[] kids = safeList(am, dir);
        for (String k : kids) {
            final String path = dir + "/" + k;
            String[] sub = safeList(am, path);
            if (sub.length > 0) {
                collectBase(am, path, prefix + k + "/", items);
            } else {
                final String entry = prefix + k;
                items.add(new Item(entry, () -> am.open(path), entry.equals("resources.arsc")));
            }
        }
    }

    private static void collectAssetTree(AssetManager am, String dir, List<Item> items) throws IOException {
        String[] kids = safeList(am, dir);
        for (String k : kids) {
            final String path = dir + "/" + k;
            String[] sub = safeList(am, path);
            if (sub.length > 0) {
                collectAssetTree(am, path, items);
            } else {
                items.add(new Item("assets/" + path, () -> am.open(path), false));
            }
        }
    }

    private static String[] safeList(AssetManager am, String dir) {
        try {
            String[] v = am.list(dir);
            return v == null ? new String[0] : v;
        } catch (IOException e) {
            return new String[0];
        }
    }

    private static boolean assetExists(AssetManager am, String path) {
        try (InputStream in = am.open(path)) {
            return in != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] sha256(ZipWriter.StreamFactory f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            InputStream in = f.open();
            try {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
            } finally {
                in.close();
            }
            return md.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static void pipe(InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        out.flush();
    }

    private static String pad(String s, int n) {
        StringBuilder b = new StringBuilder(s);
        while (b.length() < n) b.append(' ');
        return b.toString();
    }

    private static String fmt(long n) {
        if (n >= 1024 * 1024) return String.format(java.util.Locale.US, "%.1fMB", n / 1048576.0);
        if (n >= 1024) return String.format(java.util.Locale.US, "%.1fKB", n / 1024.0);
        return n + "B";
    }
}
