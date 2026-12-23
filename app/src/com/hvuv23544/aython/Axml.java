package com.hvuv23544.aython;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 Android 二进制 XML（AXML）生成器。
 *
 * 设备上没有 aapt2，而生成的 APK 必须有一份二进制的 AndroidManifest.xml，
 * 所以这里手写 chunk：字符串池 + 资源映射 + 元素树。只覆盖 manifest 用得到的
 * 那几种属性类型（字符串 / int / bool / 引用）。
 *
 * 结构严格按 ResChunk_header 来：type(u16) headerSize(u16) size(u32)。
 * 纯 JDK，不依赖 Android，方便在电脑上直接对着 aapt2 dump 验证。
 */
public final class Axml {

    /* ---- chunk 类型 ---- */
    private static final int RES_STRING_POOL = 0x0001;
    private static final int RES_XML = 0x0003;
    private static final int RES_XML_START_NAMESPACE = 0x0100;
    private static final int RES_XML_END_NAMESPACE = 0x0101;
    private static final int RES_XML_START_ELEMENT = 0x0102;
    private static final int RES_XML_END_ELEMENT = 0x0103;
    private static final int RES_XML_RESOURCE_MAP = 0x0180;

    /* ---- 值类型 ---- */
    public static final int TYPE_REFERENCE = 0x01;
    public static final int TYPE_STRING = 0x03;
    public static final int TYPE_INT_DEC = 0x10;
    public static final int TYPE_INT_BOOLEAN = 0x12;

    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    private static final class Attr {
        final String ns, name, str;
        final int resId;
        final int type;
        final int data;

        Attr(String ns, String name, int resId, int type, int data, String str) {
            this.ns = ns;
            this.name = name;
            this.resId = resId;
            this.type = type;
            this.data = data;
            this.str = str;
        }
    }

    private static final class Elem {
        final String ns, name;
        final List<Attr> attrs = new ArrayList<>();
        final List<Elem> kids = new ArrayList<>();

        Elem(String ns, String name) {
            this.ns = ns;
            this.name = name;
        }
    }

    private final Elem root;
    private Elem cur;

    public Axml(String rootName) {
        root = new Elem(null, rootName);
        cur = root;
    }

    public Axml start(String name) {
        Elem e = new Elem(null, name);
        cur.kids.add(e);
        cur = e;
        return this;
    }

    public Axml end() {
        Elem p = parentOf(root, cur);
        if (p != null) cur = p;
        return this;
    }

    private static Elem parentOf(Elem node, Elem target) {
        for (Elem k : node.kids) {
            if (k == target) return node;
            Elem r = parentOf(k, target);
            if (r != null) return r;
        }
        return null;
    }

    /* ---------------- 属性 ---------------- */

    public Axml attrString(int resId, String name, String value) {
        cur.attrs.add(new Attr(ANDROID_NS, name, resId, TYPE_STRING, 0, value));
        return this;
    }

    /** 不属于 android 命名空间的属性，例如 &lt;manifest package="…"&gt; */
    public Axml attrPlain(String name, String value) {
        cur.attrs.add(new Attr(null, name, 0, TYPE_STRING, 0, value));
        return this;
    }

    public Axml attrInt(int resId, String name, int value) {
        cur.attrs.add(new Attr(ANDROID_NS, name, resId, TYPE_INT_DEC, value, null));
        return this;
    }

    public Axml attrBool(int resId, String name, boolean value) {
        cur.attrs.add(new Attr(ANDROID_NS, name, resId, TYPE_INT_BOOLEAN, value ? -1 : 0, null));
        return this;
    }

    /** 属性值的资源引用，例如 @android:style/Theme.Material.NoActionBar.Fullscreen */
    public Axml attrRef(int resId, String name, int ref) {
        cur.attrs.add(new Attr(ANDROID_NS, name, resId, TYPE_REFERENCE, ref, null));
        return this;
    }

    /* ---------------- 输出 ---------------- */

    public byte[] build() throws IOException {
        List<Elem> order = new ArrayList<>();
        collect(root, order);

        // 字符串池：先按出现顺序收集（同样顺序也决定资源 id 表的排布）
        LinkedHashMap<String, Integer> strs = new LinkedHashMap<>();
        poolIndex(strs, "android");
        poolIndex(strs, ANDROID_NS);
        for (Elem e : order) {
            poolIndex(strs, e.name);
            for (Attr a : e.attrs) {
                poolIndex(strs, a.name);
                if (a.type == TYPE_STRING) poolIndex(strs, a.str);
            }
        }
        List<String> poolList = new ArrayList<>(strs.keySet());

        // 资源 id 表：必须与字符串池逐位对齐——池里第 i 个字符串若是 android 属性名，
        // resIds[i] 就是它的资源 id，其余填 0（框架靠这个下标查 id，不能压缩）
        Map<String, Integer> attrRes = new LinkedHashMap<>();
        for (Elem e : order)
            for (Attr a : e.attrs)
                if (a.resId != 0) attrRes.put(a.name, a.resId);
        List<Integer> resIds = new ArrayList<>();
        for (String s : poolList) {
            Integer r = attrRes.get(s);
            resIds.add(r == null ? 0 : r);
        }

        Ctx ctx = new Ctx(strs);
        byte[] pool = stringPool(poolList);
        byte[] resMap = resourceMap(resIds);

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        namespaceChunk(body, ctx, true);
        emitTree(body, ctx, root);
        namespaceChunk(body, ctx, false);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        chunkHeader(out, RES_XML, 8, 8 + pool.length + resMap.length + body.size());
        out.write(pool);
        out.write(resMap);
        out.write(body.toByteArray());
        return out.toByteArray();
    }

    private static void poolIndex(Map<String, Integer> m, String s) {
        if (s == null || m.containsKey(s)) return;
        m.put(s, m.size());
    }

    private static final class Ctx {
        final Map<String, Integer> idx;

        Ctx(Map<String, Integer> idx) { this.idx = idx; }

        int of(String s) {
            if (s == null) return -1;
            Integer i = idx.get(s);
            return i == null ? -1 : i;
        }
    }

    private void collect(Elem e, List<Elem> out) {
        out.add(e);
        for (Elem k : e.kids) collect(k, out);
    }

    private void namespaceChunk(ByteArrayOutputStream o, Ctx ctx, boolean start) throws IOException {
        chunkHeader(o, start ? RES_XML_START_NAMESPACE : RES_XML_END_NAMESPACE, 16, 24);
        u32(o, 1);                 // lineNumber
        u32(o, 0xFFFFFFFF);        // comment
        u32(o, ctx.of("android"));
        u32(o, ctx.of(ANDROID_NS));
    }

    /** 递归写：START(自己) → 子节点 → END(自己)，这样 aapt2 才能还原出嵌套树 */
    private void emitTree(ByteArrayOutputStream o, Ctx ctx, Elem e) throws IOException {
        startElement(o, ctx, e);
        for (Elem k : e.kids) emitTree(o, ctx, k);
        endElement(o, ctx, e);
    }

    private void startElement(ByteArrayOutputStream o, Ctx ctx, Elem e) throws IOException {
        int ns = e.ns == null ? -1 : ctx.of(e.ns);
        int name = ctx.of(e.name);
        int n = e.attrs.size();

        chunkHeader(o, RES_XML_START_ELEMENT, 16, 36 + n * 20);
        u32(o, 1);                 // lineNumber
        u32(o, 0xFFFFFFFF);        // comment
        u32(o, ns);
        u32(o, name);
        u16(o, 20);                // attributeStart（相对 chunk 起点）
        u16(o, 20);                // attributeSize
        u16(o, n);                 // attributeCount
        u16(o, 0);                 // idIndex
        u16(o, 0);                 // classIndex
        u16(o, 0);                 // styleIndex
        for (Attr a : e.attrs) {
            u32(o, a.ns == null ? -1 : ctx.of(a.ns));
            u32(o, ctx.of(a.name));
            u32(o, a.type == TYPE_STRING ? ctx.of(a.str) : 0xFFFFFFFF);   // rawValue
            u16(o, 8);             // 后面 typedValue 的字节数
            o.write(0);            // res0
            o.write(a.type);
            u32(o, a.type == TYPE_STRING ? ctx.of(a.str) : a.data);
        }

    }

    private void endElement(ByteArrayOutputStream o, Ctx ctx, Elem e) throws IOException {
        int ns = e.ns == null ? -1 : ctx.of(e.ns);
        int name = ctx.of(e.name);
        chunkHeader(o, RES_XML_END_ELEMENT, 16, 24);
        u32(o, 1);
        u32(o, 0xFFFFFFFF);
        u32(o, ns);
        u32(o, name);
    }

    private byte[] resourceMap(List<Integer> ids) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        chunkHeader(o, RES_XML_RESOURCE_MAP, 8, 8 + ids.size() * 4);
        for (int id : ids) u32(o, id);
        return o.toByteArray();
    }

    /** UTF-8 字符串池（flag 0x100） */
    private byte[] stringPool(List<String> items) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] offsets = new int[items.size()];
        for (int i = 0; i < items.size(); i++) {
            offsets[i] = data.size();
            String s = items.get(i);
            byte[] u = s.getBytes("UTF-8");
            int chars = s.codePointCount(0, s.length());
            putUtf8Len(data, chars);
            putUtf8Len(data, u.length);
            data.write(u);
            data.write(0);
        }
        while (data.size() % 4 != 0) data.write(0);

        int headerSize = 28;
        int stringsStart = headerSize + items.size() * 4;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        chunkHeader(o, RES_STRING_POOL, headerSize, stringsStart + data.size());
        u32(o, items.size());
        u32(o, 0);                 // styleCount
        u32(o, 0x100);             // UTF8_FLAG
        u32(o, stringsStart);
        u32(o, 0);                 // stylesStart
        for (int off : offsets) u32(o, off);
        o.write(data.toByteArray());
        return o.toByteArray();
    }

    private static void putUtf8Len(ByteArrayOutputStream o, int n) {
        if (n > 0x7F) {
            o.write(((n >> 8) & 0x7F) | 0x80);
            o.write(n & 0xFF);
        } else {
            o.write(n);
        }
    }

    /* ---------------- 定长写 ---------------- */

    private static void chunkHeader(ByteArrayOutputStream o, int type, int headerSize, int size) {
        u16(o, type);
        u16(o, headerSize);
        u32(o, size);
    }

    private static void u16(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
    }

    private static void u32(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF);
        o.write((v >>> 24) & 0xFF);
    }
}
