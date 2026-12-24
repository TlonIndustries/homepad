package app.homepad;

import android.appwidget.*;
import android.content.*;
import android.graphics.*;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LibraryWidgetTest {
    private final Context c = RuntimeEnvironment.getApplication();
    private final LibraryWidget widget = new LibraryWidget();
    private final Books books = new Books(c);
    private final int id = 41;

    private void tap(String verb) {
        widget.onReceive(c, LibraryWidget.action(c, id, books.displayed(id), verb));
    }

    @Test public void emptyWidgetOpensTheDocumentPickerAndRecreationDoesNotReopenIt() {
        Intent origin = new Intent(c, LibraryActivity.class).putExtra("widget", id);
        var controller = Robolectric.buildActivity(LibraryActivity.class, origin).setup();
        Intent picker = Shadows.shadowOf(controller.get()).getNextStartedActivityForResult().intent;
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.getAction());
        assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
        controller.recreate();
        assertNull(Shadows.shadowOf(controller.get()).getNextStartedActivityForResult());
        controller.pause().stop().destroy();
    }

    @Test public void widgetsResumeIndependentlyAndIgnoreStaleParagraphs() {
        AppWidgetManager.getInstance(c).bindAppWidgetIdIfAllowed(id, new ComponentName(c, LibraryWidget.class));
        View shelf = LibraryWidget.views(c, id).apply(c, new AppWidgetHostView(c));
        assertEquals(View.OVER_SCROLL_NEVER, shelf.findViewById(R.id.book_list).getOverScrollMode());
        assertTrue(shelf.findViewById(R.id.book_open).performClick());
        Intent add = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
        assertEquals(LibraryActivity.class.getName(), add.getComponent().getClassName());
        assertEquals(id, add.getIntExtra("widget", -1));
        String a = java.util.UUID.randomUUID().toString(), b = java.util.UUID.randomUUID().toString();
        books.prefs.edit().putString("title:" + a, "A").putInt("size:" + a, 3)
                .putString("title:" + b, "B").putInt("size:" + b, 1).apply();
        widget.onReceive(c, LibraryWidget.action(c, id, books.displayed(id), "select").putExtra("book", a));
        assertEquals(a, books.displayed(id).book());
        Intent old = LibraryWidget.action(c, id, books.displayed(id), "select").putExtra("row", 17);
        widget.onReceive(c, old);
        assertEquals(17, books.resume(a).start());
        assertEquals(0, books.displayed(id).start());
        tap("theme");
        assertTrue(books.night(id));
        assertFalse(books.night(42));
        tap("shelf");
        widget.onReceive(c, LibraryWidget.action(c, id, books.displayed(id), "select").putExtra("book", b));
        widget.onReceive(c, old);
        assertEquals(0, books.resume(b).start());
        tap("next");
        assertEquals(0, books.displayed(id).section());
        tap("shelf");
        widget.onReceive(c, LibraryWidget.action(c, id, books.displayed(id), "select").putExtra("book", a));
        assertEquals(17, books.displayed(id).start());
        tap("prev");
        assertEquals(0, books.displayed(id).start());
        tap("next");
        widget.onReceive(c, old);
        assertEquals(new Books.Place(a, 1, 0), new Books(c).resume(a));
        tap("prev");
        assertEquals(0, books.resume(a).section());
        books.save(new Books.Place(a, 2, 0), 5);
        LibraryWidget.savedInReader(c, id, a);
        assertEquals(new Books.Place(a, 2, 5), books.displayed(id));
        LibraryWidget.savedInReader(c, id, b);
        assertEquals(a, books.displayed(id).book());
        widget.onDeleted(c, new int[]{id});
        assertTrue(books.displayed(id).shelf());
        assertTrue(books.has(a));
    }

    private static void entry(ZipOutputStream zip, String path, String text) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(text.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    @Test public void importedChapterFlowsOfflineAndOnlySolidRulesBecomeGaps() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            entry(zip, "mimetype", "application/epub+zip");
            entry(zip, "META-INF/container.xml", "<container xmlns='urn:oasis:names:tc:opendocument:xmlns:container'><rootfiles>"
                    + "<rootfile full-path='book.opf' media-type='application/oebps-package+xml'/></rootfiles></container>");
            entry(zip, "book.opf", "<package xmlns='http://www.idpf.org/2007/opf' version='3.0'><metadata>"
                    + "<dc:title xmlns:dc='http://purl.org/dc/elements/1.1/'>Sunrise</dc:title></metadata><manifest>"
                    + "<item id='c' href='one.xhtml' media-type='application/xhtml+xml'/>"
                    + "<item id='strip' href='strip.png' media-type='image/png'/><item id='art' href='art.png' media-type='image/png'/>"
                    + "</manifest><spine><itemref idref='c'/></spine></package>");
            entry(zip, "one.xhtml", "<html xmlns='http://www.w3.org/1999/xhtml'><body><h2>Day one</h2>"
                    + "<p>The sun rose.</p><img src='strip.png'/><img src='art.png'/><p>Evening</p></body></html>");
            Bitmap bmp = Bitmap.createBitmap(200, 11, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(0xff23459d);
            for (String name : new String[]{"strip.png", "art.png"}) {
                if (name.equals("art.png")) bmp.setPixel(199, 10, Color.RED);
                zip.putNextEntry(new ZipEntry(name));
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, zip));
                zip.closeEntry();
            }
        }
        String key = books.add(new ByteArrayInputStream(out.toByteArray()));
        assertEquals("Sunrise", books.title(key));
        books.show(id, books.resume(key));
        BookRows.Page page = new BookRows.Page(c, new Books(c), id, books.displayed(id));
        page.onCreate();
        assertTrue(page.readable());
        assertEquals(5, page.getCount());
        FrameLayout frame = new FrameLayout(c);
        View row = page.getViewAt(2).apply(c, frame);
        assertEquals(View.GONE, row.findViewById(R.id.book_art).getVisibility());
        assertTrue(row.getPaddingTop() > 0);
        page.getViewAt(3).reapply(c, row);
        assertEquals(0, row.getPaddingTop());
        assertEquals(View.VISIBLE, row.findViewById(R.id.book_art).getVisibility());
        assertNotNull(((ImageView) row.findViewById(R.id.book_art)).getDrawable());
        page.getViewAt(4).reapply(c, row);
        assertEquals("Evening", ((TextView) row.findViewById(R.id.book_text)).getText().toString());
        assertEquals(0, books.resume(key).start());
        books.remove(key);
        assertFalse(books.file(key).exists());
        assertTrue(books.displayed(id).shelf());
        assertThrows(IOException.class, () -> books.add(new ByteArrayInputStream(new byte[12])));
        assertTrue(books.shelf().isEmpty());
    }
}
