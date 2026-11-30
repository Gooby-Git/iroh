package dev.elemore.iroh.material.game;

import dev.elemore.iroh.material.MaterialBuilder;
import dev.elemore.iroh.material.MaterialSystem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/**
 * NR-1: the walk over a stitched atlas that feeds {@link MaterialBuilder#addSprite}. Minecraft-free: the game side
 * ({@code GameAtlasSource}) supplies {@link SpriteView}s; the offline test supplies synthetic ones. One bad sprite (outside
 * the atlas, short arrays, a sidecar that failed to load) is skipped and counted, it never fails the whole reload.
 */
public final class AtlasSource {
    private AtlasSource() {}

    /** One stitched sprite. Texel arrays are ARGB, {@code w*h}, frame 0 of an animation; sidecars null when the pack has none. */
    public interface SpriteView {
        String name();
        int x();
        int y();
        int w();
        int h();
        int[] albedo();
        int[] spec();
        int[] normal();
        default int lightLevel() { return 0; }
    }

    public static final class Stats {
        public int added, skipped, withSpec, withNormal;
        @Override public String toString() {
            return added + " sprites (" + withSpec + " _s, " + withNormal + " _n), " + skipped + " skipped";
        }
    }

    public static MaterialSystem.Source of(List<? extends SpriteView> sprites, Stats stats, Consumer<String> warn) {
        return b -> {
            List<SpriteView> sorted = new ArrayList<>(sprites);
            sorted.sort(Comparator.comparing(SpriteView::name)); // deterministic ids, whatever the map order was
            for (SpriteView s : sorted) {
                try {
                    int[] sp = s.spec(), nr = s.normal();
                    b.addSprite(s.name(), s.x(), s.y(), s.w(), s.h(), s.albedo(), sp, nr, s.lightLevel());
                    stats.added++;
                    if (sp != null) stats.withSpec++;
                    if (nr != null) stats.withNormal++;
                } catch (RuntimeException e) {
                    if (stats.skipped++ == 0) warn.accept("first skipped sprite " + s.name() + ": " + e);
                }
            }
        };
    }
}
