package dev.elemore.iroh.material;

/** NR-4: which resource-pack PBR layout the {@code _s} / {@code _n} sidecars use. AUTO resolves to LabPBR 1.3 (the dominant format). */
public enum PbrFormat {
    AUTO, LAB_PBR, OLD_PBR;

    public static PbrFormat parse(String s) {
        if (s == null) return AUTO;
        switch (s.trim().toLowerCase(java.util.Locale.ROOT).replace("_", "").replace("-", "")) {
            case "labpbr": case "lab": case "labpbr13": return LAB_PBR;
            case "oldpbr": case "old": case "seus": return OLD_PBR;
            default: return AUTO;
        }
    }

    public PbrFormat resolved() {
        return this == AUTO ? LAB_PBR : this;
    }
}
