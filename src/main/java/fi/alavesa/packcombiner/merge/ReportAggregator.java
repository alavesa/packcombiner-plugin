package fi.alavesa.packcombiner.merge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns the per-file build entries into a compact list: files merged or clashing in the same folder between the same
 * sources become ONE line with a count (a 170,000-file pack used to print 50,000+ characters of "merged ...").
 */
final class ReportAggregator {
    private ReportAggregator() { }

    private static final int MAX_SINGLE = 60;   // lines of one single-file type before "... and N more"

    static List<PackMerger.Entry> aggregate(List<PackMerger.Entry> raw) {
        Map<String, List<PackMerger.Entry>> groups = new LinkedHashMap<>();
        List<PackMerger.Entry> out = new ArrayList<>();
        Map<String, Integer> singles = new LinkedHashMap<>();
        for (PackMerger.Entry e : raw) {
            if (e.type().equals("MERGED") || (e.type().equals("CONFLICT") && !e.detail().contains("[POST-EFFECT CONFLICT]"))) {
                String dir = e.path().contains("/") ? e.path().substring(0, e.path().lastIndexOf('/') + 1) : "";
                groups.computeIfAbsent(e.type() + "|" + dir + "|" + e.detail() + "|" + e.sources(), k -> new ArrayList<>()).add(e);
            } else {
                int n = singles.merge(e.type(), 1, Integer::sum);
                if (n <= MAX_SINGLE) out.add(e);
            }
        }
        for (var g : groups.values()) {
            PackMerger.Entry first = g.get(0);
            String dir = first.path().contains("/") ? first.path().substring(0, first.path().lastIndexOf('/') + 1) : first.path();
            if (g.size() == 1) { out.add(first); continue; }
            out.add(new PackMerger.Entry(first.type(), dir + " (" + String.format(java.util.Locale.ROOT, "%,d", g.size()) + " files)", first.detail(), first.sources()));
        }
        for (var s : singles.entrySet()) if (s.getValue() > MAX_SINGLE) out.add(new PackMerger.Entry("NOTE", "", "... and " + (s.getValue() - MAX_SINGLE) + " more " + s.getKey() + " entries (counted in the totals, see the warnings)", List.of()));
        return out;
    }
}
