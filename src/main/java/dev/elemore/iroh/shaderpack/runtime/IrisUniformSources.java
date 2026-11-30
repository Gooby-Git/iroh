// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (c) the Iris contributors (IrisShaders/Iris)
// Derived from Iris (LGPL-3.0-only), branch 1.21.1 commit 12ea3bf1: common/src/main/java/net/irisshaders/iris/uniforms/
//   BiomeUniforms.java, CommonUniforms.java, IdMapUniforms.java, transforms/SmoothedFloat.java, parsing/BiomeCategories.java,
//   mixin/MixinBiomes.java, shaderpack/IrisDefines.java, api/v0/item/IrisItemLightProvider.java, IrisExclusiveUniforms.java,
//   mixin/MixinLightTexture.java (darknessLightFactor), mixin/MixinLevelRenderer.java (cloudTime).
// Modified by Iroh contributors (IRIS-1): the uniform providers re-shaped as plain functions over Minecraft's client state for
// Iroh's uniform map (GameInputs); no GL or uniform-holder code; vanilla biome ids from the 1.21.1 registration order.
// Modified by Iroh contributors (IRIS-3): player state / Iris-exclusive uniforms (playerState), darknessLightFactor computed
// from LightTexture's formula instead of a mixin capture, cloudTime from the client tick count.
package dev.elemore.iroh.shaderpack.runtime;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;

/**
 * IRIS-1: the Iris uniforms Iroh's {@link GameInputs} lacked (biome*, held item id / light, smoothed eye brightness and
 * wetness, night vision / blindness / darkness scales, player mood) with Iris' formulas. Render thread only.
 */
public final class IrisUniformSources {
    private IrisUniformSources() {}

    static int biomeId(ResourceLocation key) {
        if (key == null || !"minecraft".equals(key.getNamespace()))
            return 0;
        return dev.elemore.iroh.shaderpack.IrisDefines.biomeId(key.getPath());
    }

    /** BiomeUniforms.getBiomeCategory: the first matching tag wins, in Iris' order */
    static int category(Holder<Biome> h) {
        String c;
        if (h.is(BiomeTags.WITHOUT_WANDERING_TRADER_SPAWNS)) c = "NONE";
        else if (h.is(BiomeTags.HAS_VILLAGE_SNOWY)) c = "ICY";
        else if (h.is(BiomeTags.IS_HILL)) c = "EXTREME_HILLS";
        else if (h.is(BiomeTags.IS_TAIGA)) c = "TAIGA";
        else if (h.is(BiomeTags.IS_OCEAN)) c = "OCEAN";
        else if (h.is(BiomeTags.IS_JUNGLE)) c = "JUNGLE";
        else if (h.is(BiomeTags.IS_FOREST)) c = "FOREST";
        else if (h.is(BiomeTags.IS_BADLANDS)) c = "MESA";
        else if (h.is(BiomeTags.IS_NETHER)) c = "NETHER";
        else if (h.is(BiomeTags.IS_END)) c = "THE_END";
        else if (h.is(BiomeTags.IS_BEACH)) c = "BEACH";
        else if (h.is(BiomeTags.HAS_DESERT_PYRAMID)) c = "DESERT";
        else if (h.is(BiomeTags.IS_RIVER)) c = "RIVER";
        else if (h.is(BiomeTags.HAS_CLOSER_WATER_FOG)) c = "SWAMP";
        else if (h.is(BiomeTags.PLAYS_UNDERWATER_MUSIC)) c = "UNDERGROUND";
        else if (h.is(BiomeTags.WITHOUT_ZOMBIE_SIEGES)) c = "MUSHROOM";
        else if (h.is(BiomeTags.IS_MOUNTAIN)) c = "MOUNTAIN";
        else c = "PLAINS";
        return dev.elemore.iroh.shaderpack.IrisDefines.CATEGORIES.indexOf(c);
    }

    /** Iris SmoothedFloat: exponential approach with separate half-lives (in ticks: x0.1 s) up and down, per frame time */
    public static final class Smoothed {
        private final double kUp, kDown;
        private double acc;
        private boolean init;

        public Smoothed(double halfLifeUp, double halfLifeDown) {
            kUp = Math.log(2) / (halfLifeUp * 0.1);
            kDown = Math.log(2) / (halfLifeDown * 0.1);
        }

        public double update(double v, double frameSeconds) {
            if (!init) {
                init = true;
                acc = v;
                return acc;
            }
            double f = 1 - Math.exp(-(v > acc ? kUp : kDown) * frameSeconds);
            acc = (1 - f) * acc + f * v;
            return acc;
        }

        public void reset() {
            init = false;
        }
    }

    private static final Smoothed EYE_X = new Smoothed(10, 10), EYE_Y = new Smoothed(10, 10), WET = new Smoothed(600, 200);

    /** ticks of the pack's half-life directives (Iris defaults 10 / 600 / 200) */
    private static double eyeHalf = 10, wetHalf = 600, dryHalf = 200;
    private static Smoothed eyeX = EYE_X, eyeY = EYE_Y, wet = WET;

    /** the pack's {@code eyeBrightnessHalflife / wetnessHalflife / drynessHalflife} (a change restarts the smoothing) */
    static void halfLives(double eye, double wetness, double dryness) {
        if (eye != eyeHalf) {
            eyeHalf = eye;
            eyeX = new Smoothed(eye, eye);
            eyeY = new Smoothed(eye, eye);
        }
        if (wetness != wetHalf || dryness != dryHalf) {
            wetHalf = wetness;
            dryHalf = dryness;
            wet = new Smoothed(wetness, dryness);
        }
    }

    /** writes the uniforms into {@code u}; {@code itemIds} maps an item id string to the pack's item.properties id (-1 none) */
    static void put(Map<String, double[]> u, float partialTick, double frameSeconds, java.util.function.ToIntFunction<String> itemIds) {
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        double[] eb = u.get("eyeBrightness");
        if (eb != null) // Iris casts the smoothed vec2 to ivec2
            u.put("eyeBrightnessSmooth", new double[]{(int) eyeX.update(eb[0], frameSeconds), (int) eyeY.update(eb[1], frameSeconds)});
        double[] rain = u.get("rainStrength");
        if (rain != null) {
            double r = Math.max(0, Math.min(1, rain[0]));
            u.put("rainStrength", new double[]{r});
            u.put("wetness", new double[]{wet.update(r, frameSeconds)});
        }
        if (player == null || mc.level == null) {
            for (String k : new String[]{"biome", "biome_category", "biome_precipitation", "rainfall", "temperature", "playerMood",
                    "constantMood", "darknessFactor", "nightVision", "blindness", "heldBlockLightValue", "heldBlockLightValue2"})
                u.put(k, new double[]{0});
            u.put("heldItemId", new double[]{-1});
            u.put("heldItemId2", new double[]{-1});
            return;
        }
        BlockPos pos = player.blockPosition();
        Holder<Biome> h = player.level().getBiome(pos);
        u.put("biome", new double[]{biomeId(h.unwrapKey().map(k -> k.location()).orElse(null))});
        u.put("biome_category", new double[]{category(h)});
        Biome.Precipitation p = h.value().getPrecipitationAt(pos);
        u.put("biome_precipitation", new double[]{p == Biome.Precipitation.RAIN ? 1 : p == Biome.Precipitation.SNOW ? 2 : 0});
        u.put("rainfall", new double[]{downfall(h.value())});
        u.put("temperature", new double[]{h.value().getBaseTemperature()});
        u.put("playerMood", new double[]{Math.max(0, Math.min(1, player.getCurrentMood()))});
        Entity cam = mc.getCameraEntity();
        double night = 0, blind = 0, dark = 0;
        if (cam instanceof LivingEntity le) {
            if (le.hasEffect(MobEffects.NIGHT_VISION))
                night = Math.max(0, Math.min(1, net.minecraft.client.renderer.GameRenderer.getNightVisionScale(le, partialTick)));
            MobEffectInstance b = le.getEffect(MobEffects.BLINDNESS);
            if (b != null)
                blind = b.isInfiniteDuration() ? 1 : Math.max(0, Math.min(1, b.getDuration() / 20.0));
            MobEffectInstance d = le.getEffect(MobEffects.DARKNESS);
            if (d != null)
                dark = d.getBlendFactor(le, partialTick);
        }
        if (night == 0 && player.hasEffect(MobEffects.CONDUIT_POWER)) // Iris: conduit power reads as night vision underwater
            night = Math.max(0, Math.min(1, player.getWaterVision()));
        u.put("nightVision", new double[]{night});
        u.put("blindness", new double[]{blind});
        u.put("darknessFactor", new double[]{dark});
        held(u, player, InteractionHand.MAIN_HAND, "", itemIds);
        held(u, player, InteractionHand.OFF_HAND, "2", itemIds);
        playerState(u, mc, player, partialTick);
    }

    private static double[] b(boolean v) {
        return new double[]{v ? 1 : 0};
    }

    private static double[] f(double v) {
        return new double[]{v};
    }

    /** client ticks counted here (LevelRenderer.ticks is private): Iris' cloudTime = (ticks + tickDelta) * 0.03 */
    private static long clientTicks, lastGameTime = Long.MIN_VALUE;

    /** IRIS-3: Iris' CommonUniforms player flags + IrisExclusiveUniforms (health / hunger / air / armor -1 outside survival) */
    static void playerState(Map<String, double[]> u, Minecraft mc, LocalPlayer player, float partialTick) {
        u.put("is_sneaking", b(player.isCrouching()));
        u.put("is_sprinting", b(player.isSprinting()));
        u.put("is_hurt", b(player.hurtTime > 0));
        u.put("is_invisible", b(player.isInvisible()));
        u.put("is_burning", b(player.isOnFire()));
        u.put("is_on_ground", b(player.onGround()));
        boolean survival = mc.gameMode != null && mc.gameMode.getPlayerMode().isSurvival();
        u.put("currentPlayerHealth", f(survival ? player.getHealth() / player.getMaxHealth() : -1));
        u.put("maxPlayerHealth", f(survival ? player.getMaxHealth() : -1));
        u.put("currentPlayerHunger", f(survival ? player.getFoodData().getFoodLevel() / 20.0 : -1));
        u.put("maxPlayerHunger", f(20));
        u.put("currentPlayerArmor", f(survival ? player.getArmorValue() / 50.0 : -1));
        u.put("maxPlayerArmor", f(50));
        u.put("currentPlayerAir", f(survival ? (double) player.getAirSupply() / player.getMaxAirSupply() : -1));
        u.put("maxPlayerAir", f(survival ? player.getMaxAirSupply() : -1));
        u.put("firstPersonCamera", b(switch (mc.options.getCameraType()) {
            case THIRD_PERSON_BACK, THIRD_PERSON_FRONT -> false;
            default -> true;
        }));
        u.put("isSpectator", b(mc.gameMode != null && mc.gameMode.getPlayerMode() == net.minecraft.world.level.GameType.SPECTATOR));
        Entity cam = mc.getCameraEntity();
        if (cam != null) {
            net.minecraft.world.phys.Vec3 fw = cam.getForward();
            u.put("playerBodyVector", new double[]{fw.x, fw.y, fw.z});
            net.minecraft.world.phys.Vec3 look = cam instanceof LivingEntity le ? le.getViewVector(partialTick) : net.minecraft.world.phys.Vec3.ZERO;
            u.put("playerLookVector", new double[]{look.x, look.y, look.z});
        }
        // LightTexture.updateLightTexture: h = darknessGamma * scale; calculateDarknessScale(player, h, pt) = max(0, cos((tickCount
        // - pt) * PI * 0.025) * 0.45 * h); Iris captures it times darknessEffectScale (MixinLightTexture)
        double scale = mc.options.darknessEffectScale().get();
        MobEffectInstance dk = player.getEffect(MobEffects.DARKNESS);
        double gamma = (dk != null ? dk.getBlendFactor(player, partialTick) : 0) * scale;
        double dl = Math.max(0, Math.cos((player.tickCount - partialTick) * Math.PI * 0.025) * 0.45 * gamma);
        u.put("darknessLightFactor", f(dl * scale));
        var level = mc.level;
        u.put("cloudHeight", f(level.effects().getCloudHeight()));
        u.put("logicalHeightLimit", f(level.dimensionType().logicalHeight()));
        u.put("ambientLight", f(level.dimensionType().ambientLight()));
        u.put("currentColorSpace", f(0)); // Iris video setting, default SRGB
        long gt = level.getGameTime();
        if (gt != lastGameTime) {
            if (lastGameTime != Long.MIN_VALUE)
                clientTicks += Math.max(0, Math.min(20, gt - lastGameTime));
            lastGameTime = gt;
        }
        u.put("cloudTime", f((clientTicks + partialTick) * 0.03));
        var hit = mc.hitResult;
        int selId = 0;
        double[] selPos = {-256, -256, -256};
        if (hit instanceof net.minecraft.world.phys.BlockHitResult bh && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
            BlockPos bp = bh.getBlockPos();
            BlockState st = level.getBlockState(bp);
            if (!st.isAir() && level.getWorldBorder().isWithinBounds(bp)) {
                var ids = DrawIds.blockIds;
                selId = ids == null ? 0 : Math.max(0, ids.applyAsInt(BuiltInRegistries.BLOCK.getKey(st.getBlock()).toString()));
                net.minecraft.world.phys.Vec3 c = bp.getCenter().subtract(mc.gameRenderer.getMainCamera().getPosition());
                selPos = new double[]{c.x, c.y, c.z};
            }
        }
        // IrisExclusiveUniforms lightningBoltPosition: the first lightning bolt being rendered, camera-relative, w = 1
        double[] bolt = new double[4];
        for (Entity e : level.entitiesForRendering())
            if (e instanceof net.minecraft.world.entity.LightningBolt) {
                net.minecraft.world.phys.Vec3 p = e.getPosition(partialTick), c = mc.gameRenderer.getMainCamera().getPosition();
                bolt = new double[]{p.x - c.x, p.y - c.y, p.z - c.z, 1};
                break;
            }
        u.put("lightningBoltPosition", bolt);
        u.put("currentSelectedBlockId", f(selId));
        u.put("currentSelectedBlockPos", selPos);
    }

    private static final Map<Biome, Float> DOWNFALL = new java.util.WeakHashMap<>();
    private static java.lang.reflect.Field climate;
    private static java.lang.reflect.Method downfallGetter;

    /**
     * Biome.climateSettings and its record type are private (Iris reads them through a mixin): the field is found once
     * by being the record-typed field, the downfall as the record's second float component (hasPrecipitation,
     * temperature, temperatureModifier, downfall); cached per biome. Mapping-independent (no names).
     */
    static float downfall(Biome b) {
        Float f = DOWNFALL.get(b);
        if (f != null)
            return f;
        float v = 0;
        try {
            if (climate == null)
                for (java.lang.reflect.Field fl : Biome.class.getDeclaredFields())
                    if (fl.getType().isRecord() && fl.getType().getEnclosingClass() == Biome.class) {
                        int floats = 0;
                        for (java.lang.reflect.RecordComponent rc : fl.getType().getRecordComponents())
                            if (rc.getType() == float.class && ++floats == 2) {
                                fl.setAccessible(true);
                                downfallGetter = rc.getAccessor();
                                downfallGetter.setAccessible(true);
                                climate = fl;
                            }
                    }
            if (climate != null)
                v = (Float) downfallGetter.invoke(climate.get(b));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        DOWNFALL.put(b, v);
        return v;
    }

    private static void held(Map<String, double[]> u, LocalPlayer player, InteractionHand hand, String suffix,
                             java.util.function.ToIntFunction<String> itemIds) {
        ItemStack s = player.getItemInHand(hand);
        int id = -1, light = 0;
        if (s != null && !s.isEmpty()) {
            id = itemIds.applyAsInt(BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
            if (s.getItem() instanceof BlockItem bi) { // IrisItemLightProvider default: the block's light emission
                BlockState st = bi.getBlock().defaultBlockState();
                var props = s.getComponents().get(DataComponents.BLOCK_STATE);
                if (props != null)
                    st = props.apply(st);
                light = st.getLightEmission();
            }
        } else if (s != null) {
            id = itemIds.applyAsInt("minecraft:air");
        }
        u.put("heldItemId" + suffix, new double[]{id});
        u.put("heldBlockLightValue" + suffix, new double[]{light});
        u.put("heldBlockLightColor" + suffix, new double[]{1, 1, 1});
    }
}
