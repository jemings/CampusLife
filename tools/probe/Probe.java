import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;

/** Draws each synthetic overlay with the platform's PdfRenderer: over the page's bitmap, and into one of its own laid over it. */
public class Probe {
    static final int K = 4;

    static void draw(String path, Bitmap on) throws Exception {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY);
                PdfRenderer pdf = new PdfRenderer(fd); PdfRenderer.Page page = pdf.openPage(0)) {
            page.render(on, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
        }
    }

    static Bitmap page(String dir) throws Exception {
        Bitmap made = Bitmap.createBitmap(200 * K, 100 * K, Bitmap.Config.ARGB_8888);
        made.eraseColor(Color.WHITE);
        draw(dir + "/page.pdf", made);
        return made;
    }

    static String at(Bitmap b) {
        StringBuilder said = new StringBuilder();
        for (int[] p : new int[][] {{100, 20}, {100, 80}, {80, 50}, {50, 50}, {150, 50}, {100, 50}, {160, 90}, {5, 5}})
            said.append(' ').append(p[0]).append(',').append(p[1]).append('=').append(Integer.toHexString(b.getPixel(p[0] * K, p[1] * K)));
        return said.toString();
    }

    static void png(String name, Bitmap b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        System.out.println("PNG " + Build.VERSION.SDK_INT + " " + name + " " + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP));
    }

    public static void main(String[] args) {
        String dir = args[0];
        System.out.println("PROBE sdk " + Build.VERSION.SDK_INT + " " + Build.FINGERPRINT);
        for (String name : new String[] {"pen", "marker", "pressure", "widths", "empty"}) {
            try {
                Bitmap one = page(dir);
                draw(dir + "/" + name + ".pdf", one);
                Bitmap own = Bitmap.createBitmap(200 * K, 100 * K, Bitmap.Config.ARGB_8888);
                draw(dir + "/" + name + ".pdf", own);
                Bitmap laid = page(dir);
                new Canvas(laid).drawBitmap(own, 0, 0, null);
                System.out.println("PROBE " + name + " on the page:" + at(one));
                System.out.println("PROBE " + name + " own, laid over:" + at(laid));
                png(name + "-on", one);
                png(name + "-laid", laid);
            } catch (Throwable failed) {
                System.out.println("PROBE " + name + " FAILED " + failed);
                failed.printStackTrace(System.out);
            }
        }
        try {
            Bitmap turned = Bitmap.createBitmap(100 * K, 200 * K, Bitmap.Config.ARGB_8888);
            turned.eraseColor(Color.WHITE);
            draw(dir + "/turned-page.pdf", turned);
            draw(dir + "/turned.pdf", turned);
            StringBuilder said = new StringBuilder();
            for (int[] p : new int[][] {{30, 160}, {23, 153}, {37, 167}, {23, 167}, {17, 160}, {30, 147}, {70, 40}})
                said.append(' ').append(p[0]).append(',').append(p[1]).append('=').append(Integer.toHexString(turned.getPixel(p[0] * K, p[1] * K)));
            System.out.println("PROBE turned:" + said);
            png("turned", turned);
        } catch (Throwable failed) {
            System.out.println("PROBE turned FAILED " + failed);
        }
        System.exit(0);
    }
}
