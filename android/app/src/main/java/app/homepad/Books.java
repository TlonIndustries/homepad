package app.homepad;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.util.*;

/** Local copies only. Names and paths from the document provider are never used as file names. */
final class Books {
    private final File directory;
    final SharedPreferences prefs;
    record Place(String book, int section, int start) {
        boolean shelf() { return book.isEmpty(); }
        String key() { return shelf() ? "shelf" : book + ":" + section + ":" + start; }
    }

    Books(Context context) {
        directory = new File(context.getFilesDir(), "epubs");
        prefs = context.getSharedPreferences("books", Context.MODE_PRIVATE);
    }

    File file(String id) {
        if (!id.matches("[0-9a-f-]{36}")) throw new IllegalArgumentException("Invalid book");
        return new File(directory, id + ".epub");
    }

    String add(InputStream input) throws IOException {
        if (input == null || (!directory.isDirectory() && !directory.mkdirs())) throw new IOException();
        String id = UUID.randomUUID().toString();
        File copy = file(id);
        boolean ready = false;
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(copy))) {
                byte[] block = new byte[32768];
                long total = 0;
                for (int n; (n = input.read(block)) != -1;) {
                    if ((total += n) > 100L * 1024 * 1024) throw new IOException("Book exceeds 100 MB");
                    out.write(block, 0, n);
                }
            }
            try (EpubBook epub = new EpubBook(copy)) {
                if (epub.count() < 1) throw new IOException();
                String title = epub.title();
                if (title == null || title.trim().isEmpty() || title.equals(id)) title = "Untitled book";
                prefs.edit().putString("title:" + id, title.substring(0, Math.min(title.length(), 250)))
                        .putInt("size:" + id, epub.count()).putLong("time:" + id, System.currentTimeMillis()).apply();
            }
            ready = true;
            return id;
        } finally {
            if (!ready) copy.delete();
        }
    }

    void remove(String id) {
        if (!has(id)) return;
        file(id).delete();
        SharedPreferences.Editor edit = prefs.edit();
        for (String key : prefs.getAll().keySet())
            if (key.endsWith(":" + id)) edit.remove(key);
        edit.apply();
    }

    List<String> shelf() {
        List<String> ids = new ArrayList<>();
        for (String key : prefs.getAll().keySet())
            if (key.startsWith("title:")) ids.add(key.substring(6));
        ids.sort(Comparator.comparingLong((String id) -> prefs.getLong("time:" + id, 0)).reversed());
        return ids;
    }

    boolean has(String id) { return prefs.contains("title:" + id); }
    String title(String id) { return prefs.getString("title:" + id, "Library"); }
    int count(String id) { return prefs.getInt("size:" + id, 0); }
    Place resume(String id) {
        if (!has(id)) return new Place("", 0, 0);
        return new Place(id, prefs.getInt("section:" + id, 0), prefs.getInt("row:" + id, 0));
    }

    void save(Place p, int row) {
        if (p.section < 0 || p.section >= count(p.book) || row < 0) return;
        prefs.edit().putInt("section:" + p.book, p.section).putInt("row:" + p.book, row)
                .putLong("time:" + p.book, System.currentTimeMillis()).apply();
    }

    // The displayed section is local to each widget. Tapping a paragraph
    // updates only the bookmark, so the list doesn't scroll underneath a finger.
    Place displayed(int widget) {
        String id = prefs.getString("open:" + widget, "");
        if (!has(id)) return new Place("", 0, 0);
        return new Place(id, prefs.getInt("page:" + widget, 0), prefs.getInt("offset:" + widget, 0));
    }

    void show(int widget, Place p) {
        prefs.edit().putString("open:" + widget, p.book).putInt("page:" + widget, p.section)
                .putInt("offset:" + widget, p.start).apply();
    }

    Place turn(Place from, int direction) {
        int section = direction < 0 && from.start > 0 ? from.section : from.section + direction;
        if (section < 0 || section >= count(from.book)) return from;
        return new Place(from.book, section, 0);
    }

    boolean night(int widget) { return prefs.getBoolean("night:" + widget, false); }
    void toggle(int widget) { prefs.edit().putBoolean("night:" + widget, !night(widget)).apply(); }
    void forgetWidget(int widget) {
        prefs.edit().remove("open:" + widget).remove("page:" + widget)
                .remove("offset:" + widget).remove("night:" + widget).apply();
    }
}
