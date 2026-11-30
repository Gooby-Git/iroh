package dev.elemore.iroh.shaderpack.runtime;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * IRIS-4b: the pack id of a block STATE (block.properties with property filters, Iris BlockMaterialMapping semantics:
 * first matching entry in file order, exact value compare by Property.getName). Used by the mesher (mc_Entity.x), the
 * block-entity id, the animation overlay and currentSelectedBlockId. -1 when no pack is loaded or the state is not
 * listed.
 */
public final class PackBlockStates {

    private PackBlockStates() {}

    public static int id(BlockState s) {
        return PackStartup.blockId(s, () -> BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString(), k -> value(s, k));
    }

    static String value(BlockState s, String key) {
        Property<?> p = s.getBlock().getStateDefinition().getProperty(key);
        return p == null ? null : name(p, s);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static String name(Property p, BlockState s) {
        return p.getName(s.getValue(p));
    }
}
