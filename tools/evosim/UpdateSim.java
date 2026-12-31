import com.authrec.Releases;
import com.authrec.Releases.Release;
import java.util.*;

/** Which releases "Check for updates" offers (com.authrec.Releases), against what it should. */
public class UpdateSim {
    static int bad = 0;

    static void check(String what, Object got, Object want) {
        boolean ok = Objects.equals(got, want);
        if (!ok) bad++;
        System.out.println((ok ? "ok    " : "WRONG ") + what + " → " + got + (ok ? "" : ", should be " + want));
    }

    static void order(String older, String newer) {
        check(older + " < " + newer, Releases.INSTANCE.compare(older, newer) < 0 && Releases.INSTANCE.compare(newer, older) > 0, true);
    }

    static List<Release> list(String... tags) {
        List<Release> l = new ArrayList<>();
        for (String t : tags) l.add(new Release(t, t.contains("-"), "", "", "", "", 1, null));
        return l;
    }

    static void offers(String installed, String want, String... tags) {
        StringJoiner s = new StringJoiner(" ");
        for (Release r : Releases.INSTANCE.offers(list(tags), installed)) s.add(r.getTag());
        check(installed + " of " + String.join(" ", tags), s.toString(), want);
    }

    public static void main(String[] a) {
        order("1.0.2", "v1.0.3");
        order("v1.0.9", "1.0.10");
        order("1.0.3-pre", "1.0.3");
        order("1.0.2", "1.0.3-pre");
        order("1.0.3-pre", "1.0.3-pre2");
        order("1.0.3-pre9", "1.0.3-pre10");
        order("1.0", "1.0.1");
        check("1.0 = v1.0.0", Releases.INSTANCE.compare("1.0", "v1.0.0"), 0);
        String[] now = {"v1.0.2", "v1.0.2-pre", "v1.0.1", "v1.0.1-pre", "v1.0.0", "v0.9.3"};
        offers("1.0.2", "", now);
        offers("1.0.2-pre", "v1.0.2", now);
        offers("1.0.1", "v1.0.2", now);                       // not the pre-release that came before it
        offers("1.0.3-pre", "", now);                         // newer than anything out
        String[] next = {"v1.0.3-pre", "v1.0.2", "v1.0.2-pre", "v1.0.1"};
        offers("1.0.2", "v1.0.3-pre", next);
        offers("1.0.1", "v1.0.2 v1.0.3-pre", next);
        offers("1.0.3-pre", "v1.0.3", "v1.0.2", "v1.0.3", "v1.0.3-pre");  // whatever GitHub's order is
        offers("1.0.2", "");
        check("notes", Releases.INSTANCE.plainNotes("Less **heat**.\r\n\r\n**Install:** download `A.apk` below\nand open it.\r\n\r\n## New\r\n- a [link](https://x.y/z)\r\n- `code`, *slanted*, 2*3*4"),
            "Less heat.\n\nNew\n• a link\n• code, slanted, 2*3*4");
        System.out.println(bad == 0 ? "all as they should be" : bad + " wrong");
        System.exit(bad == 0 ? 0 : 1);
    }
}
