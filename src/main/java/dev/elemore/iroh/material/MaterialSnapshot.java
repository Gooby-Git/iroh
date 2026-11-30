package dev.elemore.iroh.material;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * NR-4: one immutable result of an atlas stitch: the material table, the cell map from atlas position to material id, the
 * sprite names, and (optionally) the {@code _s} / {@code _n} atlas planes in LabPBR layout. Everything per-frame is an array
 * read: {@link #materialAt}, {@link #table}, {@link #cellMap}. The arrays are handed to the GPU upload as they are and must
 * not be modified.
 * <p>
 * GPU contract (NR-1 binds these): table = {@code uvec4 materials[]} ({@link MaterialRecord} layout) of
 * {@link #materialCount()} records; cell map = {@code uint16} grid of {@link #gridW()} x {@link #gridH()} cells of
 * {@link #cell()} atlas texels, material id of {@code (u, v)} = {@code map[(v / cell) * gridW + u / cell]}; planes = RGBA8
 * with the albedo atlas layout (same size), the ARGB ints below are {@code a << 24 | r << 16 | g << 8 | b}.
 */
public final class MaterialSnapshot {
    public static final MaterialSnapshot EMPTY = emptySnapshot();

    private static MaterialSnapshot emptySnapshot() {
        int[] t = new int[MaterialIds.RECORD_INTS];
        MaterialRecord.DEFAULT.pack(t, 0);
        return new MaterialSnapshot(0, 0, 1, 0, 0, t, 1, new short[0], new String[0], new int[0], null, null, 0, 0);
    }

    private final int atlasW, atlasH, cell, gridW, gridH, materialCount, overflowSprites, conflictCells;
    private final int[] table;
    private final short[] cellMap;
    private final String[] names;
    private final int[] spriteMaterial;
    private final int[] specPlane, normalPlane;
    private final Map<String, Integer> byName = new HashMap<>();
    private final MaterialRecord[] records;

    MaterialSnapshot(int atlasW, int atlasH, int cell, int gridW, int gridH, int[] table, int materialCount, short[] cellMap, String[] names,
                     int[] spriteMaterial, int[] specPlane, int[] normalPlane, int overflowSprites, int conflictCells) {
        this.atlasW = atlasW; this.atlasH = atlasH; this.cell = cell; this.gridW = gridW; this.gridH = gridH;
        this.table = table; this.materialCount = materialCount; this.cellMap = cellMap; this.names = names;
        this.spriteMaterial = spriteMaterial; this.specPlane = specPlane; this.normalPlane = normalPlane;
        this.overflowSprites = overflowSprites; this.conflictCells = conflictCells;
        for (int i = 0; i < names.length; i++) byName.put(names[i], i);
        this.records = new MaterialRecord[materialCount];
        for (int i = 0; i < materialCount; i++) records[i] = MaterialRecord.unpack(table, i);
    }

    public int atlasW() { return atlasW; }
    public int atlasH() { return atlasH; }
    public int cell() { return cell; }
    public int gridW() { return gridW; }
    public int gridH() { return gridH; }
    public int materialCount() { return materialCount; }
    public int spriteCount() { return names.length; }
    /** sprites that did not get their own material because the 16-bit id space was full (they use DEFAULT) */
    public int overflowSprites() { return overflowSprites; }
    /** grid cells claimed by two sprites (sprites smaller than a cell); the first one keeps the cell */
    public int conflictCells() { return conflictCells; }
    public int[] table() { return table; }
    public short[] cellMap() { return cellMap; }
    /** {@code _s} plane in LabPBR layout (atlas size), or null when planes are off */
    public int[] specPlane() { return specPlane; }
    /** {@code _n} plane in LabPBR layout (atlas size), or null when planes are off */
    public int[] normalPlane() { return normalPlane; }

    /** Material id at an atlas texel; DEFAULT outside the atlas. No allocation. */
    public int materialAt(int u, int v) {
        if (u < 0 || v < 0 || u >= atlasW || v >= atlasH) return MaterialIds.DEFAULT;
        return cellMap[(v / cell) * gridW + u / cell] & 0xFFFF;
    }

    public MaterialRecord record(int materialId) {
        return materialId < 0 || materialId >= materialCount ? records[0] : records[materialId];
    }

    /** Sprite id by name, or -1 (reload-time lookup, not per frame). */
    public int spriteId(String name) {
        Integer i = byName.get(name);
        return i == null ? -1 : i;
    }

    public String spriteName(int spriteId) { return names[spriteId]; }

    public int materialOfSprite(int spriteId) {
        return spriteId < 0 || spriteId >= spriteMaterial.length ? MaterialIds.DEFAULT : spriteMaterial[spriteId];
    }

    /** Bytes the GPU copies of this snapshot take: table + map + planes. */
    public long gpuBytes() {
        if (names.length == 0 && cellMap.length == 0) return 0;
        return (long) materialCount * MaterialIds.RECORD_BYTES + (long) cellMap.length * 2
                + (specPlane == null ? 0 : (long) specPlane.length * 4) + (normalPlane == null ? 0 : (long) normalPlane.length * 4);
    }

    @Override public String toString() {
        return "MaterialSnapshot[" + names.length + " sprites, " + materialCount + " materials, cell " + cell + ", grid " + gridW + "x" + gridH
                + ", " + (gpuBytes() >> 10) + " KiB, overflow " + overflowSprites + ", conflicts " + conflictCells + "]";
    }

    static short[] zeros(int n) {
        short[] s = new short[n];
        Arrays.fill(s, (short) 0);
        return s;
    }
}
