package com.hvuv23544.aython;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * APK v1（JAR）签名。
 *
 * 设备上没有 apksigner，而 targetSdk 29 的应用用 v1 签名就能正常安装
 * （Android 11+ 只对 targetSdk ≥ 30 强制 v2），所以这里自己拼：
 *   META-INF/MANIFEST.MF  —— 每个条目一条 SHA-256 摘要
 *   META-INF/CERT.SF      —— 整份 MANIFEST.MF 的摘要 + 每个清单段的摘要
 *   META-INF/CERT.RSA     —— 对 CERT.SF 的 PKCS#7 分离签名（DER 手写）
 *
 * 入参只要「条目名 → 内容 SHA-256」，不用把几十 MB 的 .so 留在内存里。
 * 纯 JDK，可在电脑上直接单测。
 */
public final class V1Signer {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String CRLF = "\r\n";

    private V1Signer() {}

    /**
     * @param digests 条目名 → 内容 SHA-256（顺序无关，内部会排序）
     * @return MANIFEST.MF / CERT.SF / CERT.RSA 三份字节
     */
    public static Map<String, byte[]> makeSignatureFiles(Map<String, byte[]> digests,
                                                        PrivateKey key,
                                                        X509Certificate cert) throws Exception {
        List<String> names = new ArrayList<>(digests.keySet());
        java.util.Collections.sort(names);

        StringBuilder mf = new StringBuilder();
        mf.append("Manifest-Version: 1.0").append(CRLF);
        mf.append("Created-By: Aython coder").append(CRLF);
        mf.append(CRLF);

        List<byte[]> sections = new ArrayList<>();
        for (String n : names) {
            String sec = "Name: " + n + CRLF
                    + "SHA-256-Digest: " + b64(digests.get(n)) + CRLF
                    + CRLF;
            mf.append(sec);
            sections.add(sec.getBytes(UTF8));
        }
        byte[] manifest = mf.toString().getBytes(UTF8);

        StringBuilder sf = new StringBuilder();
        sf.append("Signature-Version: 1.0").append(CRLF);
        sf.append("Created-By: Aython coder").append(CRLF);
        sf.append("SHA-256-Digest-Manifest: ").append(b64(sha256(manifest))).append(CRLF);
        sf.append(CRLF);
        for (int i = 0; i < names.size(); i++) {
            sf.append("Name: ").append(names.get(i)).append(CRLF);
            sf.append("SHA-256-Digest: ").append(b64(sha256(sections.get(i)))).append(CRLF);
            sf.append(CRLF);
        }
        byte[] sfb = sf.toString().getBytes(UTF8);

        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(key);
        s.update(sfb);
        byte[] sig = s.sign();

        Map<String, byte[]> out = new LinkedHashMap<>();
        out.put("META-INF/MANIFEST.MF", manifest);
        out.put("META-INF/CERT.SF", sfb);
        out.put("META-INF/CERT.RSA", pkcs7(sig, cert));
        return out;
    }

    /* ------------------------------ PKCS#7 ------------------------------ */

    private static byte[] pkcs7(byte[] signature, X509Certificate cert) throws Exception {
        byte[] algSha = seq(cat(oid("2.16.840.1.101.3.4.2.1"), derNull()));
        byte[] algRsa = seq(cat(oid("1.2.840.113549.1.1.1"), derNull()));

        byte[] issuer = cert.getIssuerX500Principal().getEncoded();
        byte[] serial = integer(cert.getSerialNumber().toByteArray());

        byte[] signerInfo = seq(cat(
                integer(new byte[]{1}),
                seq(cat(issuer, serial)),
                algSha,
                algRsa,
                octet(signature)));

        byte[] encap = seq(oid("1.2.840.113549.1.7.1"));      // 分离签名，不带内容
        byte[] signedData = seq(cat(
                integer(new byte[]{1}),
                set(algSha),
                encap,
                tlv(0xA0, cert.getEncoded()),                  // certificates [0] IMPLICIT
                set(signerInfo)));

        return seq(cat(oid("1.2.840.113549.1.7.2"),
                tlv(0xA0, signedData)));                       // content [0] EXPLICIT
    }

    private static byte[] sha256(byte[] d) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-256").digest(d);
    }

    private static String b64(byte[] d) {
        return Base64.getEncoder().encodeToString(d);
    }

    /* ------------------------------ DER ------------------------------ */

    private static byte[] cat(byte[]... parts) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p);
        return o.toByteArray();
    }

    private static byte[] tlv(int tag, byte[] content) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = content.length;
        if (n < 0x80) {
            o.write(n);
        } else if (n < 0x100) {
            o.write(0x81);
            o.write(n);
        } else if (n < 0x10000) {
            o.write(0x82);
            o.write((n >>> 8) & 0xFF);
            o.write(n & 0xFF);
        } else {
            o.write(0x83);
            o.write((n >>> 16) & 0xFF);
            o.write((n >>> 8) & 0xFF);
            o.write(n & 0xFF);
        }
        o.write(content);
        return o.toByteArray();
    }

    private static byte[] seq(byte[] c) throws IOException { return tlv(0x30, c); }
    private static byte[] set(byte[] c) throws IOException { return tlv(0x31, c); }
    private static byte[] octet(byte[] c) throws IOException { return tlv(0x04, c); }
    private static byte[] derNull() { return new byte[]{0x05, 0x00}; }

    private static byte[] integer(byte[] raw) throws IOException {
        int i = 0;
        while (i < raw.length - 1 && raw[i] == 0) i++;
        byte[] v = java.util.Arrays.copyOfRange(raw, i, raw.length);
        if ((v[0] & 0x80) != 0) {
            byte[] t = new byte[v.length + 1];
            System.arraycopy(v, 0, t, 1, v.length);
            v = t;
        }
        return tlv(0x02, v);
    }

    private static byte[] oid(String dotted) throws IOException {
        String[] p = dotted.split("\\.");
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(Integer.parseInt(p[0]) * 40 + Integer.parseInt(p[1]));
        for (int i = 2; i < p.length; i++) {
            long v = Long.parseLong(p[i]);
            byte[] tmp = new byte[10];
            int n = 0;
            do {
                tmp[n++] = (byte) (v & 0x7F);
                v >>>= 7;
            } while (v != 0);
            for (int k = n - 1; k >= 0; k--) o.write(tmp[k] | (k == 0 ? 0 : 0x80));
        }
        return tlv(0x06, o.toByteArray());
    }
}
