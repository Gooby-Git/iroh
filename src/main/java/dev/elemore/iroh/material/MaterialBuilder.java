package dev.elemore.iroh.material;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * NR-4: builds a {@link MaterialSnapshot} while the block atlas is stitched. Call {@link #addSprite} once per sprite
 * (position and size in the atlas, albedo texels, optional {@code _s} / {@code _n} sidecar texels), then {@link #build}.
 * Build-time code: allocation is fine here, it runs once per resource reload and never per frame.
 * <p>
 * Sources, first match wins, per plane: the pack's sidecar (LabPBR 1.3, or OldPBR converted to the LabPBR layout so the
 * shaders keep one decode path); the vanilla heuristic table ({@link VanillaHeuristics}) for the specular plane; generated
 * normals ({@link GeneratedNormals}, switchable) for the normal plane; flat defaults.
 */
public final class MaterialBuilder {
    private final MaterialSettings settings;
    private final int atlasW, atlasH;
    private final int[] specPlane, normalPlane;
    private final List<String> names = new ArrayList<>();
    private final List<int[]> rects = new ArrayList<>();
    private final List<MaterialRecord> spriteRecords = new ArrayList<>();
    private final LabPbr.Specular spec = new LabPbr.Specular();
    private final LabPbr.Normal nrm = new LabPbr.Normal();

    public MaterialBuilder(MaterialSettings settings, int atlasW, int atlasH) {
        if (atlasW <= 0 || atlasH <= 0) throw new IllegalArgumentException("atlas size " + atlasW + "x" + atlasH);
        this.settings = settings;
        this.atlasW = atlasW; this.atlasH = atlasH;
        specPlane = settings.planes() ? new int[atlasW * atlasH] : null;
        normalPlane = settings.planes() ? new int[atlasW * atlasH] : null;
    }

    /**
     * @param albedo     ARGB texels, {@code w * h}
     * @param specTexels pack {@code _s} texels or null
     * @param nrmTexels  pack {@code _n} texels or null
     * @param lightLevel the vanilla light emission of the block this sprite belongs to (0 if unknown)
     * @return the sprite id
     */
    public int addSprite(String name, int x, int y, int w, int h, int[] albedo, int[] specTexels, int[] nrmTexels, int lightLevel) {
        if (x < 0 || y < 0 || w <= 0 || h <= 0 || x + w > atlasW || y + h > atlasH) throw new IllegalArgumentException("sprite " + name + " outside the atlas");
        int n = w * h;
        if (albedo.length < n || (specTexels != null && specTexels.length < n) || (nrmTexels != null && nrmTexels.length < n)) throw new IllegalArgumentException("sprite " + name + " texel arrays too short");
        boolean old = settings.format().resolved() == PbrFormat.OLD_PBR;
        MaterialRecord heur = settings.heuristics() ? VanillaHeuristics.forSprite(name, lightLevel, true) : MaterialRecord.DEFAULT;
        boolean masked = VanillaHeuristics.maskedEmitter(name);

        int[] s = new int[n], nn = new int[n];
        for (int i = 0; i < n; i++) {
            if (specTexels != null) s[i] = old ? oldToLab(specTexels[i], albedo[i]) : specTexels[i];
            else s[i] = settings.heuristics() ? VanillaHeuristics.specTexel(heur, masked, albedo[i]) : LabPbr.encodeSpec(0, 10, 0, 255);
        }
        boolean genNormal = false;
        if (nrmTexels != null) {
            for (int i = 0; i < n; i++) nn[i] = old ? oldNormalToLab(nrmTexels[i]) : nrmTexels[i];
        } else if (settings.generatedNormals()) {
            GeneratedNormals.generate(albedo, 0, w, h, settings.normalStrength(), nn, 0);
            genNormal = true;
        } else {
            java.util.Arrays.fill(nn, LabPbr.FLAT_NORMAL);
        }
        MaterialRecord r = summarize(s, nn, n, heur, specTexels != null, nrmTexels != null, genNormal, old);
        if (settings.planes()) {
            for (int row = 0; row < h; row++) {
                System.arraycopy(s, row * w, specPlane, (y + row) * atlasW + x, w);
                System.arraycopy(nn, row * w, normalPlane, (y + row) * atlasW + x, w);
            }
        }
        names.add(name); rects.add(new int[]{x, y, w, h}); spriteRecords.add(r);
        return names.size() - 1;
    }

    private static int oldToLab(int oldS, int albedoArgb) {
        int sm = oldS >> 16 & 255, g = oldS >> 8 & 255, b = oldS & 255;
        return LabPbr.encodeSpec(sm, g >= 128 ? 255 : 10, 0, b == 0 ? 255 : Math.min(254, b));
    }

    private static int oldNormalToLab(int oldN) {
        LabPbr.Normal t = new LabPbr.Normal();
        LabPbr.decodeNormalOld(oldN, t);
        return LabPbr.encodeNormal(t.x, t.y, 255, Math.round(t.height * 255f));
    }

    /** Per-sprite record: means over the texels of the planes plus the heuristic classification flags. */
    private MaterialRecord summarize(int[] s, int[] nn, int n, MaterialRecord heur, boolean packSpec, boolean packNormal, boolean genNormal, boolean old) {
        double sm = 0, f0 = 0, sss = 0, por = 0, ao = 0, em = 0, nStr = 0;
        int emMax = 0, emCount = 0, metalCount = 0, hMin = 255, hMax = 0;
        int[] metalHist = new int[10];
        for (int i = 0; i < n; i++) {
            LabPbr.decodeSpec(s[i], 0, 0, 0, spec);
            sm += spec.smoothness; f0 += spec.metalness == 0f ? spec.f0g : 0; sss += spec.sss; por += spec.porosity;
            int e = Math.round(spec.emission * 255f);
            if (e > 0) { emCount++; emMax = Math.max(emMax, e); }
            if (spec.metalness > 0f) { metalCount++; metalHist[spec.metalId]++; }
            LabPbr.decodeNormal(nn[i], nrm);
            ao += nrm.ao;
            int hh = nn[i] >>> 24; hMin = Math.min(hMin, hh); hMax = Math.max(hMax, hh);
        }
        double inv = 1.0 / n;
        int metal = 0, flags = heur.flags() & (MaterialRecord.F_WATER | MaterialRecord.F_GLASS | MaterialRecord.F_ICE | MaterialRecord.F_FOLIAGE | MaterialRecord.F_HEURISTIC);
        if (metalCount * 2 > n) {
            int best = 1;
            for (int m = 1; m < 10; m++) if (metalHist[m] > metalHist[best]) best = m;
            metal = best; flags |= MaterialRecord.F_METAL;
        }
        if (!packSpec && !settings.heuristics()) flags &= ~MaterialRecord.F_HEURISTIC;
        if (packSpec) flags &= ~MaterialRecord.F_HEURISTIC;
        flags |= MaterialRecord.F_HAS_SPEC;
        if (packNormal) flags |= MaterialRecord.F_HAS_NORMAL;
        if (genNormal) flags |= MaterialRecord.F_GEN_NORMAL;
        if (old) flags |= MaterialRecord.F_OLD_PBR;
        int er = 0, eg = 0, eb = 0;
        if (emMax > 0) {
            flags |= MaterialRecord.F_EMISSIVE;
            if (!packSpec && (heur.flags() & MaterialRecord.F_EMISSION_TINT) != 0) { flags |= MaterialRecord.F_EMISSION_TINT; er = heur.emR(); eg = heur.emG(); eb = heur.emB(); }
        }
        int pom = packNormal && hMax > hMin ? 128 : 0;
        int nStrength = genNormal ? Math.min(255, Math.round(settings.normalStrength() * 128f)) : (packNormal ? 255 : 0);
        int sssByte = (int) Math.round(sss * inv * 255.0);
        return new MaterialRecord((int) Math.round(sm * inv * 255.0), (int) Math.round(f0 * inv * 255.0), metal, emMax,
                sssByte, (int) Math.round(por * inv * 255.0), (int) Math.round(ao * inv * 255.0), pom,
                flags, Math.round(emCount * 255f / n), nStrength, packSpec ? 50 : heur.ior(), er, eg, eb);
    }

    public MaterialSnapshot build() {
        int spriteCount = names.size();
        int minDim = 16;
        for (int[] r : rects) minDim = Math.min(minDim, Math.min(r[2], r[3]));
        int cell = Integer.highestOneBit(Math.max(1, minDim));
        while (((long) (atlasW + cell - 1) / cell) * ((atlasH + cell - 1) / cell) > (1 << 22)) cell <<= 1;
        int gridW = (atlasW + cell - 1) / cell, gridH = (atlasH + cell - 1) / cell;

        Map<MaterialRecord, Integer> ids = new HashMap<>();
        List<MaterialRecord> table = new ArrayList<>();
        table.add(MaterialRecord.DEFAULT); ids.put(MaterialRecord.DEFAULT, 0);
        int[] spriteMat = new int[spriteCount];
        int overflow = 0;
        for (int i = 0; i < spriteCount; i++) {
            MaterialRecord r = spriteRecords.get(i);
            Integer id = ids.get(r);
            if (id == null) {
                if (table.size() > MaterialIds.MAX) { overflow++; spriteMat[i] = MaterialIds.DEFAULT; continue; }
                id = table.size(); table.add(r); ids.put(r, id);
            }
            spriteMat[i] = id;
        }
        short[] map = MaterialSnapshot.zeros(gridW * gridH);
        boolean[] claimed = new boolean[gridW * gridH];
        int conflicts = 0;
        for (int i = 0; i < spriteCount; i++) {
            int[] r = rects.get(i);
            int cy0 = r[1] / cell, cy1 = (r[1] + r[3] - 1) / cell, cx0 = r[0] / cell, cx1 = (r[0] + r[2] - 1) / cell;
            for (int cy = cy0; cy <= cy1; cy++) {
                int midY = cy * cell + cell / 2;
                if (midY < r[1] || midY >= r[1] + r[3]) continue;
                for (int cx = cx0; cx <= cx1; cx++) {
                    int midX = cx * cell + cell / 2;
                    if (midX < r[0] || midX >= r[0] + r[2]) continue;
                    int idx = cy * gridW + cx;
                    if (claimed[idx]) { conflicts++; continue; }
                    claimed[idx] = true;
                    map[idx] = (short) spriteMat[i];
                }
            }
        }
        int[] words = new int[table.size() * MaterialIds.RECORD_INTS];
        for (int i = 0; i < table.size(); i++) table.get(i).pack(words, i);
        return new MaterialSnapshot(atlasW, atlasH, cell, gridW, gridH, words, table.size(), map, names.toArray(new String[0]), spriteMat,
                specPlane, normalPlane, overflow, conflicts);
    }
}
