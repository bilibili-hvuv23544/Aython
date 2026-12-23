package com.hvuv23544.aython;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 DocumentFile 替代品。
 *
 * 不用 androidx.documentfile（无 Gradle 也就没有 AAR 依赖），
 * 只压着 DocumentsContract 的几个查询走，够 ls 用就行。
 */
final class DocFile {

    final Context ctx;
    final Uri uri;
    final String name;
    final boolean dir;
    final long size;          // -1 表示未知

    private DocFile(Context ctx, Uri uri, String name, boolean dir, long size) {
        this.ctx = ctx;
        this.uri = uri;
        this.name = name;
        this.dir = dir;
        this.size = size;
    }

    static DocFile tree(Context ctx, Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
            return query(ctx, doc);
        } catch (Throwable t) {
            return null;
        }
    }

    static DocFile query(Context ctx, Uri docUri) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                String mime = c.getString(1);
                return new DocFile(ctx, docUri, n,
                        DocumentsContract.Document.MIME_TYPE_DIR.equals(mime), -1);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    String[] childNames() {
        List<String> out = new ArrayList<>();
        for (DocFile f : children()) out.add(f.name + (f.dir ? "/" : ""));
        return out.toArray(new String[0]);
    }

    List<DocFile> children() {
        List<DocFile> out = new ArrayList<>();
        if (!dir) return out;
        Cursor c = null;
        try {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri, DocumentsContract.getDocumentId(uri));
            c = ctx.getContentResolver().query(childrenUri, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
            }, null, null, null);
            while (c != null && c.moveToNext()) {
                String id = c.getString(0);
                String n = c.getString(1);
                String mime = c.getString(2);
                boolean d = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                long sz = c.isNull(3) ? -1 : c.getLong(3);
                out.add(new DocFile(ctx, DocumentsContract.buildDocumentUriUsingTree(uri, id), n, d, sz));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        out.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    /** 读这个文档（provider 的 openFile 通道） */
    java.io.InputStream openInput() {
        try { return ctx.getContentResolver().openInputStream(uri); } catch (Throwable t) { return null; }
    }

    /** 写这个文档；append=false 时截断 */
    java.io.OutputStream openOutput(boolean append) {
        try {
            if (!append) {
                // "wt" = 截断写；provider 不支持时退回 "w"
                try {
                    return ctx.getContentResolver().openOutputStream(uri, "wt");
                } catch (Throwable ignored) {
                    return ctx.getContentResolver().openOutputStream(uri, "w");
                }
            }
            return ctx.getContentResolver().openOutputStream(uri, "wa");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 在这个目录下新建文件；同名已存在则直接返回已有的 */
    DocFile createChild(String name, String mime) {
        if (!dir) return null;
        DocFile old = child(name);
        if (old != null) return old;
        try {
            Uri made = android.provider.DocumentsContract.createDocument(
                    ctx.getContentResolver(), uri,
                    mime == null ? "application/octet-stream" : mime, name);
            return made == null ? null : query(ctx, made);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 删除（目录会先递归删子项，兼容不做递归的 provider） */
    boolean delete() {
        if (dir) for (DocFile c : children()) c.delete();
        try {
            return android.provider.DocumentsContract.deleteDocument(ctx.getContentResolver(), uri);
        } catch (Throwable t) {
            return false;
        }
    }

    DocFile child(String n) {
        for (DocFile f : children()) if (f.name.equals(n)) return f;
        return null;
    }
}
