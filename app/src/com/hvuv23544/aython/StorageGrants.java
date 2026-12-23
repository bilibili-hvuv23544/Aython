package com.hvuv23544.aython;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;

/**
 * SAF 授权目录登记表。
 *
 * 用户在 `get storage` 里选中的文件夹，其 tree uri 会持久化在这里；
 * `ls` 中的虚拟目录 storage/ 就是这张表的投影。
 */
public class StorageGrants {

    private static final String PREF = "grants";
    private static final String KEY = "trees";

    private final Context ctx;

    static final class Grant {
        final String name;
        final Uri uri;
        Grant(String name, Uri uri) { this.name = name; this.uri = uri; }
    }

    StorageGrants(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    private SharedPreferences prefs() { return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE); }

    List<Grant> list() {
        List<Grant> out = new ArrayList<>();
        String all = prefs().getString(KEY, "");
        if (all == null || all.isEmpty()) return out;
        for (String line : all.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            out.add(new Grant(line.substring(0, tab), Uri.parse(line.substring(tab + 1))));
        }
        return out;
    }

    /** 加入授权（SAF 目录）。重名自动加后缀，返回最终名字 */
    String add(Uri treeUri) {
        DocFile df = DocFile.tree(ctx, treeUri);
        String name = "storage";
        if (df != null && df.name != null && !df.name.trim().isEmpty()) name = df.name;
        return addUri(name, treeUri);
    }

    /** 加入授权（普通文件系统目录，get storage --pm 用） */
    String addFile(java.io.File dir, String preferred) {
        String name = (preferred == null || preferred.trim().isEmpty()) ? "sdcard" : preferred.trim();
        return addUri(name, Uri.parse("file://" + dir.getAbsolutePath()));
    }

    private String addUri(String name, Uri treeUri) {
        name = name.replace('\t', ' ').replace('\n', ' ').trim();
        if (name.isEmpty()) name = "storage";

        List<Grant> cur = list();
        String unique = name;
        int n = 2;
        while (hasName(cur, unique)) unique = name + "-" + (n++);

        StringBuilder sb = new StringBuilder();
        for (Grant g : cur) sb.append(g.name).append('\t').append(g.uri).append('\n');
        sb.append(unique).append('\t').append(treeUri).append('\n');
        prefs().edit().putString(KEY, sb.toString()).commit();
        return unique;
    }

    void remove(String name) {
        StringBuilder sb = new StringBuilder();
        for (Grant g : list()) {
            if (g.name.equals(name)) continue;
            sb.append(g.name).append('\t').append(g.uri).append('\n');
        }
        prefs().edit().putString(KEY, sb.toString()).commit();
    }

    private static boolean hasName(List<Grant> l, String n) {
        for (Grant g : l) if (g.name.equals(n)) return true;
        return false;
    }

    Grant find(String name) {
        for (Grant g : list()) if (g.name.equals(name)) return g;
        return null;
    }

    /**
     * 解析虚拟路径；文件不存在就按父目录创建出来（供重定向 &gt; 用）。
     * 返回 null 表示父目录不存在或不是目录。
     */
    DocFile resolveOrCreate(String virtualPath, String mime) {
        String p = Shell.normalize(virtualPath);
        DocFile df = resolve(p);
        if (df != null) return df;
        int slash = p.lastIndexOf('/');
        if (slash <= 0) return null;
        String parentPath = p.substring(0, slash);
        String name = p.substring(slash + 1);
        DocFile parent = resolve(parentPath);
        if (parent == null || !parent.dir) return null;
        return parent.createChild(name, mime);
    }

    /** 解析 storage/&lt;name&gt;[/a/b]；不存在返回 null */
    DocFile resolve(String virtualPath) {
        String p = Shell.normalize(virtualPath);
        if (!p.startsWith("storage/")) return null;
        String rest = p.substring("storage/".length());
        int slash = rest.indexOf('/');
        String name = slash < 0 ? rest : rest.substring(0, slash);
        Grant g = find(name);
        if (g == null) return null;
        DocFile df = (g.uri != null && "file".equals(g.uri.getScheme()))
                ? DocFile.ofFile(new java.io.File(g.uri.getPath()))
                : DocFile.tree(ctx, g.uri);
        if (df == null) return null;
        if (slash < 0) return df;
        for (String seg : rest.substring(slash + 1).split("/")) {
            if (seg.isEmpty()) continue;
            df = df.child(seg);
            if (df == null) return null;
        }
        return df;
    }
}
