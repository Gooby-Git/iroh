package dev.elemore.iroh.anim.inst;

/**
 * FWA-6: what one section build found for the permanent layer: every swing candidate of the section (upright chains,
 * hanging lanterns), whether the build left it out of the mesh for the instanced layer, and its light as the build saw
 * it. Written by a mesh worker (BuildTask), read on the render thread when the build lands. Only builds of sections that
 * contain candidates allocate one.
 */
public final class InstScan {
    public int n;
    /** AnimSectionMask local index (x | z << 4 | y << 8) */
    public short[] idx = new short[8];
    /** InstRules.CHAIN or InstRules.LANTERN */
    public byte[] code = new byte[8];
    /** model id the build used (-1: none known to the worker) */
    public int[] model = new int[8];
    /** packed light int (LightTexture.pack layout) at the block */
    public int[] light = new int[8];
    /** the build left it out of the mesh: it is drawn by the instanced layer from this build on */
    public boolean[] inst = new boolean[8];
    /** the block state (opaque here: the core never looks inside) */
    public Object[] state = new Object[8];

    public void add(int localIdx, int code, int model, int light, boolean instanced, Object state) {
        if (n == idx.length) {
            int c = n * 2;
            idx = java.util.Arrays.copyOf(idx, c);
            this.code = java.util.Arrays.copyOf(this.code, c);
            this.model = java.util.Arrays.copyOf(this.model, c);
            this.light = java.util.Arrays.copyOf(this.light, c);
            inst = java.util.Arrays.copyOf(inst, c);
            this.state = java.util.Arrays.copyOf(this.state, c);
        }
        idx[n] = (short) localIdx;
        this.code[n] = (byte) code;
        this.model[n] = model;
        this.light[n] = light;
        inst[n] = instanced;
        this.state[n] = state;
        n++;
    }
}
