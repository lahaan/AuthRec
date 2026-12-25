import com.authrec.camera.Lens;
import com.authrec.camera.LensProbe;
import java.util.*;

/** What the app calls the lenses of phones we have lists of, and which of them the zoom goes to (LensProbe.nameAll). */
public class LensSim {
    static Lens back(String id, double mm, int w, int h, double closest) { return new Lens(id, null, false, (float) mm, w, h, "", 1f, false, (float) closest); }
    static Lens route(String open, String phys, double mm, int w, int h, double zoom, double closest) { return new Lens(open, phys, false, (float) mm, w, h, "", (float) zoom, false, (float) closest); }
    static Lens front(int w, int h) { return new Lens("1", null, true, 21f, w, h, "", 1f, false, 0f); }
    static int wrong = 0;

    static void phone(String name, String expected, Lens... lenses) {
        List<Lens> all = Arrays.asList(lenses);
        LensProbe.Companion.nameAll(all);
        StringBuilder b = new StringBuilder();
        for (Lens l : all) b.append(b.length() > 0 ? ", " : "").append(l.getLabel()).append(l.getFront() || l.getZooms() ? "" : " (own button only)");
        boolean ok = b.toString().equals(expected);
        if (!ok) wrong++;
        System.out.println((ok ? "ok     " : "WRONG  ") + name + ": " + b + (ok ? "" : "\n       expected: " + expected));
    }

    public static void main(String[] a) {
        // Measured on the phones (dumpcams / Send diagnostics).
        phone("Xiaomi 12", "1x, Front, 0.7x, Macro (own button only)", back("0", 23.6, 4096, 3072, 10), front(3264, 2448), back("2", 15.6, 4208, 3120, 0), back("3", 48.9, 2592, 1944, 33.3));
        phone("Xiaomi 14", "1x, 0.6x, 2.6x, 2.6x (backup AF), Front", back("0", 23, 4096, 3072, 10), back("3", 14, 4096, 3072, 0), route("5", "4", 60, 4080, 3072, 2.6, 5), back("4", 60, 4080, 3072, 5), front(3264, 2448));
        phone("Xiaomi 15 Ultra (its 0.6x focuses to 5 cm)", "1x, Front, 0.6x, 3x, 4.1x", back("0", 23, 4096, 3072, 6.67), front(3264, 2448), route("0", "3", 14, 4096, 3072, 0.61, 20), route("0", "4", 69, 4096, 3072, 3.01, 10), route("0", "5", 95, 4080, 3072, 4.12, 2));
        phone("POCO M6 Pro (2 MP extra, fixed focus)", "1x, Front, 0.6x, 1x 2MP (own button only)", back("0", 24, 4624, 3472, 10), front(4640, 3488), back("2", 15, 3264, 2448, 0), back("3", 24.2, 1600, 1200, 0));
        // Made up after what phones have.
        phone("8 MP telephoto on a 12 MP main", "1x, 2x", back("0", 25, 4000, 3000, 10), back("2", 50, 3264, 2448, 4));
        phone("10 MP 3x and 10x", "1x, 0.5x, 3x, 10x", back("0", 23, 4000, 3000, 8), back("1", 12, 4000, 3000, 30), back("2", 69, 3648, 2736, 5), back("3", 230, 3648, 2736, 1.2));
        phone("5 MP macro without a focus distance", "1x, 2x (own button only)", back("0", 24, 4096, 3072, 10), back("2", 48, 2592, 1944, 0));
        phone("a telephoto that also does close-ups (10 cm)", "1x, 3x", back("0", 23, 4096, 3072, 10), back("2", 69, 4096, 3072, 10));
        phone("two macros", "1x, Macro (own button only), Macro 2MP (own button only)", back("0", 24, 4096, 3072, 10), back("2", 50, 2592, 1944, 33), back("3", 24, 1600, 1200, 25));
        System.out.println(wrong == 0 ? "all as expected" : wrong + " not as expected");
        if (wrong > 0) System.exit(1);
    }
}
