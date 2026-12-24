package app.homepad;

import android.content.*;
import android.graphics.*;
import android.text.SpannableString;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import java.util.*;

/** A single section per adapter. The launcher can request rows in any order without moving a bookmark. */
public final class BookRows extends RemoteViewsService {
    @Override public RemoteViewsFactory onGetViewFactory(Intent intent) {
        int id = intent.getIntExtra("widget", -1);
        Books books = new Books(this);
        return new Page(this, books, id, books.displayed(id));
    }

    static final class Page implements RemoteViewsFactory {
        private final Context context;
        private final Books books;
        private final int widget;
        final Books.Place place;
        private List<String> shelf = Collections.emptyList();
        private List<EpubBook.Row> rows = Collections.emptyList();
        private boolean night;
        private String message;

        Page(Context c, Books books, int widget, Books.Place place) {
            this.context = c;
            this.books = books;
            this.widget = widget;
            this.place = place;
        }

        @Override public void onCreate() {
            onDataSetChanged();
            if (place.shelf()) return;
            try (EpubBook book = new EpubBook(books.file(place.book()))) {
                rows = book.chapter(place.section());
                if (rows.isEmpty()) message = "This section is blank. Try the next one.";
            } catch (IOException | RuntimeException e) {
                message = "This section couldn’t be read. Try another section or book.";
            }
        }
        @Override public void onDataSetChanged() {
            night = books.night(widget);
            if (place.shelf()) {
                shelf = books.shelf();
                message = shelf.isEmpty() ? "Add an EPUB from your device to start reading." : null;
            }
        }
        @Override public void onDestroy() { rows = Collections.emptyList(); }
        @Override public int getViewTypeCount() { return 1; }
        @Override public boolean hasStableIds() { return false; }
        @Override public long getItemId(int position) { return position; }
        @Override public RemoteViews getLoadingView() { return null; }
        int start() { return place.start() < rows.size() ? place.start() : 0; }
        String bookAt(int i) { return shelf.get(i); }
        boolean readable() { return message == null; }
        @Override public int getCount() {
            if (message != null) return 1;
            return place.shelf() ? shelf.size() : rows.size() - start();
        }

        @Override public RemoteViews getViewAt(int i) {
            if (i < 0 || i >= getCount()) return null;
            RemoteViews v = new RemoteViews(context.getPackageName(), R.layout.book_row);
            int heading = 0;
            String text = message, meta = "", alt = "";
            Bitmap picture = null;
            boolean gap = false;
            Intent click = new Intent();
            if (message == null && place.shelf()) {
                String book = shelf.get(i);
                text = books.title(book);
                heading = 2;
                Books.Place mark = books.resume(book);
                meta = (mark.section() == 0 && mark.start() == 0 ? "Read" : "Resume")
                        + "  ·  Section " + (mark.section() + 1) + " of " + books.count(book) + "   ›";
                click.putExtra("book", book);
            } else if (message == null) {
                int index = start() + i;
                EpubBook.Row row = rows.get(index);
                text = row.text;
                heading = row.heading;
                if (row.image != null) {
                    alt = row.alt;
                    picture = decode(row.image);
                    if (picture == null) text = alt.isEmpty() ? "Illustration unavailable" : alt;
                    else if (divider(picture)) { gap = true; picture = null; text = ""; }
                }
                click.putExtra("row", index);
            }
            v.setViewPadding(R.id.book_row, 0, gap ? Math.round(10 * context.getResources().getDisplayMetrics().density) : 0, 0, 0);
            v.setViewVisibility(R.id.book_art, picture == null ? View.GONE : View.VISIBLE);
            v.setImageViewBitmap(R.id.book_art, picture);
            v.setContentDescription(R.id.book_art, alt);
            v.setViewVisibility(R.id.book_text, text.isEmpty() ? View.GONE : View.VISIBLE);
            SpannableString content = new SpannableString(text);
            if (heading > 0) content.setSpan(new StyleSpan(Typeface.BOLD), 0, text.length(), 0);
            v.setTextViewText(R.id.book_text, content);
            v.setTextViewTextSize(R.id.book_text, TypedValue.COMPLEX_UNIT_SP, heading == 0 ? 17 : heading == 1 ? 25 : 20);
            v.setTextColor(R.id.book_text, night ? 0xfff6f2ec : 0xff2b2521);
            v.setViewVisibility(R.id.book_meta, meta.isEmpty() ? View.GONE : View.VISIBLE);
            v.setTextViewText(R.id.book_meta, meta);
            v.setTextColor(R.id.book_meta, night ? 0xffffa268 : 0xffa74010);
            if (widget != 0) v.setOnClickFillInIntent(R.id.book_row, click);
            return v;
        }
    }

    static Bitmap decode(byte[] data) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        int w = opts.outWidth, h = opts.outHeight;
        if (w <= 0 || h <= 0 || w > 32768 || h > 32768) return null;
        opts.inJustDecodeBounds = false;
        // Bound each launcher transaction even on pre-Android 12 hosts.
        opts.inSampleSize = 1;
        while ((long) w * h / opts.inSampleSize / opts.inSampleSize > 480000
                || Math.max(w, h) / opts.inSampleSize > 1800) opts.inSampleSize *= 2;
        return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
    }

    static boolean divider(Bitmap image) {
        int w = image.getWidth(), h = image.getHeight();
        if (w < 48 || h > 32 || w < 10 * h) return false;
        int color = image.getPixel(0, 0);
        if (Color.alpha(color) != 255) return false;
        int[] line = new int[w];
        for (int y = 0; y < h; y++) {
            image.getPixels(line, 0, w, 0, y, w, 1);
            for (int pixel : line) if (pixel != color) return false;
        }
        return true;
    }
}
