package app.homepad;

import android.app.PendingIntent;
import android.appwidget.*;
import android.content.*;
import android.net.Uri;
import android.os.Build;
import android.view.View;
import android.widget.RemoteViews;
import java.util.List;

public final class LibraryWidget extends AppWidgetProvider {
    @Override public void onUpdate(Context c, AppWidgetManager manager, int[] ids) {
        for (int id : ids) draw(c, id);
    }

    @Override public void onDeleted(Context c, int[] ids) {
        Books books = new Books(c);
        for (int id : ids) books.forgetWidget(id);
    }

    static void refreshShelves(Context c) {
        AppWidgetManager manager = AppWidgetManager.getInstance(c);
        Books books = new Books(c);
        for (int id : manager.getAppWidgetIds(new ComponentName(c, LibraryWidget.class))) {
            if (!books.displayed(id).shelf()) continue;
            draw(c, id);
            manager.notifyAppWidgetViewDataChanged(id, R.id.book_list);
        }
    }

    static void savedInReader(Context c, int widget, String book) {
        refreshShelves(c);
        Books books = new Books(c);
        if (widget == 0 || !books.displayed(widget).book().equals(book)) return;
        books.show(widget, books.resume(book));
        draw(c, widget);
    }

    private static void draw(Context c, int id) {
        AppWidgetManager.getInstance(c).updateAppWidget(id, views(c, id));
    }

    static Intent action(Context c, int id, Books.Place p, String verb) {
        Uri key = new Uri.Builder().scheme("homepad").authority("library").appendPath(Integer.toString(id))
                .appendPath(p.key()).appendPath(verb).build();
        return new Intent(c, LibraryWidget.class).setData(key);
    }

    private static PendingIntent tap(Context c, int id, Books.Place p, String verb) {
        int flag = "select".equals(verb) ? (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0)
                : PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(c, 0, action(c, id, p, verb), PendingIntent.FLAG_UPDATE_CURRENT | flag);
    }

    @Override public void onReceive(Context c, Intent i) {
        Uri uri = i.getData();
        if (uri == null || !"library".equals(uri.getHost())) { super.onReceive(c, i); return; }
        List<String> parts = uri.getPathSegments();
        if (parts.size() != 3) return;
        int id = Integer.parseInt(parts.get(0));
        Books books = new Books(c);
        Books.Place p = books.displayed(id);
        if (!p.key().equals(parts.get(1))) return;
        switch (parts.get(2)) {
            case "shelf" -> books.show(id, books.resume(""));
            case "theme" -> {
                books.toggle(id);
                draw(c, id);
                AppWidgetManager.getInstance(c).notifyAppWidgetViewDataChanged(id, R.id.book_list);
                return;
            }
            case "select" -> {
                if (p.shelf()) {
                    String book = i.getStringExtra("book");
                    if (book == null || !books.has(book)) return;
                    books.show(id, books.resume(book));
                } else {
                    int row = i.getIntExtra("row", -1);
                    if (row < p.start()) return;
                    books.save(p, row);
                    RemoteViews feedback = new RemoteViews(c.getPackageName(), R.layout.library_widget);
                    feedback.setTextViewText(R.id.book_caption, "Saved  ·  " + section(books, p));
                    AppWidgetManager.getInstance(c).partiallyUpdateAppWidget(id, feedback);
                    refreshShelves(c);
                    return;
                }
            }
            case "prev", "next" -> {
                Books.Place to = books.turn(p, "prev".equals(parts.get(2)) ? -1 : 1);
                if (to.equals(p)) return;
                books.show(id, to);
                books.save(to, 0);
                refreshShelves(c);
            }
            default -> { return; }
        }
        draw(c, id);
    }

    static String section(Books books, Books.Place place) {
        return "Section " + (place.section() + 1) + " of " + books.count(place.book());
    }

    static RemoteViews views(Context c, int id) {
        Books books = new Books(c);
        Books.Place p = books.displayed(id);
        boolean shelf = p.shelf(), night = books.night(id);
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.library_widget);
        v.setInt(R.id.book_panel, "setBackgroundColor", night ? 0xff101115 : 0xfffdf9f3);
        v.setTextColor(R.id.book_shelf, night ? 0xffff995e : 0xffa74010);
        for (int button : new int[]{R.id.book_theme, R.id.book_prev, R.id.book_next})
            v.setTextColor(button, night ? 0xfff6f2ec : 0xff2b2521);
        v.setTextColor(R.id.book_caption, night ? 0xffc9c5c2 : 0xff675950);
        v.setTextViewText(R.id.book_shelf, shelf ? "Library" : "‹  " + books.title(p.book()));
        v.setContentDescription(R.id.book_shelf, shelf ? "Library" : "Back to books");
        v.setTextViewText(R.id.book_theme, night ? "☀  Light" : "☾  Dark");
        v.setTextViewText(R.id.book_caption, shelf ? "Books on this device" : section(books, p) + "  ·  Tap text to save");
        v.setTextViewText(R.id.book_prev, p.start() > 0 ? "‹ Start" : "‹ Prev");
        v.setTextViewText(R.id.book_next, "Next ›");
        v.setViewVisibility(R.id.book_prev, shelf ? View.GONE : p.start() > 0 || p.section() > 0 ? View.VISIBLE : View.INVISIBLE);
        v.setViewVisibility(R.id.book_next, shelf ? View.GONE : p.section() + 1 < books.count(p.book()) ? View.VISIBLE : View.INVISIBLE);
        v.setOnClickPendingIntent(R.id.book_shelf, tap(c, id, p, "shelf"));
        v.setOnClickPendingIntent(R.id.book_theme, tap(c, id, p, "theme"));
        v.setOnClickPendingIntent(R.id.book_prev, tap(c, id, p, "prev"));
        v.setOnClickPendingIntent(R.id.book_next, tap(c, id, p, "next"));
        Uri key = action(c, id, p, "open").getData();
        v.setRemoteAdapter(R.id.book_list, new Intent(c, BookRows.class).setData(key).putExtra("widget", id));
        v.setPendingIntentTemplate(R.id.book_list, tap(c, id, p, "select"));
        Intent open = new Intent(c, LibraryActivity.class).setData(key).putExtra("widget", id);
        v.setTextViewText(R.id.book_open, shelf ? "+ Add EPUB" : "Read full ↗");
        v.setOnClickPendingIntent(R.id.book_open, PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        return v;
    }
}
