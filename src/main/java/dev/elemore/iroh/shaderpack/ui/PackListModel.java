package dev.elemore.iroh.shaderpack.ui;

import dev.elemore.iroh.shaderpack.PackCapability;
import dev.elemore.iroh.shaderpack.PackCapability.Status;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * UI-PACKS: the rows of the shader pack list, built from {@link PackCapability#scan} entries. Pure data (no Minecraft
 * classes) so the list logic is unit-tested headless. Row 0 is always "None"; every pack follows in the scan order
 * (case-insensitive by name). A refused pack is listed but not selectable and carries its reasons; a pack that loads
 * with warnings is selectable and carries the warnings for the tooltip.
 */
public final class PackListModel {

    /** @param id the pack's file name in the shaderpacks folder (the config value), null for the "None" row */
    public record Row(String id, String label, Status status, List<String> notes, boolean selectable, boolean selected) {
        public boolean isNone() {
            return id == null;
        }

        public boolean warns() {
            return status == Status.WARNINGS;
        }

        public boolean refused() {
            return status == Status.REFUSED;
        }
    }

    private final List<Row> rows;
    private final String selectedId;

    private PackListModel(List<Row> rows, String selectedId) {
        this.rows = rows;
        this.selectedId = selectedId;
    }

    /** @param selected the config's shaderPack ("" or null = none) */
    public static PackListModel build(List<PackCapability.Entry> entries, String selected) {
        String sel = selected == null || selected.isBlank() ? null : selected;
        List<PackCapability.Entry> sorted = new ArrayList<>(entries);
        sorted.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        List<Row> rows = new ArrayList<>();
        boolean found = false;
        for (PackCapability.Entry e : sorted) {
            PackCapability.Verdict v = e.verdict();
            boolean on = e.name().equals(sel);
            found |= on;
            List<String> notes = switch (v.status()) {
                case REFUSED -> List.copyOf(v.refusals());
                case WARNINGS -> List.copyOf(v.warnings());
                case SUPPORTED -> List.of();
            };
            rows.add(new Row(e.name(), displayName(e.name()), v.status(), notes, v.loads(), on && v.loads()));
        }
        // a saved selection whose pack is gone (or refused) is not "selected": the list shows None as current
        List<Row> out = new ArrayList<>();
        boolean anySelected = rows.stream().anyMatch(Row::selected);
        out.add(new Row(null, "", null, List.of(), true, !anySelected));
        out.addAll(rows);
        return new PackListModel(out, anySelected ? sel : null);
    }

    public List<Row> rows() {
        return rows;
    }

    /** the id of the selected pack, null = None */
    public String selectedId() {
        return selectedId;
    }

    public Row byId(String id) {
        for (Row r : rows)
            if ((id == null && r.id() == null) || (id != null && id.equals(r.id())))
                return r;
        return null;
    }

    /** a new model with the given row selected; a refused or unknown row changes nothing */
    public PackListModel select(String id) {
        Row r = byId(id);
        if (r == null || !r.selectable())
            return this;
        List<Row> out = new ArrayList<>();
        for (Row o : rows)
            out.add(new Row(o.id(), o.label(), o.status(), o.notes(), o.selectable(), o == r));
        return new PackListModel(out, id);
    }

    /** a pack file name without its .zip */
    public static String displayName(String id) {
        return id.toLowerCase(Locale.ROOT).endsWith(".zip") ? id.substring(0, id.length() - 4) : id;
    }
}
