package com.ishland.c2me.fake;

import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

import java.util.function.Supplier;

/** Stands in for C2ME's compiled density functions: same package prefix, same field holding the original. */
public final class FakeCompiled implements DensityFunction {
    protected final Supplier<DensityFunction> blendingFallback;

    public FakeCompiled(DensityFunction original) {
        this.blendingFallback = () -> original;
    }

    @Override public double compute(FunctionContext c) { return blendingFallback.get().compute(c); }
    @Override public void fillArray(double[] d, ContextProvider p) { blendingFallback.get().fillArray(d, p); }
    @Override public DensityFunction mapAll(Visitor v) { return this; }
    @Override public double minValue() { return blendingFallback.get().minValue(); }
    @Override public double maxValue() { return blendingFallback.get().maxValue(); }
    @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { throw new UnsupportedOperationException(); }
}
