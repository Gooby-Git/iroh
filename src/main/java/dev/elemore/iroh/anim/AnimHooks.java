package dev.elemore.iroh.anim;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.HashMap;
import java.util.List;

/**
 * FWA-1: the Minecraft side of the trigger. {@code ClientLevel.sendBlockUpdated} (see mixin.anim.ClientLevelAnimM) fires for
 * every client-side block change, including each entry of a multi-block update packet, so one hook covers them all.
 * Plans go to {@link AnimSink}; with no renderer installed the hook has already returned in {@link AnimRuntime#active()}.
 */
public final class AnimHooks {
    private AnimHooks() {}

    /** Receives plans; FWA-3's renderer installs itself here. */
    public interface AnimSink { void accept(BlockPos pos, List<AnimPlan> plans); }

    private static volatile AnimSink sink;

    public static void setSink(AnimSink s) { sink = s; }

    public static void onBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState) {
        if (!AnimRuntime.active() || oldState == newState) return;
        dev.elemore.iroh.anim.inst.InstLayer.blockChanged(pos, oldState, newState); // FWA-6: swinging chains / lanterns
        AnimSink out = sink;
        if (out == null) return;
        AnimState o = toState(oldState), n = toState(newState);
        if (o.kind() == AnimKind.NONE && n.kind() == AnimKind.NONE) return;
        var cam = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        double dx = pos.getX() + 0.5 - cam.x, dy = pos.getY() + 0.5 - cam.y, dz = pos.getZ() + 0.5 - cam.z;
        List<AnimPlan> plans = AnimDecider.decide(o, n, AnimSettings.of(dev.elemore.iroh.config.IrohOptions.config()), dx * dx + dy * dy + dz * dz);
        if (!plans.isEmpty()) out.accept(pos, plans);
    }

    public static AnimState toState(BlockState st) {
        Block b = st.getBlock();
        String id = BuiltInRegistries.BLOCK.getKey(b).toString();
        AnimKind k = AnimRegistry.kindOf(b, id);
        if (k == AnimKind.NONE) return new AnimState(id, k, java.util.Map.of());
        HashMap<String, String> m = new HashMap<>();
        for (Property<?> p : st.getProperties()) m.put(p.getName(), st.getValue(p).toString().toLowerCase(java.util.Locale.ROOT));
        return new AnimState(id, k, m);
    }
}
