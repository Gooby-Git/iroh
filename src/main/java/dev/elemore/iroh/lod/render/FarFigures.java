// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's FarPlayers (owner code), relicensed into Iroh (card VL-8).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.config.LodConfig;
import dev.elemore.iroh.lod.net.LodPackets;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Other players beyond entity range (Vista DESIGN.md section 13). The server sends positions every 250 ms; each figure is
 * drawn {@value #DELAY_MS} ms in the past, between the two samples around that moment, so it moves smoothly, and walks
 * with a stride phase from the distance it covered. No Minecraft types: {@link World} answers the three questions that
 * need the game (is the real model here, the skin colours, the name). All figures go in one instanced draw from
 * {@link LodRenderer}. Positions arrive on the network thread ({@link #accept}); everything else is the render thread.
 */
public final class FarFigures implements LodScene.FigureSource {
    public static final long DELAY_MS = 300;
    public static final int MAX = LodScene.FigureSource.MAX, STRIDE = LodScene.FigureSource.STRIDE;
    /** Default part colours (head, body, arms, legs; RGBA8 little endian = 0xAABBGGRR) while a skin is unknown. */
    public static final int[] DEFAULT = {0xFF6A86B4, 0xFFA8A800, 0xFF6A86B4, 0xFF8A3A2E};

    /** The game's side of a figure. */
    public interface World {
        /** The real player model is on screen (tracked by the client): its figure is hidden. */
        boolean tracked(UUID id);

        /** Four RGBA8 part colours or null for {@link #DEFAULT}. */
        int[] colours(UUID id);

        /** The tab-list name or null. */
        String name(UUID id);
    }

    private record Sample(long time, double x, double y, double z, float yaw, int state) {}

    private static final class Track {
        final ArrayDeque<Sample> samples = new ArrayDeque<>();
        double lastX, lastZ, phase;
        boolean started;
    }

    /** What was drawn last frame, for the name tags. */
    public record Visible(UUID id, double x, double y, double z, float scale) {}

    private final ConcurrentLinkedQueue<List<LodPackets.FarPlayer>> inbox = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Track> tracks = new HashMap<>();
    private final List<Visible> visible = new ArrayList<>();
    private volatile List<Visible> visibleView = List.of();
    private final World world;
    private volatile long clock = -1;

    public FarFigures(World world) {
        this.world = world;
    }

    /** Any thread: a FarPlayers packet. An empty list clears every figure. */
    public void accept(List<LodPackets.FarPlayer> players) {
        inbox.add(players);
    }

    /** Any thread (a disconnect): forget everything. */
    public void clear() {
        inbox.clear();
        inbox.add(List.of());
    }

    /** Fixed clock for offline checks (null = wall clock); ms. */
    public void clock(long nowMs) {
        clock = nowMs;
    }

    /** What the last {@link #build} drew (render thread writes it, any thread reads a copy). */
    public List<Visible> visible() {
        return visibleView;
    }

    /** The tab-list name of a figure (the game side), null when unknown. */
    public String worldName(UUID id) {
        return world.name(id);
    }

    public int tracked() {
        return tracks.size();
    }

    private void drain(long now) {
        List<LodPackets.FarPlayer> p;
        while ((p = inbox.poll()) != null) {
            Set<UUID> seen = new HashSet<>();
            for (LodPackets.FarPlayer f : p) {
                seen.add(f.id());
                Track t = tracks.computeIfAbsent(f.id(), k -> new Track());
                t.samples.addLast(new Sample(now, f.x(), f.y(), f.z(), f.yaw(), f.state()));
                while (t.samples.size() > 6) t.samples.removeFirst();
            }
            tracks.keySet().retainAll(seen);
        }
    }

    @Override
    public int build(ByteBuffer out, double camX, double camY, double camZ, float pixelBlocks) {
        long now = clock >= 0 ? clock : System.currentTimeMillis();
        drain(now);
        visible.clear();
        int n = 0;
        if (!tracks.isEmpty() && LodConfig.INSTANCE.farPlayers) {
            long at = now - DELAY_MS;
            for (Map.Entry<UUID, Track> e : tracks.entrySet()) {
                if (n == MAX) break;
                if (world.tracked(e.getKey())) continue; // the real model is here
                Track t = e.getValue();
                Sample a = null, b = null;
                for (Sample s : t.samples) {
                    if (s.time <= at) a = s;
                    else { b = s; break; }
                }
                if (a == null) a = t.samples.peekFirst();
                if (b == null) b = a;
                double k = b.time == a.time ? 1 : Math.max(0, Math.min(1, (double) (at - a.time) / (b.time - a.time)));
                double x = a.x + (b.x - a.x) * k, y = a.y + (b.y - a.y) * k, z = a.z + (b.z - a.z) * k;
                float dyaw = ((b.yaw - a.yaw) % 360 + 540) % 360 - 180;
                float yaw = a.yaw + dyaw * (float) k;
                int state = k < 0.5 ? a.state : b.state;

                // walk cycle from distance covered: about the vanilla limb swing rate
                double moved = t.started ? Math.hypot(x - t.lastX, z - t.lastZ) : 0;
                t.started = true;
                t.lastX = x;
                t.lastZ = z;
                t.phase = (t.phase + moved * 2.66) % (Math.PI * 2);
                double speed = b == a ? 0 : Math.hypot(b.x - a.x, b.z - a.z) / ((b.time - a.time) / 1000.0);
                float amount = (float) Math.max(0, Math.min(1, speed / 5.6));

                double rx = x - camX, ry = y - camY, rz = z - camZ;
                double d = Math.sqrt(rx * rx + ry * ry + rz * rz);
                float scale = (float) Math.max(1, d * pixelBlocks * LodConfig.INSTANCE.farPlayerMinPixels / 1.8);
                int[] c = world.colours(e.getKey());
                if (c == null || c.length < 4) c = DEFAULT;
                out.putFloat((float) rx).putFloat((float) ry).putFloat((float) rz).putFloat((float) Math.toRadians(yaw));
                out.putFloat(state).putFloat((float) t.phase).putFloat(amount).putFloat(scale);
                out.putInt(c[0]).putInt(c[1]).putInt(c[2]).putInt(c[3]);
                visible.add(new Visible(e.getKey(), x, y, z, scale));
                n++;
            }
        }
        visibleView = List.copyOf(visible);
        return n;
    }
}
