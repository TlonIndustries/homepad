package app.homepad;

import android.app.*;
import android.content.Intent;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.InputStream;
import java.util.concurrent.*;

public final class LibraryActivity extends Activity {
    private static final int PICK = 21;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private Books books;
    private Books.Place place;
    private ListView list;
    private TextView heading, theme, caption, prev, next, center;
    private int request;
    private int widget;
    private boolean importing;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        books = new Books(this);
        setContentView(R.layout.library_widget);
        View panel = findViewById(R.id.book_panel);
        int pad = new HomeViews(this).dp(14);
        if (Build.VERSION.SDK_INT >= 30) {
            panel.setOnApplyWindowInsetsListener((v, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad);
                return insets;
            });
        }
        list = findViewById(R.id.book_list);
        heading = findViewById(R.id.book_shelf);
        theme = findViewById(R.id.book_theme);
        caption = findViewById(R.id.book_caption);
        prev = findViewById(R.id.book_prev);
        next = findViewById(R.id.book_next);
        center = findViewById(R.id.book_open);
        widget = getIntent().getIntExtra("widget", 0);
        if (state != null) {
            place = new Books.Place(state.getString("id", ""), state.getInt("section"), state.getInt("start"));
        } else if (widget != 0) {
            place = books.displayed(widget);
            if (!place.shelf()) {
                Books.Place saved = books.resume(place.book());
                if (saved.section() == place.section()) place = saved;
            }
            if (books.night(widget) != books.night(0)) books.toggle(0);
        } else place = books.resume("");
        heading.setOnClickListener(v -> {
            if (place.shelf()) finish();
            else show(books.resume(""));
        });
        theme.setOnClickListener(v -> {
            books.toggle(0);
            colors();
            if (list.getAdapter() instanceof Rows rows) {
                rows.page.onDataSetChanged();
                rows.notifyDataSetChanged();
            }
        });
        prev.setOnClickListener(v -> turn(-1));
        next.setOnClickListener(v -> turn(1));
        center.setOnClickListener(v -> {
            if (place.shelf()) pick();
            else save(list.getFirstVisiblePosition());
        });
        list.setOnItemClickListener((parent, v, i, row) -> {
            Rows rows = (Rows) list.getAdapter();
            if (!rows.page.readable() || importing) return;
            if (place.shelf()) show(books.resume(rows.page.bookAt(i)));
            else save(i);
        });
        list.setOnItemLongClickListener((parent, v, i, row) -> {
            Rows rows = (Rows) list.getAdapter();
            if (!place.shelf() || !rows.page.readable() || importing) return false;
            String id = rows.page.bookAt(i);
            new AlertDialog.Builder(this).setTitle("Remove " + books.title(id) + "?")
                    .setMessage("Only HomePad’s copy and bookmark will be removed.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Remove", (dialog, which) -> {
                        books.remove(id);
                        LibraryWidget.refreshShelves(this);
                        show(books.resume(""));
                    }).show();
            return true;
        });
        show(place);
        if (widget != 0 && place.shelf() && state == null) pick();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("id", place.book());
        out.putInt("section", place.section());
        out.putInt("start", place.start());
    }

    private void pick() {
        if (importing) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,
                        new String[]{"application/epub+zip", "application/zip", "application/octet-stream"});
        try { startActivityForResult(i, PICK); }
        catch (android.content.ActivityNotFoundException e) { caption.setText("No file picker available."); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) return;
        importing = true;
        caption.setText("Adding book…");
        io.execute(() -> {
            String id = null;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                id = books.add(input);
                LibraryWidget.refreshShelves(getApplicationContext());
            } catch (Exception ignored) { /* Do not log provider paths or book contents. */ }
            String added = id;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                importing = false;
                if (added == null) new AlertDialog.Builder(this).setTitle("Couldn’t add this book")
                        .setMessage("Choose a DRM-free EPUB up to 100 MB.").setPositiveButton("OK", null).show();
                else show(books.resume(added));
            });
        });
    }

    private void colors() {
        boolean night = books.night(0);
        findViewById(R.id.book_panel).setBackgroundColor(night ? 0xff101115 : 0xfffdf9f3);
        heading.setTextColor(night ? 0xffff995e : 0xffa74010);
        caption.setTextColor(night ? 0xffc9c5c2 : 0xff675950);
        for (TextView btn : new TextView[]{theme, prev, next}) btn.setTextColor(night ? 0xfff6f2ec : 0xff2b2521);
        theme.setText(night ? "☀ Light" : "☾ Dark");
    }

    private void save(int position) {
        if (!(list.getAdapter() instanceof Rows rows) || !rows.page.readable() || position < 0) return;
        books.save(place, rows.page.start() + position);
        caption.setText("Saved  ·  " + LibraryWidget.section(books, place));
        LibraryWidget.savedInReader(this, widget, place.book());
    }

    private void turn(int direction) {
        Books.Place to = books.turn(place, direction);
        if (to.equals(place)) return;
        show(to);
        books.save(to, 0);
        LibraryWidget.savedInReader(this, widget, to.book());
    }

    private void show(Books.Place p) {
        place = p;
        int mine = ++request;
        colors();
        heading.setText(p.shelf() ? "‹  Library" : "‹  " + books.title(p.book()));
        center.setText(p.shelf() ? "+ Add EPUB" : "Save place");
        caption.setText("Loading…");
        prev.setText(p.start() > 0 ? "‹ Start" : "‹ Prev");
        next.setText("Next ›");
        prev.setVisibility(p.shelf() ? View.GONE : p.start() > 0 || p.section() > 0 ? View.VISIBLE : View.INVISIBLE);
        next.setVisibility(p.shelf() ? View.GONE : p.section() + 1 < books.count(p.book()) ? View.VISIBLE : View.INVISIBLE);
        list.setAdapter(null);
        io.execute(() -> {
            BookRows.Page page = new BookRows.Page(this, books, 0, p);
            page.onCreate();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || request != mine) return;
                page.onDataSetChanged();
                list.setAdapter(new Rows(page));
                caption.setText(p.shelf() ? "On this device  ·  Hold a book to remove"
                        : LibraryWidget.section(books, p) + "  ·  Tap text to save");
            });
        });
    }

    private final class Rows extends BaseAdapter {
        final BookRows.Page page;
        Rows(BookRows.Page page) { this.page = page; }
        @Override public int getCount() { return page.getCount(); }
        @Override public Object getItem(int i) { return i; }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View recycled, ViewGroup parent) {
            RemoteViews row = page.getViewAt(i);
            if (recycled == null) return row.apply(LibraryActivity.this, parent);
            row.reapply(LibraryActivity.this, recycled);
            return recycled;
        }
    }

    @Override protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }
}
