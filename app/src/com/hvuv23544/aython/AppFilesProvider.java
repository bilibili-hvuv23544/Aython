package com.hvuv23544.aython;

import android.content.ContentResolver;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * 把应用私有目录（files/）暴露成一个系统可见的 DocumentsProvider。
 *
 * 这样 `pv app-storage` 就能让系统文件管理器直接打开这个目录，
 * 用户在文件管理器里看到的就是终端里的 ~。
 */
public class AppFilesProvider extends DocumentsProvider {

    static final String AUTHORITY = "com.hvuv23544.aython.files";
    static final String ROOT_ID = "app";

    private static final String[] DEFAULT_ROOT_PROJECTION = {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES
    };

    private static final String[] DEFAULT_DOC_PROJECTION = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS
    };

    private File base() { return AythonDirs.home(getContext()); }

    /** docId 就是相对 files/ 的路径，根是空串 */
    private File fileFor(String docId) throws FileNotFoundException {
        if (docId == null || docId.isEmpty() || ROOT_ID.equals(docId)) return base();
        if (docId.contains("..")) throw new FileNotFoundException(Res.s(R.string.appfilesprovider_01));
        File f = new File(base(), docId);
        try {
            if (!f.getCanonicalPath().startsWith(base().getCanonicalPath()))
                throw new FileNotFoundException(Res.s(R.string.appfilesprovider_02));
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(Res.s(R.string.appfilesprovider_01));
        }
        return f;
    }

    private static String idFor(File base, File f) {
        String b = base.getAbsolutePath();
        String p = f.getAbsolutePath();
        return p.equals(b) ? "" : (p.startsWith(b + "/") ? p.substring(b.length() + 1) : "");
    }

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_ROOT_PROJECTION);
        MatrixCursor.RowBuilder row = c.newRow();
        row.add(Root.COLUMN_ROOT_ID, ROOT_ID);
        row.add(Root.COLUMN_DOCUMENT_ID, ROOT_ID);
        row.add(Root.COLUMN_TITLE, Res.s(R.string.appfilesprovider_03));
        row.add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE
                | Root.FLAG_SUPPORTS_IS_CHILD);
        row.add(Root.COLUMN_ICON, android.R.drawable.ic_menu_manage);
        row.add(Root.COLUMN_AVAILABLE_BYTES, base().getUsableSpace());
        return c;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection)
            throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_DOC_PROJECTION);
        include(c, ROOT_ID.equals(documentId) ? "" : documentId, fileFor(documentId));
        return c;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DEFAULT_DOC_PROJECTION);
        File dir = fileFor(parentDocumentId);
        File[] kids = dir.listFiles();
        if (kids != null) {
            java.util.Arrays.sort(kids, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            for (File k : kids) {
                if (k.getName().startsWith(".")) continue;   // 隐藏文件不抛给文件管理器
                include(c, idFor(base(), k), k);
            }
        }
        return c;
    }

    private void include(MatrixCursor c, String docId, File f) {
        MatrixCursor.RowBuilder row = c.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_DISPLAY_NAME, docId.isEmpty() ? "Aython" : f.getName());
        row.add(Document.COLUMN_MIME_TYPE, f.isDirectory()
                ? Document.MIME_TYPE_DIR : mime(f));
        row.add(Document.COLUMN_SIZE, f.isDirectory() ? 0 : f.length());
        row.add(Document.COLUMN_LAST_MODIFIED, f.lastModified());
        int flags = Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        if (f.isDirectory()) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        else flags |= Document.FLAG_SUPPORTS_WRITE;
        row.add(Document.COLUMN_FLAGS, flags);
    }

    private static String mime(File f) {
        String n = f.getName().toLowerCase(java.util.Locale.US);
        if (n.endsWith(".py")) return "text/x-python";
        if (n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".zip")) return "application/zip";
        if (n.endsWith(".tar")) return "application/x-tar";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".mp4")) return "audio/mp4";
        if (n.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode,
                                             CancellationSignal signal)
            throws FileNotFoundException {
        File f = fileFor(documentId);
        int m;
        if (mode.contains("w")) m = ParcelFileDescriptor.MODE_READ_WRITE
                | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE;
        else m = ParcelFileDescriptor.MODE_READ_ONLY;
        return ParcelFileDescriptor.open(f, m);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File dir = fileFor(parentDocumentId);
        File f = new File(dir, displayName);
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) f.mkdirs();
            else f.createNewFile();
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return idFor(base(), f);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        File f = fileFor(documentId);
        if (!RuntimeInstaller.deleteTree(f) && f.exists()) throw new FileNotFoundException(Res.s(R.string.appfilesprovider_04));
    }

    @Override
    public String renameDocument(String documentId, String displayName)
            throws FileNotFoundException {
        File f = fileFor(documentId);
        File dst = new File(f.getParentFile(), displayName);
        if (!f.renameTo(dst)) throw new FileNotFoundException(Res.s(R.string.appfilesprovider_05));
        return idFor(base(), dst);
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        try {
            File p = fileFor(parentDocumentId).getCanonicalFile();
            File c = fileFor(documentId).getCanonicalFile();
            return c.getPath().startsWith(p.getPath());
        } catch (Throwable t) {
            return false;
        }
    }

    /** 文件管理器通过这个 uri 打开我们的根目录 */
    static Uri rootUri() {
        return android.provider.DocumentsContract.buildRootUri(AUTHORITY, ROOT_ID);
    }

    static Uri documentUri(String docId) {
        return android.provider.DocumentsContract.buildDocumentUri(AUTHORITY,
                docId == null || docId.isEmpty() ? ROOT_ID : docId);
    }

    static ContentResolver resolver(android.content.Context ctx) {
        return ctx.getContentResolver();
    }
}
