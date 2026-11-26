package dev.elemore.iroh.anim.render;

/**
 * FWA-3: the quads of one block model exactly as the section mesher would write them for that block at rest: per vertex the
 * block-local position (model coordinates plus the state's random offset), the final colour (tint x shade x AO, RGBA in
 * memory order, what {@code VertexBuilder.vertex} receives), uv, packed light (with the FSR-Q7b sprite bit) and the packed
 * normal, in the mesher's vertex order (AO anisotropy start index applied). Plus what the overlay needs to move them:
 * the geometric face normal (for the shade ratio while rotated), the cull face, the layer the quad is written to, the
 * moving part it belongs to, and the 36-byte pack vertex context (sprite bounds, emission, block id).
 *
 * <p>Filled once per animation start ({@link AnimCapture} in game, a JSON baker in the tests); read every frame by
 * {@link AnimBatch} without allocating. Minecraft-free so the tests can build one.
 */
public final class AnimQuads {
    public int count;
    public float[] pos, uv, faceNormal, sprite;
    public int[] color, light, packedNormal;
    /** Direction.get3DDataValue() of the quad's cull face, -1 = none */
    public byte[] cull;
    /** TerrainRenderType ordinal the quad is written to (after the compact/semi-compact remap) */
    public byte[] layer;
    /** moving part index ({@link AnimParts}); 0 = the first part */
    public byte[] part;
    /** the quad's colour carries a block tint (colorIndex >= 0): redstone dust recolours these while the power animates */
    public boolean[] tinted;
    /** quad takes directional shade (BakedQuad.isShade) and was shaded (not emissive, not RT tint-only) */
    public boolean[] shaded;
    /** faces culled at rest (bit = Direction.get3DDataValue()): a quad with that cull face is not drawn at identity */
    public int culledAtRest;
    /** level.getShade(dir, true) for the 6 directions (get3DDataValue order: down, up, north, south, west, east) */
    public final float[] dirShade = {0.5f, 1f, 0.8f, 0.8f, 0.6f, 0.6f};
    public int emission, blockId = -1;
    /** block-local base of the mesher's position sum: (block & 15) + state offset, as the mesher's Vector3f holds it */
    public float baseX, baseY, baseZ;

    public AnimQuads(int capacity) {
        ensure(capacity);
    }

    public void ensure(int capacity) {
        if (pos != null && pos.length >= capacity * 12)
            return;
        int c = Math.max(4, capacity);
        pos = grow(pos, c * 12);
        uv = grow(uv, c * 8);
        faceNormal = grow(faceNormal, c * 3);
        sprite = grow(sprite, c * 4);
        color = grow(color, c * 4);
        light = grow(light, c * 4);
        packedNormal = grow(packedNormal, c);
        cull = grow(cull, c);
        layer = grow(layer, c);
        part = grow(part, c);
        shaded = grow(shaded, c);
        tinted = grow(tinted, c);
    }

    /** an empty set with the block-wide data of this one (base, shade table, emission, id, rest cull mask) */
    public AnimQuads emptyLike(int capacity) {
        AnimQuads q = new AnimQuads(capacity);
        System.arraycopy(dirShade, 0, q.dirShade, 0, 6);
        q.culledAtRest = culledAtRest;
        q.emission = emission;
        q.blockId = blockId;
        q.baseX = baseX;
        q.baseY = baseY;
        q.baseZ = baseZ;
        return q;
    }

    /** append quad k of {@code src} as part {@code part}; returns its index */
    public int copyQuad(AnimQuads src, int k, int part) {
        int i = add();
        System.arraycopy(src.pos, k * 12, pos, i * 12, 12);
        System.arraycopy(src.uv, k * 8, uv, i * 8, 8);
        System.arraycopy(src.faceNormal, k * 3, faceNormal, i * 3, 3);
        System.arraycopy(src.sprite, k * 4, sprite, i * 4, 4);
        System.arraycopy(src.color, k * 4, color, i * 4, 4);
        System.arraycopy(src.light, k * 4, light, i * 4, 4);
        packedNormal[i] = src.packedNormal[k];
        cull[i] = src.cull[k];
        layer[i] = src.layer[k];
        shaded[i] = src.shaded[k];
        tinted[i] = src.tinted[k];
        this.part[i] = (byte) part;
        return i;
    }

    /** append one quad; returns its index */
    public int add() {
        if ((count + 1) * 12 > pos.length)
            ensure(count * 2 + 4);
        return count++;
    }

    /** geometric face normal of quad q from its corners (diagonal cross product, normalised), stored in faceNormal */
    public void computeFaceNormal(int q) {
        int p = q * 12;
        float ax = pos[p + 6] - pos[p], ay = pos[p + 7] - pos[p + 1], az = pos[p + 8] - pos[p + 2];
        float bx = pos[p + 9] - pos[p + 3], by = pos[p + 10] - pos[p + 4], bz = pos[p + 11] - pos[p + 5];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float l = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (l < 1e-12f) { nx = 0; ny = 1; nz = 0; l = 1; }
        faceNormal[q * 3] = nx / l;
        faceNormal[q * 3 + 1] = ny / l;
        faceNormal[q * 3 + 2] = nz / l;
    }

    /** blended directional shade of a unit normal (weights n^2 per axis, the per-direction values of the dimension) */
    public float shadeOf(double nx, double ny, double nz) {
        return (float) (nx * nx * (nx < 0 ? dirShade[4] : dirShade[5]) + ny * ny * (ny < 0 ? dirShade[0] : dirShade[1])
                + nz * nz * (nz < 0 ? dirShade[2] : dirShade[3]));
    }

    private static float[] grow(float[] a, int n) { float[] b = new float[n]; if (a != null) System.arraycopy(a, 0, b, 0, Math.min(a.length, n)); return b; }
    private static int[] grow(int[] a, int n) { int[] b = new int[n]; if (a != null) System.arraycopy(a, 0, b, 0, Math.min(a.length, n)); return b; }
    private static byte[] grow(byte[] a, int n) { byte[] b = new byte[n]; if (a != null) System.arraycopy(a, 0, b, 0, Math.min(a.length, n)); return b; }
    private static boolean[] grow(boolean[] a, int n) { boolean[] b = new boolean[n]; if (a != null) System.arraycopy(a, 0, b, 0, Math.min(a.length, n)); return b; }
}
