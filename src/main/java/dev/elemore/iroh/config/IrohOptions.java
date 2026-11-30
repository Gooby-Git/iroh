package dev.elemore.iroh.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.network.chat.Component;
import net.vulkanmod.config.Config;
import net.vulkanmod.config.video.VideoModeSet;
import dev.elemore.iroh.tier.RenderTier;
import dev.elemore.iroh.tier.TierGate;
import dev.elemore.iroh.tier.TierMigration;
import dev.elemore.iroh.tier.TierSwitch;
import net.vulkanmod.config.video.WindowMode;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Iroh's typed option registry (card P1-6). One {@link Opt} per option: id, type, default, range or choices, category,
 * tooltip key, what applying it costs (restart, chunk reload, resource reload), an availability predicate with a reason
 * (a reason makes the screen show the option greyed with that text) and how it is serialised to {@code config/iroh.json}.
 * The live values stay in {@link Config} (the renderer reads {@code Initializer.CONFIG.field} on hot paths); the registry
 * binds each option to its field. Options stored by vanilla ({@code options.txt}) are listed too, with
 * {@link Storage#VANILLA}, so the screen is built from one model; they are not written to iroh.json.
 *
 * Nothing here touches GLFW or Vulkan during class initialisation (the migration test runs headless).
 */
public final class IrohOptions {
    private IrohOptions() {}

    public static final Logger LOGGER = LogManager.getLogger("Iroh");
    public static final String FILE = "iroh.json";
    public static final String LEGACY_FILE = "vulkanmod_settings.json";

    public enum Category { VIDEO, QUALITY, PERFORMANCE, SHADERS, DISTANT_TERRAIN, TELEMETRY, ANIMATIONS, ADVANCED }
    public enum Reload { NONE, RESTART, RELOAD_CHUNKS, RELOAD_RESOURCES }
    /** JSON: config/iroh.json. VANILLA: options.txt. READ_ONLY: shown, never edited from the screen. TRANSIENT: editable, never saved (Record to CSV). */
    public enum Storage { JSON, VANILLA, READ_ONLY, TRANSIENT }
    public enum LeavesQuality { DEFAULT, FAST, FANCY }
    public enum DeferMode { ALWAYS, ONE_FRAME, ZERO_FRAMES }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, Opt<?>> BY_ID = new LinkedHashMap<>();

    /**
     * TIER-0: the two runtime seams a tier change may touch (TierSwitch): the shader pack path and Iroh's RT. Nothing else:
     * no swapchain, no chunk reload.
     */
    private static final TierSwitch.Seams GAME_SEAMS = new TierSwitch.Seams() {
        @Override public void pack(boolean on) {
            // UI-PACKS: the pack path follows config.renderTier (already set): GLSL + a selected pack = that pack on, else off
            dev.elemore.iroh.shaderpack.ui.PackSelection.apply(config, dev.elemore.iroh.shaderpack.ui.PackSelection.packsDir(mc().gameDirectory.toPath()));
        }

        @Override public String rt(boolean on, RenderTier tier) {
            return dev.elemore.iroh.rt.game.RtFrameHooks.applyLook(on);
        }
    };

    private static Config config = new Config();
    private static Path configDir;
    private static boolean restartPending;

    // =====================================================================================================
    // The option type
    // =====================================================================================================

    /** NR-2: rows that only the No-RT tier uses */
    static Component noRtOnly() {
        return RenderTier.parse(config.renderTier) == RenderTier.NO_RT ? null : Component.translatable("iroh.options.noRtShadows.needsTier");
    }

    public static final class Opt<T> {
        public final String id;
        public final Class<T> type;
        public final T defaultValue;
        public final Category category;
        public Storage storage = Storage.JSON;
        public Reload reload = Reload.NONE;
        public String nameKey;
        public String tooltipKey;
        /** INT options: slider range when {@link #choices} is null. */
        public int min, max, step = 1;
        public IntSupplier maxSupplier;
        /** Cycling choices; when {@link #strictChoices}, a value outside the list is rejected when read from the file. */
        public List<T> choices;
        public boolean strictChoices = true;
        public Function<T, Component> label;
        /** Reads the live value. */
        public Supplier<T> getter;
        /** Pure assignment, no side effects (used when reading the file). */
        public Consumer<T> store;
        /** What the screen runs on Apply, if more than {@code store} (side effects). */
        public Consumer<T> applier;
        /** Non-null result greys the whole option and is shown as its reason. */
        public Supplier<Component> unavailable;
        /** Non-null result greys one choice of a cycling option and is shown as its reason. */
        public Function<T, Component> choiceUnavailable;
        /** Extra tooltip lines (translation key), appended after the main tooltip. */
        public String noteKey;

        public Opt(String id, Class<T> type, T def, Category cat) {
            this.id = id;
            this.type = type;
            this.defaultValue = def;
            this.category = cat;
            this.nameKey = "iroh.options." + id;
            this.tooltipKey = "iroh.options." + id + ".tooltip";
        }

        public Opt<T> storage(Storage s) { this.storage = s; return this; }
        public Opt<T> reload(Reload r) { this.reload = r; return this; }
        public Opt<T> name(String key) { this.nameKey = key; return this; }
        public Opt<T> tooltip(String key) { this.tooltipKey = key; return this; }
        public Opt<T> note(String key) { this.noteKey = key; return this; }
        public Opt<T> range(int min, int max, int step) { this.min = min; this.max = max; this.step = step; return this; }
        public Opt<T> range(int min, IntSupplier max, int step) { this.min = min; this.maxSupplier = max; this.max = min + 1; this.step = step; return this; }
        @SafeVarargs public final Opt<T> choices(T... values) { this.choices = List.of(values); return this; }
        public Opt<T> choices(List<T> values) { this.choices = values; return this; }
        public Opt<T> loose() { this.strictChoices = false; return this; }
        public Opt<T> label(Function<T, Component> f) { this.label = f; return this; }
        public Opt<T> applier(Consumer<T> f) { this.applier = f; return this; }
        public Opt<T> unavailable(Supplier<Component> s) { this.unavailable = s; return this; }
        public Opt<T> choiceUnavailable(Function<T, Component> f) { this.choiceUnavailable = f; return this; }

        public T get() { return getter.get(); }

        public int maxValue() { return maxSupplier != null ? maxSupplier.getAsInt() : max; }

        /** Component naming this option. */
        public Component displayName() { return Component.translatable(nameKey); }

        /** Reason the whole option cannot be changed, or null. */
        public Component unavailableReason() { return unavailable == null ? null : unavailable.get(); }

        /** Reason one choice cannot be picked, or null. */
        public Component choiceReason(T value) { return choiceUnavailable == null ? null : choiceUnavailable.apply(value); }

        /** Apply a value chosen on the screen: side effects, then the reload the option declares. */
        public void apply(T value) {
            if (applier != null) {
                applier.accept(value);
            } else if (store != null) {
                store.accept(value);
                runReload(reload);
            }
            if (reload == Reload.RESTART) restartPending = true;
        }

        // ---- serialisation ----

        JsonElement toJson() {
            Object v = getter.get();
            if (v instanceof Enum<?> e) return GSON.toJsonTree(e.name());
            return GSON.toJsonTree(v, type);
        }

        /** Read from the file, validate, assign. Returns false (and keeps the value) when the file holds nonsense. */
        @SuppressWarnings({"unchecked", "rawtypes"})
        boolean fromJson(JsonElement e) {
            try {
                T v;
                if (type.isEnum()) v = (T) Enum.valueOf((Class) type, e.getAsString());
                else if (type == Boolean.class) v = (T) Boolean.valueOf(e.getAsBoolean());
                else if (type == Integer.class) v = (T) Integer.valueOf(e.getAsInt());
                else if (type == String.class) v = (T) e.getAsString();
                else v = GSON.fromJson(e, type);
                if (v == null) return false;
                if (type == Integer.class && (choices == null || !strictChoices) && (max > min || maxSupplier != null)) {
                    int i = Math.max(min, Math.min(maxValue(), (Integer) v));
                    v = (T) Integer.valueOf(i);
                }
                if (choices != null && strictChoices && !choices.contains(v)) return false;
                store.accept(v);
                return true;
            } catch (RuntimeException ex) {
                return false;
            }
        }
    }

    // =====================================================================================================
    // Registration helpers
    // =====================================================================================================

    public static <T> Opt<T> register(Opt<T> o) { return reg(o); }

    private static <T> Opt<T> reg(Opt<T> o) {
        if (BY_ID.put(o.id, o) != null) throw new IllegalStateException("duplicate option id " + o.id);
        return o;
    }

    /**
     * P2-7b: why the GPU culling techniques cannot run here (greyed with this reason), or null. Live: device tier, the
     * world-arena switch (the arena only exists while it is on; read at the last chunk reload), a shader pack (vertex
     * displacement is not in the boxes).
     */
    static Component gpuCullUnavailable() {
        var tier = net.vulkanmod.vulkan.device.IndirectDrawCaps.cullTier();
        if (tier == net.vulkanmod.vulkan.device.IndirectDrawCaps.CullTier.CPU)
            return Component.translatable("iroh.options.cullGpu.noIndirect");
        if (!dev.elemore.iroh.perf.PerfSwitches.terrainMdiOn)
            return Component.translatable("iroh.options.cullGpu.needsArena");
        if (dev.elemore.iroh.shaderpack.runtime.PackRuntime.active())
            return Component.translatable("iroh.options.cullGpu.shaderPack");
        return null;
    }

    private static Opt<Boolean> bool(String id, Category c, boolean def, Function<Config, Boolean> g, BiConsumer<Config, Boolean> s) {
        Opt<Boolean> o = new Opt<>(id, Boolean.class, def, c);
        o.getter = () -> g.apply(config);
        o.store = v -> s.accept(config, v);
        return reg(o);
    }

    private static Opt<Integer> integer(String id, Category c, int def, Function<Config, Integer> g, BiConsumer<Config, Integer> s) {
        Opt<Integer> o = new Opt<>(id, Integer.class, def, c);
        o.getter = () -> g.apply(config);
        o.store = v -> s.accept(config, v);
        return reg(o);
    }

    private static <E extends Enum<E>> Opt<E> enumOpt(String id, Category c, Class<E> type, E def, Function<Config, E> g, BiConsumer<Config, E> s) {
        Opt<E> o = new Opt<>(id, type, def, c);
        o.getter = () -> g.apply(config);
        o.store = v -> s.accept(config, v);
        o.choices = List.of(type.getEnumConstants());
        return reg(o);
    }

    private static <T> Opt<T> vanilla(String id, Category c, Class<T> type, T def, Supplier<T> g, Consumer<T> apply) {
        Opt<T> o = new Opt<>(id, type, def, c);
        o.storage = Storage.VANILLA;
        o.getter = g;
        o.applier = apply;
        return reg(o);
    }

    /** A vanilla 0..1 slider shown as a percentage in steps of 5. */
    private static Opt<Integer> percent(String id, int def, Supplier<net.minecraft.client.OptionInstance<Double>> inst, String nameKey) {
        Opt<Integer> o = vanilla(id, Category.QUALITY, Integer.class, def,
                () -> (int) Math.round(inst.get().get() * 100.0),
                v -> inst.get().set(v * 0.01));
        o.name(nameKey).range(0, 100, 5).label(v -> v == 0 ? Component.translatable("options.off") : Component.literal(v + "%"));
        return o;
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String s, E def) {
        try {
            return Enum.valueOf(type, s);
        } catch (RuntimeException e) {
            return def;
        }
    }

    // =====================================================================================================
    // The options
    // =====================================================================================================

    // ---- ported from VulkanMod (persisted; defaults unchanged) ----
    public static final Opt<VideoModeSet.VideoMode> VIDEO_MODE;
    public static final Opt<WindowMode> WINDOW_MODE;
    public static final Opt<Integer> ADV_CULLING;
    public static final Opt<Boolean> ENTITY_CULLING;
    public static final Opt<Boolean> UNIQUE_OPAQUE_LAYER;
    public static final Opt<Boolean> BACKFACE_CULLING;
    public static final Opt<Boolean> INDIRECT_DRAW;
    public static final Opt<Integer> AMBIENT_OCCLUSION;
    public static final Opt<Integer> BUILDER_THREADS;
    public static final Opt<Integer> FRAME_QUEUE_SIZE;
    public static final Opt<Integer> DEVICE;
    public static final Opt<Integer> MAX_DEVICE_MEMORY;

    // ---- the pack's Sodium / Sodium Extra / Iris / Cull Fewer Leaves settings ----
    public static final Opt<LeavesQuality> LEAVES_QUALITY;
    public static final Opt<Boolean> ENABLE_VIGNETTE;
    public static final Opt<Integer> FOG_DISTANCE_CHUNKS;

    // ---- Telemetry tab (card TEL-1) ----
    public static final Opt<Boolean> TEL_OVERLAY, TEL_FPS, TEL_AVG, TEL_LOW1, TEL_LOW01, TEL_FRAME_TIME, TEL_GRAPH, TEL_GPU_BUSY,
            TEL_VRAM, TEL_RAM, TEL_PING, TEL_TPS, TEL_CHUNKS, TEL_ENTITIES, TEL_RENDER_DIST, TEL_FEATURES, TEL_GEN_FPS, TEL_RECORD;
    public static final Opt<dev.elemore.iroh.telemetry.Telemetry.Position> TEL_POSITION;
    public static final Opt<dev.elemore.iroh.telemetry.Telemetry.Colour> TEL_COLOR;
    public static final Opt<dev.elemore.iroh.telemetry.Telemetry.Hotkey> TEL_HOTKEY;
    public static final Opt<Integer> TEL_SCALE, TEL_OPACITY;
    public static final Opt<Boolean> LEAF_CULLING;
    public static final Opt<Integer> LEAF_CULLING_DEPTH;
    public static final Opt<Integer> LEAF_CULLING_REJECTION;
    /** P2-7b: GPU terrain culling techniques (Culling page) */
    public static final Opt<Boolean> CULL_GPU_FRUSTUM, CULL_GPU_HORIZON, CULL_GPU_SCREEN_SIZE, CULL_GPU_FACING;
    /** P2-7c: Hi-Z occlusion (opaque, two-pass) and translucent Hi-Z (Culling page) */
    public static final Opt<Boolean> CULL_GPU_HIZ, CULL_GPU_HIZ_TRANSLUCENT;
    public static final Opt<DeferMode> CHUNK_BUILD_DEFER_MODE;
    public static final Opt<String> SHADER_PACK;
    public static final Opt<Boolean> SHADERS_ENABLED;
    public static final Opt<dev.elemore.iroh.temporal.UpscaleSettings.Upscaler> UPSCALER;
    /** TIER-0: the render tier row (replaces the P5-2 Look row): Off, GLSL, No-RT, Low, Medium, High, Crazy */
    public static final Opt<RenderTier> RENDER_TIER;
    /** NR-2: No-RT sun shadows (quality, near distance); greyed unless the tier is No-RT */
    public static final Opt<dev.elemore.iroh.deferred.ShadowSettings.Quality> NO_RT_SHADOWS;
    public static final Opt<Integer> NO_RT_SHADOW_DISTANCE;
    public static final Opt<dev.elemore.iroh.temporal.UpscaleSettings.Quality> UPSCALE_QUALITY;
    public static final Opt<Integer> UPSCALE_SHARPNESS;
    public static final Opt<dev.elemore.iroh.temporal.UpscaleSettings.MipMode> UPSCALE_MIP_MODE;
    public static final Opt<dev.elemore.iroh.temporal.UpscaleSettings.ReactiveMask> UPSCALE_REACTIVE;
    public static final Opt<Integer> UPSCALE_MIP_BIAS;

    // ---- stored by vanilla, shown on the screen ----
    public static final Opt<Integer> FRAMERATE_LIMIT;
    public static final Opt<Boolean> VSYNC;
    public static final Opt<Integer> GUI_SCALE;
    public static final Opt<Integer> GAMMA;
    public static final Opt<Boolean> VIEW_BOBBING;
    public static final Opt<net.minecraft.client.AttackIndicatorStatus> ATTACK_INDICATOR;
    public static final Opt<Boolean> AUTOSAVE_INDICATOR;
    public static final Opt<Integer> RENDER_DISTANCE;
    public static final Opt<Integer> SIMULATION_DISTANCE;
    public static final Opt<net.minecraft.client.PrioritizeChunkUpdates> PRIORITIZE_CHUNK_UPDATES;
    public static final Opt<GraphicsStatus> GRAPHICS;
    public static final Opt<net.minecraft.client.ParticleStatus> PARTICLES;
    public static final Opt<net.minecraft.client.CloudStatus> CLOUDS;
    public static final Opt<Boolean> ENTITY_SHADOWS;
    public static final Opt<Integer> ENTITY_DISTANCE_SCALING;
    public static final Opt<Integer> DISTORTION_EFFECTS, FOV_EFFECTS, GLINT_SPEED, GLINT_STRENGTH, MENU_BLURRINESS;
    public static final Opt<Integer> BIOME_BLEND;
    public static final Opt<Integer> MIPMAPS;

    // ---- Animations tab (FWA-1) ----
    public static final List<Opt<?>> ANIM_ROWS;
    public static final Opt<Integer> ANIM_DISTANCE, ANIM_PERMANENT_DISTANCE, ANIM_SPEED, ANIM_SWING_INTENSITY;
    public static final Opt<dev.elemore.iroh.anim.AnimEasing> ANIM_EASING;
    public static final Opt<Boolean> ANIM_ENABLED, ANIM_REDSTONE, ANIM_DOORS, ANIM_TRAPDOORS, ANIM_FENCE_GATES, ANIM_LEVERS, ANIM_BUTTONS, ANIM_REPEATERS, ANIM_CAULDRON, ANIM_COMPOSTER, ANIM_DRIPLEAF, ANIM_REDSTONE_DUST, ANIM_BOOKSHELF, ANIM_CAMPFIRE, ANIM_VAULT, ANIM_CHEST, ANIM_SHULKER, ANIM_JUKEBOX, ANIM_LECTERN, ANIM_BELL, ANIM_END_FRAME, ANIM_LANTERN, ANIM_CHAIN, ANIM_SWING_WEATHER;

    static {
        VIDEO_MODE = reg(new Opt<>("videoMode", VideoModeSet.VideoMode.class, null, Category.VIDEO));
        VIDEO_MODE.getter = () -> config.videoMode;
        VIDEO_MODE.store = v -> config.videoMode = v;

        WINDOW_MODE = enumOpt("windowMode", Category.VIDEO, WindowMode.class, WindowMode.WINDOWED,
                c -> WindowMode.fromValue(c.windowMode), (c, v) -> c.windowMode = v.mode);
        WINDOW_MODE.name("vulkanmod.options.windowMode").tooltip("iroh.options.windowMode.tooltip");
        WINDOW_MODE.label(v -> Component.translatable(WindowMode.getComponentName(v)));

        ADV_CULLING = integer("advCulling", Category.PERFORMANCE, 2, c -> c.advCulling, (c, v) -> c.advCulling = v)
                .name("vulkanmod.options.advCulling").tooltip("vulkanmod.options.advCulling.tooltip");
        ADV_CULLING.choices(1, 2, 3, 10).label(v -> Component.translatable(switch (v) {
            case 1 -> "vulkanmod.options.advCulling.aggressive";
            case 2 -> "vulkanmod.options.advCulling.normal";
            case 3 -> "vulkanmod.options.advCulling.conservative";
            case 10 -> "options.off";
            default -> "vulkanmod.options.unknown";
        }));

        ENTITY_CULLING = bool("entityCulling", Category.PERFORMANCE, true, c -> c.entityCulling, (c, v) -> c.entityCulling = v)
                .name("vulkanmod.options.entityCulling").tooltip("vulkanmod.options.entityCulling.tooltip");
        UNIQUE_OPAQUE_LAYER = bool("uniqueOpaqueLayer", Category.PERFORMANCE, true, c -> c.uniqueOpaqueLayer, (c, v) -> c.uniqueOpaqueLayer = v)
                .name("vulkanmod.options.uniqueOpaqueLayer").tooltip("vulkanmod.options.uniqueOpaqueLayer.tooltip");
        UNIQUE_OPAQUE_LAYER.reload(Reload.RELOAD_CHUNKS);
        BACKFACE_CULLING = bool("backFaceCulling", Category.PERFORMANCE, true, c -> c.backFaceCulling, (c, v) -> c.backFaceCulling = v)
                .name("vulkanmod.options.backfaceCulling").tooltip("vulkanmod.options.backfaceCulling.tooltip");
        BACKFACE_CULLING.reload(Reload.RELOAD_CHUNKS);
        INDIRECT_DRAW = bool("indirectDraw", Category.PERFORMANCE, true, c -> c.indirectDraw, (c, v) -> c.indirectDraw = v)
                .name("vulkanmod.options.indirectDraw").tooltip("vulkanmod.options.indirectDraw.tooltip");

        AMBIENT_OCCLUSION = integer("ambientOcclusion", Category.QUALITY, 1, c -> c.ambientOcclusion, (c, v) -> c.ambientOcclusion = v)
                .name("options.ao").tooltip("iroh.options.ambientOcclusion.tooltip");
        AMBIENT_OCCLUSION.choices(0, 1, 2).reload(Reload.RELOAD_CHUNKS).label(v -> Component.translatable(switch (v) {
            case 0 -> "options.off";
            case 1 -> "options.on";
            case 2 -> "vulkanmod.options.ao.subBlock";
            default -> "vulkanmod.options.unknown";
        }));

        BUILDER_THREADS = integer("builderThreads", Category.PERFORMANCE, 0, c -> c.builderThreads, (c, v) -> c.builderThreads = v)
                .name("vulkanmod.options.builderThreads");
        BUILDER_THREADS.range(0, () -> Math.max(1, Runtime.getRuntime().availableProcessors() - 1), 1)
                .label(v -> v == 0 ? Component.translatable("vulkanmod.options.builderThreads.auto") : Component.literal(String.valueOf(v)));

        FRAME_QUEUE_SIZE = integer("frameQueueSize", Category.PERFORMANCE, 2, c -> c.frameQueueSize, (c, v) -> c.frameQueueSize = v)
                .name("vulkanmod.options.frameQueue").tooltip("vulkanmod.options.frameQueue.tooltip");
        FRAME_QUEUE_SIZE.range(2, 5, 1);

        DEVICE = integer("device", Category.ADVANCED, -1, c -> c.device, (c, v) -> c.device = v)
                .name("vulkanmod.options.deviceSelector");
        DEVICE.reload(Reload.RESTART).loose();
        DEVICE.min = -1;
        DEVICE.max = 64;

        // rc8 (SYSTEM SAFETY rule 9): Iroh's own graphics-memory cap
        MAX_DEVICE_MEMORY = integer("maxDeviceMemoryMiB", Category.ADVANCED, 0, c -> c.maxDeviceMemoryMiB, (c, v) -> c.maxDeviceMemoryMiB = v)
                .name("iroh.options.maxDeviceMemory").tooltip("iroh.options.maxDeviceMemory.tooltip");
        MAX_DEVICE_MEMORY.range(0, 32768, 512)
                .label(v -> v == 0 ? Component.translatable("iroh.options.maxDeviceMemory.auto") : Component.literal(v + " MiB"));
        MAX_DEVICE_MEMORY.applier = v -> {
            config.maxDeviceMemoryMiB = v;
            dev.elemore.iroh.memory.MemoryGuard.configure(v);
        };

        // ---- pack options ----
        LEAVES_QUALITY = enumOpt("leavesQuality", Category.QUALITY, LeavesQuality.class, LeavesQuality.DEFAULT,
                c -> parse(LeavesQuality.class, c.leavesQuality, LeavesQuality.DEFAULT), (c, v) -> c.leavesQuality = v.name());
        LEAVES_QUALITY.label(v -> Component.translatable("iroh.options.leavesQuality." + v.name().toLowerCase()));
        LEAVES_QUALITY.applier = v -> {
            config.leavesQuality = v.name();
            refreshLeaves(true);
        };

        ENABLE_VIGNETTE = bool("enableVignette", Category.QUALITY, true, c -> c.enableVignette, (c, v) -> c.enableVignette = v);

        // ---- Telemetry tab (TEL-1): the old "FPS counter" lives here as the first three items ----
        TEL_OVERLAY = bool("telemetryOverlay", Category.TELEMETRY, false, c -> c.telemetryOverlay, (c, v) -> c.telemetryOverlay = v);
        TEL_FPS = bool("telFps", Category.TELEMETRY, true, c -> c.telFps, (c, v) -> c.telFps = v);
        TEL_AVG = bool("telAvg", Category.TELEMETRY, true, c -> c.telAvg, (c, v) -> c.telAvg = v);
        TEL_LOW1 = bool("telLow1", Category.TELEMETRY, true, c -> c.telLow1, (c, v) -> c.telLow1 = v);
        TEL_LOW01 = bool("telLow01", Category.TELEMETRY, false, c -> c.telLow01, (c, v) -> c.telLow01 = v);
        TEL_FRAME_TIME = bool("telFrameTime", Category.TELEMETRY, false, c -> c.telFrameTime, (c, v) -> c.telFrameTime = v);
        TEL_GRAPH = bool("telGraph", Category.TELEMETRY, false, c -> c.telGraph, (c, v) -> c.telGraph = v);
        TEL_GPU_BUSY = bool("telGpuBusy", Category.TELEMETRY, false, c -> c.telGpuBusy, (c, v) -> c.telGpuBusy = v);
        TEL_VRAM = bool("telVram", Category.TELEMETRY, false, c -> c.telVram, (c, v) -> c.telVram = v);
        TEL_RAM = bool("telRam", Category.TELEMETRY, false, c -> c.telRam, (c, v) -> c.telRam = v);
        TEL_PING = bool("telPing", Category.TELEMETRY, false, c -> c.telPing, (c, v) -> c.telPing = v);
        TEL_TPS = bool("telTps", Category.TELEMETRY, false, c -> c.telTps, (c, v) -> c.telTps = v);
        TEL_CHUNKS = bool("telChunks", Category.TELEMETRY, false, c -> c.telChunks, (c, v) -> c.telChunks = v);
        TEL_ENTITIES = bool("telEntities", Category.TELEMETRY, false, c -> c.telEntities, (c, v) -> c.telEntities = v);
        TEL_RENDER_DIST = bool("telRenderDist", Category.TELEMETRY, false, c -> c.telRenderDist, (c, v) -> c.telRenderDist = v);
        TEL_FEATURES = bool("telFeatures", Category.TELEMETRY, false, c -> c.telFeatures, (c, v) -> c.telFeatures = v);
        TEL_GEN_FPS = bool("telGenFps", Category.TELEMETRY, false, c -> c.telGenFps, (c, v) -> c.telGenFps = v);
        TEL_POSITION = enumOpt("telPosition", Category.TELEMETRY, dev.elemore.iroh.telemetry.Telemetry.Position.class,
                dev.elemore.iroh.telemetry.Telemetry.Position.TOP_LEFT,
                c -> parse(dev.elemore.iroh.telemetry.Telemetry.Position.class, c.telPosition, dev.elemore.iroh.telemetry.Telemetry.Position.TOP_LEFT),
                (c, v) -> c.telPosition = v.name());
        TEL_POSITION.label(v -> Component.translatable("iroh.options.telPosition." + v.name().toLowerCase()));
        TEL_COLOR = enumOpt("telColor", Category.TELEMETRY, dev.elemore.iroh.telemetry.Telemetry.Colour.class,
                dev.elemore.iroh.telemetry.Telemetry.Colour.WHITE,
                c -> parse(dev.elemore.iroh.telemetry.Telemetry.Colour.class, c.telColor, dev.elemore.iroh.telemetry.Telemetry.Colour.WHITE),
                (c, v) -> c.telColor = v.name());
        TEL_COLOR.label(v -> Component.translatable("iroh.options.telColor." + v.name().toLowerCase()));
        TEL_HOTKEY = enumOpt("telHotkey", Category.TELEMETRY, dev.elemore.iroh.telemetry.Telemetry.Hotkey.class,
                dev.elemore.iroh.telemetry.Telemetry.Hotkey.F9,
                c -> parse(dev.elemore.iroh.telemetry.Telemetry.Hotkey.class, c.telHotkey, dev.elemore.iroh.telemetry.Telemetry.Hotkey.F9),
                (c, v) -> c.telHotkey = v.name());
        TEL_HOTKEY.label(v -> Component.translatable("iroh.options.telHotkey." + v.name().toLowerCase()));
        TEL_SCALE = integer("telScale", Category.TELEMETRY, 100, c -> c.telScale, (c, v) -> c.telScale = v);
        TEL_SCALE.range(50, 200, 10).label(v -> Component.literal(v + "%"));
        TEL_OPACITY = integer("telOpacity", Category.TELEMETRY, 100, c -> c.telOpacity, (c, v) -> c.telOpacity = v);
        TEL_OPACITY.range(10, 100, 10).label(v -> Component.literal(v + "%"));
        TEL_RECORD = bool("telRecordCsv", Category.TELEMETRY, false, c -> false, (c, v) -> { });
        TEL_RECORD.storage = Storage.TRANSIENT;
        TEL_RECORD.getter = dev.elemore.iroh.telemetry.CsvRecorder::active;
        TEL_RECORD.applier = v -> {
            if (v) {
                var f = dev.elemore.iroh.telemetry.CsvRecorder.start(mc().gameDirectory.toPath().resolve("iroh-telemetry"), System.nanoTime());
                LOGGER.info("Telemetry: {}", f == null ? "could not start the CSV recording" : "recording to " + f);
            } else {
                dev.elemore.iroh.telemetry.CsvRecorder.stop();
                LOGGER.info("Telemetry: CSV recording stopped");
            }
        };

        FOG_DISTANCE_CHUNKS = integer("fogDistanceChunks", Category.QUALITY, 0, c -> c.fogDistanceChunks, (c, v) -> c.fogDistanceChunks = v);
        FOG_DISTANCE_CHUNKS.choices(-1, 0, 4, 8, 12, 16, 24, 32).loose().range(-1, 256, 1);
        FOG_DISTANCE_CHUNKS.label(v -> v == -1 ? Component.translatable("options.off")
                : v == 0 ? Component.translatable("iroh.options.fogDistanceChunks.vanilla")
                : Component.translatable("iroh.options.fogDistanceChunks.chunks", v));
        FOG_DISTANCE_CHUNKS.choiceUnavailable(v -> v > 0 ? Component.translatable("iroh.reason.unverified") : null);

        LEAF_CULLING = bool("leafCulling", Category.QUALITY, false, c -> c.leafCulling, (c, v) -> c.leafCulling = v);
        LEAF_CULLING.reload(Reload.RELOAD_CHUNKS);
        LEAF_CULLING_DEPTH = integer("leafCullingDepth", Category.QUALITY, 2, c -> c.leafCullingDepth, (c, v) -> c.leafCullingDepth = v);
        LEAF_CULLING_DEPTH.range(1, 4, 1).reload(Reload.RELOAD_CHUNKS)
                .label(v -> Component.literal(String.valueOf(v)));
        LEAF_CULLING_REJECTION = integer("leafCullingRejection", Category.QUALITY, 0, c -> c.leafCullingRejection, (c, v) -> c.leafCullingRejection = v);
        LEAF_CULLING_REJECTION.range(0, 100, 5).reload(Reload.RELOAD_CHUNKS)
                .label(v -> Component.literal(v + "%"));

        // P2-7b: GPU culling, every technique its own switch, default off (DECISIONS "GPU culling techniques as player options")
        CULL_GPU_FRUSTUM = bool("cullGpuFrustum", Category.PERFORMANCE, false, c -> c.cullGpuFrustum, (c, v) -> c.cullGpuFrustum = v);
        CULL_GPU_HORIZON = bool("cullGpuHorizon", Category.PERFORMANCE, false, c -> c.cullGpuHorizon, (c, v) -> c.cullGpuHorizon = v);
        CULL_GPU_SCREEN_SIZE = bool("cullGpuScreenSize", Category.PERFORMANCE, false, c -> c.cullGpuScreenSize, (c, v) -> c.cullGpuScreenSize = v);
        CULL_GPU_FACING = bool("cullGpuFacing", Category.PERFORMANCE, false, c -> c.cullGpuFacing, (c, v) -> c.cullGpuFacing = v);
        CULL_GPU_HIZ = bool("cullGpuHiZ", Category.PERFORMANCE, false, c -> c.cullGpuHiZ, (c, v) -> c.cullGpuHiZ = v); // P2-7c
        CULL_GPU_HIZ_TRANSLUCENT = bool("cullGpuHiZTranslucent", Category.PERFORMANCE, false, c -> c.cullGpuHiZTranslucent, (c, v) -> c.cullGpuHiZTranslucent = v);
        for (Opt<Boolean> o : List.of(CULL_GPU_FRUSTUM, CULL_GPU_HORIZON, CULL_GPU_SCREEN_SIZE, CULL_GPU_FACING, CULL_GPU_HIZ, CULL_GPU_HIZ_TRANSLUCENT)) {
            o.unavailable(IrohOptions::gpuCullUnavailable);
            o.note("iroh.options.cullGpu.note");
        }
        CULL_GPU_FACING.unavailable(() -> {
            Component r = gpuCullUnavailable();
            return r != null || config.backFaceCulling ? r : Component.translatable("iroh.options.cullGpu.needsBackface");
        });

        CHUNK_BUILD_DEFER_MODE = enumOpt("chunkBuildDeferMode", Category.PERFORMANCE, DeferMode.class, DeferMode.ALWAYS,
                c -> parse(DeferMode.class, c.chunkBuildDeferMode, DeferMode.ALWAYS), (c, v) -> c.chunkBuildDeferMode = v.name());
        CHUNK_BUILD_DEFER_MODE.label(v -> Component.translatable("iroh.options.chunkBuildDeferMode." + v.name().toLowerCase()));

        SHADER_PACK = stringOpt("shaderPack");
        SHADERS_ENABLED = bool("shadersEnabled", Category.SHADERS, false, c -> c.shadersEnabled, (c, v) -> c.shadersEnabled = v);
        SHADERS_ENABLED.storage = Storage.READ_ONLY;
        // ---- TIER-0: the render tier (docs/RT-TIERS.md); RT tiers need their device features at launch (like FSR) ----
        RENDER_TIER = enumOpt("renderTier", Category.SHADERS, RenderTier.class, RenderTier.OFF,
                c -> parse(RenderTier.class, c.renderTier, RenderTier.OFF), (c, v) -> c.renderTier = v.name());
        RENDER_TIER.name("iroh.options.renderTier").tooltip("iroh.options.renderTier.tooltip")
                .label(v -> Component.translatable(v.labelKey()))
                .choiceUnavailable(v -> {
                    String r = TierGate.reason(v, Availability.rayQuerySupported(), TierGate.devMode());
                    return r == null ? null : Component.literal(r);
                });
        RENDER_TIER.applier = v -> {
            RenderTier from = RenderTier.parse(config.renderTier) == null ? RenderTier.OFF : RenderTier.parse(config.renderTier);
            config.renderTier = v.name();
            dev.elemore.iroh.rt.game.RtSwitch.tierChanged(v);
            dev.elemore.iroh.deferred.DeferredRuntime.tierChanged(v); // NR-1: No-RT on/off (hot, no reload)
            String note = TierSwitch.apply(from, v, GAME_SEAMS);
            if (note != null) LOGGER.info("Iroh: render tier {} -> {}: {}", from, v, note);
            else LOGGER.info("Iroh: render tier {} -> {} applied", from, v);
        };
        // ---- NR-2: No-RT shadows (read by deferred.ShadowFrame every frame: no applier needed) ----
        NO_RT_SHADOWS = enumOpt("noRtShadows", Category.SHADERS, dev.elemore.iroh.deferred.ShadowSettings.Quality.class,
                dev.elemore.iroh.deferred.ShadowSettings.Quality.MEDIUM,
                c -> dev.elemore.iroh.deferred.ShadowSettings.Quality.parse(c.noRtShadows), (c, v) -> c.noRtShadows = v.name());
        NO_RT_SHADOWS.name("iroh.options.noRtShadows").tooltip("iroh.options.noRtShadows.tooltip")
                .label(v -> Component.translatable("iroh.options.noRtShadows." + v.name().toLowerCase(java.util.Locale.ROOT)))
                .unavailable(IrohOptions::noRtOnly);
        NO_RT_SHADOW_DISTANCE = integer("noRtShadowDistance", Category.SHADERS, dev.elemore.iroh.deferred.ShadowSettings.DISTANCE_DEFAULT,
                c -> dev.elemore.iroh.deferred.ShadowSettings.distance(c.noRtShadowDistance), (c, v) -> c.noRtShadowDistance = v);
        NO_RT_SHADOW_DISTANCE.name("iroh.options.noRtShadowDistance").tooltip("iroh.options.noRtShadowDistance.tooltip")
                .range(dev.elemore.iroh.deferred.ShadowSettings.DISTANCE_MIN, dev.elemore.iroh.deferred.ShadowSettings.DISTANCE_MAX,
                        dev.elemore.iroh.deferred.ShadowSettings.DISTANCE_STEP)
                .label(v -> Component.translatable("iroh.options.blocks", v))
                .unavailable(IrohOptions::noRtOnly);
        // ---- P4-1b: the Iroh section (upscaler); wired to the runtime switches by UpscaleSettings ----
        UPSCALER = enumOpt("upscaler", Category.SHADERS, dev.elemore.iroh.temporal.UpscaleSettings.Upscaler.class,
                dev.elemore.iroh.temporal.UpscaleSettings.Upscaler.OFF,
                c -> parse(dev.elemore.iroh.temporal.UpscaleSettings.Upscaler.class, c.upscaler, dev.elemore.iroh.temporal.UpscaleSettings.Upscaler.OFF),
                (c, v) -> c.upscaler = v.name());
        UPSCALER.name("iroh.options.upscaler").tooltip("iroh.options.upscaler.tooltip")
                .label(dev.elemore.iroh.temporal.UpscaleSettings::upscalerLabel) // P4-8 / RC-FIX1: "Basic upscaling (shader packs)" under a pack
                .choiceUnavailable(u -> dev.elemore.iroh.temporal.UpscaleSettings.upscalerReason(u, config)); // RC-FIX1: no other choice under a pack
        UPSCALER.applier = v -> {
            config.upscaler = v.name();
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };
        UPSCALE_QUALITY = enumOpt("upscaleQuality", Category.SHADERS, dev.elemore.iroh.temporal.UpscaleSettings.Quality.class,
                dev.elemore.iroh.temporal.UpscaleSettings.Quality.QUALITY,
                dev.elemore.iroh.temporal.UpscaleSettings::qualityRow, // RC-FIX1: under a shader pack this row is the pack's render scale
                dev.elemore.iroh.temporal.UpscaleSettings::setQualityRow);
        UPSCALE_QUALITY.name("iroh.options.upscaleQuality").tooltip("iroh.options.upscaleQuality.tooltip")
                .label(dev.elemore.iroh.temporal.UpscaleSettings::qualityLabel)
                .unavailable(() -> dev.elemore.iroh.temporal.UpscaleSettings.qualityReason(config));
        // RQ-IRIS2-b: the file always holds the FSR quality; only the on-screen row follows the pack (load and save
        // through the row put the saved FSR quality into packRenderScale and blurred packs at launch).
        UPSCALE_QUALITY.store = v -> config.upscaleQuality = v.name();
        UPSCALE_QUALITY.applier = v -> {
            dev.elemore.iroh.temporal.UpscaleSettings.setQualityRow(config, v);
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };
        UPSCALE_SHARPNESS = integer("upscaleSharpness", Category.SHADERS, -10, c -> c.upscaleSharpness, (c, v) -> c.upscaleSharpness = v);
        UPSCALE_SHARPNESS.name("iroh.options.upscaleSharpness").tooltip("iroh.options.upscaleSharpness.tooltip").range(-10, 100, 10)
                .label(v -> v < 0 ? Component.translatable("iroh.options.upscaleSharpness.auto") : v == 0 ? Component.translatable("options.off") : Component.literal(v + "%"))
                .unavailable(() -> dev.elemore.iroh.temporal.UpscaleSettings.sharpnessReason(config));
        UPSCALE_SHARPNESS.applier = v -> {
            config.upscaleSharpness = v;
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };
        // FSR-Q5: texture LOD bias rule + manual slider
        UPSCALE_MIP_MODE = enumOpt("upscaleMipMode", Category.SHADERS, dev.elemore.iroh.temporal.UpscaleSettings.MipMode.class,
                dev.elemore.iroh.temporal.UpscaleSettings.MipMode.PIXEL_ART,
                c -> parse(dev.elemore.iroh.temporal.UpscaleSettings.MipMode.class, c.upscaleMipMode, dev.elemore.iroh.temporal.UpscaleSettings.MipMode.PIXEL_ART),
                (c, v) -> c.upscaleMipMode = v.name());
        UPSCALE_MIP_MODE.name("iroh.options.upscaleMipMode").tooltip("iroh.options.upscaleMipMode.tooltip")
                .label(v -> Component.translatable("iroh.options.upscaleMipMode." + v.name().toLowerCase()))
                .unavailable(() -> dev.elemore.iroh.temporal.UpscaleSettings.sharpnessReason(config));
        UPSCALE_MIP_MODE.applier = v -> {
            config.upscaleMipMode = v.name();
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };
        UPSCALE_REACTIVE = enumOpt("upscaleReactiveMask", Category.SHADERS, dev.elemore.iroh.temporal.UpscaleSettings.ReactiveMask.class,
                dev.elemore.iroh.temporal.UpscaleSettings.ReactiveMask.BASIC,
                c -> parse(dev.elemore.iroh.temporal.UpscaleSettings.ReactiveMask.class, c.upscaleReactiveMask, dev.elemore.iroh.temporal.UpscaleSettings.ReactiveMask.BASIC),
                (c, v) -> c.upscaleReactiveMask = v.name());
        UPSCALE_REACTIVE.name("iroh.options.upscaleReactive").tooltip("iroh.options.upscaleReactive.tooltip")
                .label(v -> Component.translatable("iroh.options.upscaleReactive." + v.name().toLowerCase()))
                .unavailable(() -> dev.elemore.iroh.temporal.UpscaleSettings.sharpnessReason(config));
        UPSCALE_REACTIVE.applier = v -> {
            config.upscaleReactiveMask = v.name();
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };
        UPSCALE_MIP_BIAS = integer("upscaleMipBias", Category.SHADERS, -10, c -> c.upscaleMipBias, (c, v) -> c.upscaleMipBias = v);
        UPSCALE_MIP_BIAS.name("iroh.options.upscaleMipBias").tooltip("iroh.options.upscaleMipBias.tooltip").range(-50, 0, 1)
                .label(v -> Component.literal(String.format(java.util.Locale.ROOT, "%.1f", v / 10f)))
                .unavailable(() -> dev.elemore.iroh.temporal.UpscaleSettings.mipBiasReason(config));
        UPSCALE_MIP_BIAS.applier = v -> {
            config.upscaleMipBias = v;
            dev.elemore.iroh.temporal.UpscaleSettings.apply(config);
        };

        // ---- vanilla-backed ----
        FRAMERATE_LIMIT = vanilla("framerateLimit", Category.VIDEO, Integer.class, 120,
                () -> mc().options.framerateLimit().get(),
                v -> { mc().options.framerateLimit().set(v); mc().getWindow().setFramerateLimit(v); });
        FRAMERATE_LIMIT.name("options.framerateLimit").range(10, 260, 10)
                .label(v -> v == 260 ? Component.translatable("options.framerateLimit.max") : Component.literal(String.valueOf(v)));
        VSYNC = vanilla("vsync", Category.VIDEO, Boolean.class, true,
                () -> mc().options.enableVsync().get(),
                v -> { mc().options.enableVsync().set(v); mc().getWindow().updateVsync(v); });
        VSYNC.name("options.vsync");
        GUI_SCALE = vanilla("guiScale", Category.VIDEO, Integer.class, 0,
                () -> mc().options.guiScale().get(),
                v -> { mc().options.guiScale().set(v); mc().resizeDisplay(); });
        GUI_SCALE.name("options.guiScale").range(0, () -> mc().getWindow().calculateScale(0, mc().isEnforceUnicode()), 1)
                .label(v -> Component.translatable(v == 0 ? "options.guiScale.auto" : String.valueOf(v)));
        GAMMA = vanilla("gamma", Category.VIDEO, Integer.class, 50,
                () -> (int) (mc().options.gamma().get() * 100.0),
                v -> mc().options.gamma().set(v * 0.01));
        GAMMA.name("options.gamma").range(0, 100, 1).label(v -> Component.translatable(switch (v) {
            case 0 -> "options.gamma.min";
            case 50 -> "options.gamma.default";
            case 100 -> "options.gamma.max";
            default -> String.valueOf(v);
        }));
        VIEW_BOBBING = vanilla("viewBobbing", Category.VIDEO, Boolean.class, true,
                () -> mc().options.bobView().get(), v -> mc().options.bobView().set(v));
        VIEW_BOBBING.name("options.viewBobbing");
        ATTACK_INDICATOR = vanilla("attackIndicator", Category.VIDEO, net.minecraft.client.AttackIndicatorStatus.class,
                net.minecraft.client.AttackIndicatorStatus.CROSSHAIR,
                () -> mc().options.attackIndicator().get(), v -> mc().options.attackIndicator().set(v));
        ATTACK_INDICATOR.name("options.attackIndicator").choices(net.minecraft.client.AttackIndicatorStatus.values())
                .label(v -> Component.translatable(v.getKey()));
        AUTOSAVE_INDICATOR = vanilla("autosaveIndicator", Category.VIDEO, Boolean.class, true,
                () -> mc().options.showAutosaveIndicator().get(), v -> mc().options.showAutosaveIndicator().set(v));
        AUTOSAVE_INDICATOR.name("options.autosaveIndicator");

        RENDER_DISTANCE = vanilla("renderDistance", Category.QUALITY, Integer.class, 12,
                () -> mc().options.renderDistance().get(), v -> mc().options.renderDistance().set(v));
        RENDER_DISTANCE.name("options.renderDistance").range(2, 32, 1);
        SIMULATION_DISTANCE = vanilla("simulationDistance", Category.QUALITY, Integer.class, 12,
                () -> mc().options.simulationDistance().get(), v -> mc().options.simulationDistance().set(v));
        SIMULATION_DISTANCE.name("options.simulationDistance").range(5, 32, 1);
        PRIORITIZE_CHUNK_UPDATES = vanilla("prioritizeChunkUpdates", Category.QUALITY, net.minecraft.client.PrioritizeChunkUpdates.class,
                net.minecraft.client.PrioritizeChunkUpdates.NONE,
                () -> mc().options.prioritizeChunkUpdates().get(), v -> mc().options.prioritizeChunkUpdates().set(v));
        PRIORITIZE_CHUNK_UPDATES.name("options.prioritizeChunkUpdates").choices(net.minecraft.client.PrioritizeChunkUpdates.values())
                .label(v -> Component.translatable(v.getKey()))
                // the defer mode is the master (ChunkDeferPolicy): under Always nothing is rebuilt inside the frame
                .unavailable(() -> chunkBuildDeferMode() == DeferMode.ALWAYS ? Component.translatable("iroh.reason.deferAlways") : null);
        GRAPHICS = vanilla("graphics", Category.QUALITY, GraphicsStatus.class, GraphicsStatus.FANCY,
                () -> mc().options.graphicsMode().get(), v -> { mc().options.graphicsMode().set(v); refreshLeaves(false); });
        GRAPHICS.name("options.graphics").choices(GraphicsStatus.FAST, GraphicsStatus.FANCY, GraphicsStatus.FABULOUS)
                .label(v -> Component.translatable(v.getKey()))
                .choiceUnavailable(v -> v == GraphicsStatus.FABULOUS ? Availability.fabulous() : null);
        PARTICLES = vanilla("particles", Category.QUALITY, net.minecraft.client.ParticleStatus.class, net.minecraft.client.ParticleStatus.ALL,
                () -> mc().options.particles().get(), v -> mc().options.particles().set(v));
        PARTICLES.name("options.particles").choices(net.minecraft.client.ParticleStatus.MINIMAL, net.minecraft.client.ParticleStatus.DECREASED, net.minecraft.client.ParticleStatus.ALL)
                .label(v -> Component.translatable(v.getKey()));
        CLOUDS = vanilla("clouds", Category.QUALITY, net.minecraft.client.CloudStatus.class, net.minecraft.client.CloudStatus.FANCY,
                () -> mc().options.cloudStatus().get(), v -> mc().options.cloudStatus().set(v));
        CLOUDS.name("options.renderClouds").choices(net.minecraft.client.CloudStatus.values()).label(v -> Component.translatable(v.getKey()));
        ENTITY_SHADOWS = vanilla("entityShadows", Category.QUALITY, Boolean.class, true,
                () -> mc().options.entityShadows().get(), v -> mc().options.entityShadows().set(v));
        ENTITY_SHADOWS.name("options.entityShadows");
        ENTITY_DISTANCE_SCALING = vanilla("entityDistanceScaling", Category.QUALITY, Integer.class, 100,
                () -> (int) Math.round(mc().options.entityDistanceScaling().get() * 100.0),
                v -> mc().options.entityDistanceScaling().set(v * 0.01));
        ENTITY_DISTANCE_SCALING.name("options.entityDistanceScaling").range(50, 500, 25)
                .label(v -> Component.literal(v + "%"));
        // P1-11 item 3: the rest of vanilla's Video Settings screen (they were missing from Iroh's screen; vanilla's own code
        // honours them: GameRenderer, AbstractClientPlayer, RenderStateShard, GameRenderer.processBlurEffect)
        DISTORTION_EFFECTS = percent("screenEffectScale", 100, () -> mc().options.screenEffectScale(), "options.screenEffectScale");
        FOV_EFFECTS = percent("fovEffectScale", 100, () -> mc().options.fovEffectScale(), "options.fovEffectScale");
        GLINT_SPEED = percent("glintSpeed", 50, () -> mc().options.glintSpeed(), "options.glintSpeed");
        GLINT_STRENGTH = percent("glintStrength", 75, () -> mc().options.glintStrength(), "options.glintStrength");
        MENU_BLURRINESS = vanilla("menuBackgroundBlurriness", Category.QUALITY, Integer.class, 5,
                () -> mc().options.menuBackgroundBlurriness().get(), v -> mc().options.menuBackgroundBlurriness().set(v));
        MENU_BLURRINESS.name("options.accessibility.menu_background_blurriness").range(0, 10, 1)
                .label(v -> v == 0 ? Component.translatable("options.off") : Component.literal(String.valueOf(v)));
        BIOME_BLEND = vanilla("biomeBlendRadius", Category.QUALITY, Integer.class, 2,
                () -> mc().options.biomeBlendRadius().get(),
                v -> { mc().options.biomeBlendRadius().set(v); mc().levelRenderer.allChanged(); });
        BIOME_BLEND.name("options.biomeBlendRadius").range(0, 7, 1)
                .label(v -> Component.literal("%d x %d".formatted(v * 2 + 1, v * 2 + 1)));
        MIPMAPS = vanilla("mipmapLevels", Category.QUALITY, Integer.class, 4,
                () -> mc().options.mipmapLevels().get(),
                v -> { mc().options.mipmapLevels().set(v); mc().updateMaxMipLevel(v); mc().delayTextureReload(); });
        MIPMAPS.name("options.mipmapLevels").choices(0, 1, 2, 3, 4).label(v -> Component.literal(String.valueOf(v)));

        // ---- finishing touches ----
        AMBIENT_OCCLUSION.applier = v -> {
            mc().options.ambientOcclusion().set(v > 0);
            config.ambientOcclusion = v;
            mc().levelRenderer.allChanged();
        };
        UNIQUE_OPAQUE_LAYER.applier = v -> {
            config.uniqueOpaqueLayer = v;
            net.vulkanmod.render.vertex.TerrainRenderType.updateMapping();
            mc().levelRenderer.allChanged();
        };
        BACKFACE_CULLING.applier = v -> {
            config.backFaceCulling = v;
            mc().levelRenderer.allChanged();
        };
        BUILDER_THREADS.applier = v -> {
            config.builderThreads = v;
            net.vulkanmod.render.chunk.WorldRenderer.getInstance().getTaskDispatcher().createThreads(v);
        };
        FRAME_QUEUE_SIZE.applier = v -> {
            config.frameQueueSize = v;
            net.vulkanmod.vulkan.Renderer.scheduleSwapChainUpdate();
        };
        WINDOW_MODE.applier = v -> {
            boolean exclusive = v == WindowMode.EXCLUSIVE_FULLSCREEN;
            mc().options.fullscreen().set(exclusive);
            config.windowMode = v.mode;
            net.vulkanmod.config.option.Options.fullscreenDirty = true;
        };
        // Settings that change what the chunk mesher produces need the sections rebuilt.
        ENABLE_VIGNETTE.applier = v -> config.enableVignette = v;
        FOG_DISTANCE_CHUNKS.applier = v -> config.fogDistanceChunks = v;
        LEAF_CULLING.applier = v -> { config.leafCulling = v; applyLeafCulling(true); };
        LEAF_CULLING_DEPTH.applier = v -> { config.leafCullingDepth = v; applyLeafCulling(true); };
        LEAF_CULLING_REJECTION.applier = v -> { config.leafCullingRejection = v; applyLeafCulling(true); };
        CHUNK_BUILD_DEFER_MODE.applier = v -> config.chunkBuildDeferMode = v.name();
        dev.elemore.iroh.lod.config.LodOptions.register(); // VL-0: Distant Terrain rows (flat lod.* keys)
        dev.elemore.iroh.perf.PerfOptions.register(); // PERF-OPTS: present mode, hitch switches, disk caches
    }

    /** shaderPack is a plain string; kept out of the generic helpers because it has no widget. */
    private static Opt<String> stringOpt(String id) {
        Opt<String> o = new Opt<>(id, String.class, "", Category.SHADERS);
        o.storage = Storage.READ_ONLY;
        o.getter = () -> config.shaderPack;
        o.store = v -> config.shaderPack = v;
        return reg(o);
    }

    private static Minecraft mc() {
        return Minecraft.getInstance();
    }

    static {
        ANIM_ENABLED = bool("animEnabled", Category.ANIMATIONS, true, c -> c.animEnabled, (c, v) -> c.animEnabled = v);
        ANIM_REDSTONE = bool("animRedstone", Category.ANIMATIONS, true, c -> c.animRedstone, (c, v) -> c.animRedstone = v);
        ANIM_DOORS = bool("animDoors", Category.ANIMATIONS, true, c -> c.animDoors, (c, v) -> c.animDoors = v);
        ANIM_TRAPDOORS = bool("animTrapdoors", Category.ANIMATIONS, true, c -> c.animTrapdoors, (c, v) -> c.animTrapdoors = v);
        ANIM_FENCE_GATES = bool("animFenceGates", Category.ANIMATIONS, true, c -> c.animFenceGates, (c, v) -> c.animFenceGates = v);
        ANIM_LEVERS = bool("animLevers", Category.ANIMATIONS, true, c -> c.animLevers, (c, v) -> c.animLevers = v);
        ANIM_BUTTONS = bool("animButtons", Category.ANIMATIONS, true, c -> c.animButtons, (c, v) -> c.animButtons = v);
        ANIM_REPEATERS = bool("animRepeaters", Category.ANIMATIONS, true, c -> c.animRepeaters, (c, v) -> c.animRepeaters = v);
        ANIM_CAULDRON = bool("animCauldron", Category.ANIMATIONS, true, c -> c.animCauldron, (c, v) -> c.animCauldron = v);
        ANIM_COMPOSTER = bool("animComposter", Category.ANIMATIONS, true, c -> c.animComposter, (c, v) -> c.animComposter = v);
        ANIM_DRIPLEAF = bool("animDripleaf", Category.ANIMATIONS, true, c -> c.animDripleaf, (c, v) -> c.animDripleaf = v);
        ANIM_REDSTONE_DUST = bool("animRedstoneDust", Category.ANIMATIONS, true, c -> c.animRedstoneDust, (c, v) -> c.animRedstoneDust = v);
        ANIM_BOOKSHELF = bool("animBookshelf", Category.ANIMATIONS, true, c -> c.animBookshelf, (c, v) -> c.animBookshelf = v);
        ANIM_CAMPFIRE = bool("animCampfire", Category.ANIMATIONS, true, c -> c.animCampfire, (c, v) -> c.animCampfire = v);
        ANIM_VAULT = bool("animVault", Category.ANIMATIONS, true, c -> c.animVault, (c, v) -> c.animVault = v);
        ANIM_CHEST = bool("animChest", Category.ANIMATIONS, true, c -> c.animChest, (c, v) -> c.animChest = v);
        ANIM_SHULKER = bool("animShulker", Category.ANIMATIONS, true, c -> c.animShulker, (c, v) -> c.animShulker = v);
        ANIM_JUKEBOX = bool("animJukebox", Category.ANIMATIONS, true, c -> c.animJukebox, (c, v) -> c.animJukebox = v);
        ANIM_LECTERN = bool("animLectern", Category.ANIMATIONS, true, c -> c.animLectern, (c, v) -> c.animLectern = v);
        ANIM_BELL = bool("animBell", Category.ANIMATIONS, true, c -> c.animBell, (c, v) -> c.animBell = v);
        ANIM_END_FRAME = bool("animEndFrame", Category.ANIMATIONS, true, c -> c.animEndFrame, (c, v) -> c.animEndFrame = v);
        ANIM_LANTERN = bool("animLantern", Category.ANIMATIONS, true, c -> c.animLantern, (c, v) -> c.animLantern = v);
        ANIM_CHAIN = bool("animChain", Category.ANIMATIONS, true, c -> c.animChain, (c, v) -> c.animChain = v);
        ANIM_SWING_WEATHER = bool("animSwingWeather", Category.ANIMATIONS, true, c -> c.animSwingWeather, (c, v) -> c.animSwingWeather = v);
        ANIM_DISTANCE = integer("animDistance", Category.ANIMATIONS, 32, c -> c.animDistance, (c, v) -> c.animDistance = v);
        ANIM_DISTANCE.range(8, 128, 8).label(v -> Component.translatable("iroh.options.blocks", v));
        ANIM_PERMANENT_DISTANCE = integer("animPermanentDistance", Category.ANIMATIONS, 64, c -> c.animPermanentDistance, (c, v) -> c.animPermanentDistance = v);
        ANIM_PERMANENT_DISTANCE.range(8, 128, 8).label(v -> Component.translatable("iroh.options.blocks", v));
        ANIM_SPEED = integer("animSpeed", Category.ANIMATIONS, 100, c -> c.animSpeed, (c, v) -> c.animSpeed = v);
        ANIM_SPEED.range(50, 200, 10).label(v -> Component.literal(v + "%"));
        ANIM_SWING_INTENSITY = integer("animSwingIntensity", Category.ANIMATIONS, 100, c -> c.animSwingIntensity, (c, v) -> c.animSwingIntensity = v);
        ANIM_SWING_INTENSITY.range(0, 200, 10).label(v -> Component.literal(v + "%"));
        ANIM_EASING = enumOpt("animEasing", Category.ANIMATIONS, dev.elemore.iroh.anim.AnimEasing.class, dev.elemore.iroh.anim.AnimEasing.DEFAULT,
                c -> parse(dev.elemore.iroh.anim.AnimEasing.class, c.animEasing, dev.elemore.iroh.anim.AnimEasing.DEFAULT), (c, v) -> c.animEasing = v.name());
        ANIM_EASING.label(v -> Component.translatable("iroh.options.animEasing." + v.name().toLowerCase()));
        ANIM_ROWS = List.copyOf(inCategory(Category.ANIMATIONS));
    }

    // =====================================================================================================
    // Registry access
    // =====================================================================================================

    public static List<Opt<?>> all() { return new ArrayList<>(BY_ID.values()); }

    public static Opt<?> byId(String id) { return BY_ID.get(id); }

    public static List<Opt<?>> inCategory(Category c) {
        List<Opt<?>> out = new ArrayList<>();
        for (Opt<?> o : BY_ID.values()) if (o.category == c) out.add(o);
        return out;
    }

    public static Config config() { return config; }

    /** True once an option that needs a restart was applied in this session. */
    public static boolean restartPending() { return restartPending; }

    private static void runReload(Reload r) {
        Minecraft m = Minecraft.getInstance();
        if (m == null) return;
        switch (r) {
            case RELOAD_CHUNKS -> { if (m.levelRenderer != null) m.levelRenderer.allChanged(); }
            case RELOAD_RESOURCES -> m.delayTextureReload();
            default -> { }
        }
    }

    // =====================================================================================================
    // Hooks other code reads (static, allocation free)
    // =====================================================================================================

    /** Vignette on? Read by the Gui.renderVignette cancel (priority 1500). */
    public static boolean vignette() { return config.enableVignette; }


    /** Terrain fog setting: -1 off, 0 vanilla; any other value is unverified and reads as vanilla. */
    public static int fogDistanceChunks() {
        int v = config.fogDistanceChunks;
        return v == -1 ? -1 : 0;
    }

    /** Leaf culling on (P1-10: the single source of truth is config/iroh.json; apiimpl.LeafCulling mirrors it). */
    public static boolean leafCulling() { return config.leafCulling; }

    /** Percentage 0..100 of partly covered inner leaf faces hidden anyway (Cull Fewer Leaves {@code randomRejection}). */
    public static int leafCullingRejection() { return config.leafCullingRejection; }

    /** Layers of leaves (1..4, fancy leaves) that must cover a face before it is culled. */
    public static int leafCullingDepth() { return config.leafCullingDepth; }

    /**
     * Pushes the three leaf-culling settings into the mesher ({@code apiimpl.LeafCulling}); with {@code rebuild}, one
     * {@code allChanged()} when that changed anything (a world mesh rebuild, never a storm).
     */
    public static void applyLeafCulling(boolean rebuild) {
        boolean changed = dev.elemore.iroh.apiimpl.LeafCulling.set(config.leafCulling, config.leafCullingDepth, config.leafCullingRejection);
        if (changed && rebuild) {
            try {
                Minecraft m = Minecraft.getInstance();
                if (m != null && m.levelRenderer != null) m.levelRenderer.allChanged();
            } catch (Throwable t) {
                LOGGER.debug("leaf culling rebuild skipped: {}", t.toString());
            }
        }
    }

    /** Hook for the chunk scheduler: how player-changed sections are rebuilt. Base behaviour is ALWAYS (all async). */
    public static DeferMode chunkBuildDeferMode() { return parse(DeferMode.class, config.chunkBuildDeferMode, DeferMode.ALWAYS); }

    /** Fancy leaves? FANCY / FAST override, DEFAULT follows the vanilla Graphics setting. */
    public static boolean leavesFancy(boolean vanillaFancy) {
        return switch (LEAVES_QUALITY.get()) {
            case FANCY -> true;
            case FAST -> false;
            default -> vanillaFancy;
        };
    }

    /** Called once when the Minecraft constructor has finished (window, Vulkan device and options exist). */
    public static void onGameStart() {
        try {
            dev.elemore.iroh.ui.CapabilityReport.get().logBlock();
        } catch (Throwable t) {
            LOGGER.warn("Capability report failed: {}", t.toString());
        }
        if (LEAVES_QUALITY.get() != LeavesQuality.DEFAULT) refreshLeaves(false);
        dev.elemore.iroh.temporal.UpscaleSettings.apply(config); // P4-1b: no-op while the upscaler is Off
        dev.elemore.iroh.perf.PerfOptions.applyAtStart(); // PERF-OPTS: saved values into the runtime switches
        // P1-11: the meshers read vanilla's Smooth Lighting boolean (Minecraft.useAmbientOcclusion) for on/off and Iroh's
        // ambientOcclusion for the sub-block mode. The screen shows iroh.json, so make the boolean agree with it at boot;
        // before this a stale options.txt value could leave the screen on "On" with flat lighting.
        try {
            Minecraft m = Minecraft.getInstance();
            if (m != null && m.options != null && m.options.ambientOcclusion().get() != (config.ambientOcclusion > 0)) {
                LOGGER.info("Iroh: smooth lighting in options.txt ({}) disagreed with iroh.json ({}); iroh.json wins",
                        m.options.ambientOcclusion().get(), config.ambientOcclusion);
                m.options.ambientOcclusion().set(config.ambientOcclusion > 0);
            }
        } catch (Throwable t) {
            LOGGER.debug("smooth lighting sync skipped: {}", t.toString());
        }
    }

    /** Re-applies the render-type switch for leaves (vanilla's ItemBlockRenderTypes.setFancy, filtered by our mixin). */
    public static void refreshLeaves(boolean rebuild) {
        try {
            Minecraft m = Minecraft.getInstance();
            if (m == null || m.options == null) return;
            net.minecraft.client.renderer.ItemBlockRenderTypes.setFancy(Minecraft.useFancyGraphics());
            if (rebuild && m.levelRenderer != null) m.levelRenderer.allChanged();
        } catch (Throwable t) {
            LOGGER.debug("leaves refresh skipped: {}", t.toString());
        }
    }

    // =====================================================================================================
    // File
    // =====================================================================================================

    /**
     * Binds the registry to {@code cfg}, then loads {@code configDir/iroh.json}. When that file does not exist: migrate
     * {@code vulkanmod_settings.json} (kept in place), then seed the pack options from the leftover Sodium / Sodium
     * Extra / Iris / Cull Fewer Leaves config, then write iroh.json. Returns the log lines of what it did.
     */
    public static List<String> load(Config cfg, Path dir) {
        config = cfg;
        configDir = dir;
        List<String> log = new ArrayList<>();
        Path file = dir.resolve(FILE);
        if (Files.isRegularFile(file)) {
            JsonObject root = readFile(file, log);
            boolean saveNow = migrateTier(root, log); // writes renderTier, so the migration logs once
            if (root != null && !hasAnimKeys(root)) {
                PackMigration.fwa(dir.resolve("fwa.json"), config, log);
                saveNow = true; // writes the animation keys, so the import happens once
            }
            if (dev.elemore.iroh.lod.config.LodMigration.apply(dir, log)) saveNow = true; // VL-0: one-time Vista import
            if (saveNow) save();
            applyLeafCulling(false);
            // P4-1b: the upscaler choice is known before the Vulkan device exists (device features are enabled at creation)
            dev.elemore.iroh.temporal.DeviceCaps.configRequested = dev.elemore.iroh.temporal.UpscaleSettings.wantsDeviceFeatures(config);
            dev.elemore.iroh.rt.game.RtSwitch.setConfigTier(config.renderTier); // RT features are chosen at device creation (setter drops the cache)
            return log;
        }
        log.add("no " + FILE + ": first run");
        Path legacy = dir.resolve(LEGACY_FILE);
        if (Files.isRegularFile(legacy)) {
            migrateLegacy(legacy, log);
        }
        PackMigration.apply(dir, config, log);
        dev.elemore.iroh.lod.config.LodMigration.apply(dir, log); // VL-0: one-time Vista import
        migrateTier(null, log);
        dev.elemore.iroh.rt.game.RtSwitch.setConfigTier(config.renderTier);
        save();
        applyLeafCulling(false);
        return log;
    }

    /**
     * TIER-0: when {@code renderTier} is missing or not a tier, derive it from the old keys (TierMigration) and log each
     * migration; the caller saves, so it happens once. @return true when config.renderTier was just set
     */
    static boolean migrateTier(JsonObject root, List<String> log) {
        if (RenderTier.parse(config.renderTier) != null) return false;
        Map<String, String> old = new LinkedHashMap<>();
        if (root != null) {
            for (String k : new String[]{"renderTier", "renderingLevel", "look", "rtPreset"}) {
                JsonElement e = root.get(k);
                if (e != null && e.isJsonPrimitive()) old.put(k, e.getAsString());
            }
        }
        old.put("shadersEnabled", String.valueOf(config.shadersEnabled));
        old.put("shaderPack", config.shaderPack);
        TierMigration.Result r = TierMigration.migrate(old);
        config.renderTier = r.tier().name();
        for (String l : r.log()) {
            log.add(l);
            LOGGER.info("Iroh: {}", l);
        }
        return true;
    }

    private static boolean hasAnimKeys(JsonObject root) {
        for (Opt<?> o : ANIM_ROWS) if (root.has(o.id)) return true;
        return false;
    }

    private static JsonObject readFile(Path file, List<String> log) {
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (Opt<?> o : BY_ID.values()) {
                if (o.storage == Storage.VANILLA || o.storage == Storage.TRANSIENT) continue;
                JsonElement e = root.get(o.id);
                if (e == null || e.isJsonNull()) continue;
                if (!o.fromJson(e)) log.add("ignored bad value for " + o.id + ": " + e);
            }
            // TEL-1: the old "FPS counter" flag (config/iroh.json before the Telemetry tab) becomes the overlay with its first line
            JsonElement legacyFps = root.get("showFps");
            if (legacyFps != null && !root.has("telemetryOverlay")) {
                try {
                    migrateShowFps(config, legacyFps.getAsBoolean(), log);
                } catch (RuntimeException ex) {
                    log.add("ignored bad value for showFps: " + legacyFps);
                }
            }
            return root;
        } catch (IOException | RuntimeException e) {
            log.add("could not read " + file + ": " + e);
            LOGGER.warn("Could not read {} ({}); using defaults for what it does not say", file, e.toString());
        }
        return null;
    }

    /** The old FPS counter showed "N FPS (avg. A / 1% low L)": the same three items stay on, in the overlay. */
    public static void migrateShowFps(Config c, boolean on, List<String> log) {
        c.telemetryOverlay = on;
        if (on) c.telFps = c.telAvg = c.telLow1 = true;
        log.add("showFps " + on + " -> telemetryOverlay " + on + (on ? " (FPS, average, 1% low)" : ""));
    }

    private static void migrateLegacy(Path legacy, List<String> log) {
        try {
            Config old = GSON.fromJson(Files.readString(legacy, StandardCharsets.UTF_8), Config.class);
            if (old == null) return;
            config.videoMode = old.videoMode;
            config.windowMode = old.windowMode;
            config.advCulling = old.advCulling;
            config.indirectDraw = old.indirectDraw;
            config.uniqueOpaqueLayer = old.uniqueOpaqueLayer;
            config.entityCulling = old.entityCulling;
            config.device = old.device;
            config.ambientOcclusion = old.ambientOcclusion;
            config.frameQueueSize = old.frameQueueSize;
            config.builderThreads = old.builderThreads;
            config.backFaceCulling = old.backFaceCulling;
            log.add("migrated " + LEGACY_FILE + " (kept in place)");
        } catch (IOException | RuntimeException e) {
            log.add("could not migrate " + legacy + ": " + e);
        }
    }

    /** The JSON text that save() writes. */
    public static String toJsonText() {
        JsonObject root = new JsonObject();
        root.addProperty("version", 1);
        for (Opt<?> o : BY_ID.values()) {
            if (o.storage == Storage.VANILLA || o.storage == Storage.TRANSIENT) continue;
            if (o == VIDEO_MODE && config.videoMode == null) continue;
            if (o == UPSCALE_QUALITY) { root.addProperty(o.id, config.upscaleQuality); continue; } // RQ-IRIS2-b
            root.add(o.id, o.toJson());
        }
        return GSON.toJson(root);
    }

    public static void save() {
        if (configDir == null) return;
        try {
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve(FILE), toJsonText() + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("Could not write {}: {}", FILE, e.toString());
        }
    }

    /** Every option id with its category, storage and default: used by the unit test and docs. */
    public static List<String> describeAll() {
        List<String> out = new ArrayList<>();
        for (Opt<?> o : BY_ID.values()) {
            out.add(o.id + " | " + o.category + " | " + o.storage + " | " + o.type.getSimpleName() + " | default "
                    + o.defaultValue + " | reload " + o.reload
                    + (o.choices != null ? " | choices " + Arrays.toString(o.choices.toArray()) : "")
                    + (o.choices == null && (o.max > o.min) ? " | range " + o.min + ".." + (o.maxSupplier != null ? "dynamic" : o.max) : ""));
        }
        return out;
    }
}
