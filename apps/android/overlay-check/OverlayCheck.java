import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import java.io.File;

/**
 * Whether this Android's PdfRenderer draws an overlay as the Hub means it (HARNESS "overlay"), the way the app's PdfView
 * draws one: over the page, on the page's own bitmap. The JVM tests cannot tell, as Robolectric has no PdfRenderer. The
 * fixtures are synthetic; the overlays are what campuslife_hub.extract.overlay drew.
 */
public class OverlayCheck {
    /** Pixels a point. */
    static final int K = 4;

    /** An overlay, the page under it, the size it shows at, and the color each point then has, as {x, y, ARGB}. */
    record Case(String overlay, String page, int width, int height, long[][] colors) {}

    static final Case[] CASES = {
        // An opaque line and a dot; what they leave free is the page.
        new Case("pen", "page", 200, 100, new long[][] {{100, 20, 0xffff0000L}, {100, 80, 0xff0000ffL}, {50, 50, 0xff000000L}, {5, 5, 0xffffffffL}}),
        // A highlighter that goes back over itself: once over white, and the black and blue under it still show.
        new Case("marker", "page", 200, 100, new long[][] {{80, 50, 0xffffff7fL}, {50, 50, 0xff808000L}, {100, 50, 0xff80807fL}, {100, 20, 0xffffffffL}}),
        // Opacity that changes along the stroke (a soft mask), and an opaque line after it, which the mask must not reach.
        new Case("pressure", "page", 200, 100, new long[][] {{80, 50, 0xffbcddbcL}, {50, 50, 0xff001800L}, {150, 50, 0xff003700L}, {160, 90, 0xffff0000L}}),
        new Case("widths", "page", 200, 100, new long[][] {{50, 50, 0xff800080L}, {150, 50, 0xff800080L}, {160, 90, 0xffffffffL}}),
        new Case("empty", "page", 200, 100, new long[][] {{50, 50, 0xff000000L}, {100, 50, 0xff0000ffL}, {5, 5, 0xffffffffL}}),
        // A page with a CropBox, turned a quarter: the dot is in the middle of the square it was put on.
        new Case("turned", "turned-page", 100, 200, new long[][] {{30, 160, 0xffff0000L}, {23, 153, 0xff000000L}, {37, 167, 0xff000000L}, {17, 160, 0xffffffffL}, {30, 147, 0xffffffffL}}),
    };

    static void draw(File pdf, Bitmap on) throws Exception {
        try (ParcelFileDescriptor file = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer renderer = new PdfRenderer(file);
                PdfRenderer.Page page = renderer.openPage(0)) {
            page.render(on, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
        }
    }

    static boolean near(int is, int wanted) {
        for (int shift = 0; shift < 32; shift += 8) if (Math.abs((is >>> shift & 0xff) - (wanted >>> shift & 0xff)) > 3) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        File fixtures = new File(args[0]);
        int wrong = 0;
        for (Case each : CASES) {
            Bitmap shown = Bitmap.createBitmap(each.width * K, each.height * K, Bitmap.Config.ARGB_8888);
            shown.eraseColor(Color.WHITE);
            draw(new File(fixtures, each.page + ".pdf"), shown);
            draw(new File(fixtures, each.overlay + ".pdf"), shown);
            for (long[] point : each.colors) {
                int is = shown.getPixel((int) point[0] * K, (int) point[1] * K);
                boolean right = near(is, (int) point[2]);
                if (!right) wrong++;
                System.out.printf("%s %s at %d,%d: %08x, wanted %08x%n", right ? "ok" : "WRONG", each.overlay, point[0], point[1], is, (int) point[2]);
            }
        }
        System.out.println("OVERLAYS on Android " + Build.VERSION.RELEASE + ": " + (wrong == 0 ? "as the Hub means them" : wrong + " colors wrong"));
        System.exit(wrong == 0 ? 0 : 1);
    }
}
