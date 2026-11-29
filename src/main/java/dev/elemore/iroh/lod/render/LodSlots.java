// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista's LodSlots (owner code), relicensed into Iroh (card VL-6).

package dev.elemore.iroh.lod.render;

import dev.elemore.iroh.lod.data.SectionKey;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;

import java.util.*;

/**
 * The CPU side of the LOD renderer: the section slot table, neighbour links, the remesh queue and releases, and the
 * frame's section-table writes (scatter pairs), with no graphics API. Vista's rules (ClientLods.upload / evict), except
 * that the voxel heap is no longer allocated here: the residency heap ({@code lod.client.ResidencyHeap}, VL-5) places a
 * packed section and this table only records its voxel address (chunk << 29 | word). Render thread only.
 */
public final class LodSlots {
    public static final int WORDS = 24, NONE = -1;
    public static final int F_RESIDENT = 1, F_PINNED = 8;

    public final int maxSlots;
    private final SectionKey[] keyOf;
    private final Map<SectionKey, Integer> slotOf = new HashMap<>();
    private final boolean[] everMeshed;
    private final ArrayDeque<Integer> freeSlots = new ArrayDeque<>();
    private final List<Integer> freedThisFrame = new ArrayList<>();
    private int highSlot;
    private final LinkedHashSet<Integer> remesh = new LinkedHashSet<>();
    private final List<Integer> pendingReleases = new ArrayList<>();
    private final Long2IntLinkedOpenHashMap secWrites = new Long2IntLinkedOpenHashMap();
    public long dropped, added, evicted;

    public enum Result { OK, DROPPED }

    /** LOD-GAPS: told when a section first has a mesh (true) and when a meshed section leaves (false); {@link LodColumns}. */
    public interface MeshListener {
        void meshed(SectionKey k, boolean on);
    }

    public MeshListener listener;

    public LodSlots(int maxSlots) {
        this.maxSlots = maxSlots;
        keyOf = new SectionKey[maxSlots];
        everMeshed = new boolean[maxSlots];
        for (int s = maxSlots - 1; s >= 0; s--) freeSlots.push(s);
    }

    /** Slots freed last frame become reusable (their pages were released by the alloc pass of the frame that freed them). */
    public void beginFrame() {
        for (int s : freedThisFrame) freeSlots.push(s);
        freedThisFrame.clear();
    }

    public int highSlot() { return highSlot; }
    /** Slots freed this frame (reusable from the next one). */
    public boolean freeing() { return !freedThisFrame.isEmpty(); }
    public int resident() { return slotOf.size(); }
    public int remeshQueued() { return remesh.size(); }
    public Integer slot(SectionKey k) { return slotOf.get(k); }
    public SectionKey key(int slot) { return keyOf[slot]; }
    public boolean everMeshed(int slot) { return everMeshed[slot]; }
    public Map<SectionKey, Integer> slots() { return Collections.unmodifiableMap(slotOf); }

    /** Whether {@link #add} of {@code k} would find a slot now. */
    public boolean hasRoom(SectionKey k) {
        return slotOf.containsKey(k) || !freeSlots.isEmpty();
    }

    private void secWrite(long word, int value) {
        secWrites.put(word, value);
    }

    /** Adds or replaces a section whose packed bytes are at {@code voxelAddress}; DROPPED when no slot is left. */
    public Result add(SectionKey k, int voxelAddress, boolean update) {
        Integer existing = slotOf.get(k);
        int slot;
        if (existing != null) {
            slot = existing;
            secWrite((long) slot * WORDS + 4, voxelAddress);
        } else {
            if (freeSlots.isEmpty()) {
                dropped++;
                return Result.DROPPED;
            }
            slot = freeSlots.pop();
            everMeshed[slot] = false;
            highSlot = Math.max(highSlot, slot + 1);
            slotOf.put(k, slot);
            keyOf[slot] = k;
            int[] e = new int[WORDS];
            e[0] = k.x();
            e[1] = k.y();
            e[2] = k.z();
            e[3] = k.level();
            e[4] = voxelAddress;
            e[5] = F_RESIDENT;
            for (int d = 0; d < 6; d++) {
                Integer nb = slotOf.get(neighbour(k, d));
                e[6 + d] = nb == null ? NONE : nb;
                if (nb != null) {
                    secWrite((long) nb * WORDS + 6 + (d ^ 1), slot);
                    remesh.add(nb);
                }
            }
            for (int w = 0; w < WORDS; w++) secWrite((long) slot * WORDS + w, e[w]);
        }
        remesh.add(slot);
        if (update) for (int d = 0; d < 6; d++) {
            Integer nb = slotOf.get(neighbour(k, d));
            if (nb != null) remesh.add(nb);
        }
        added++;
        return Result.OK;
    }

    public boolean evict(SectionKey k) {
        Integer slot = slotOf.remove(k);
        if (slot == null) return false;
        remesh.remove(slot);
        if (everMeshed[slot] && listener != null) listener.meshed(k, false);
        everMeshed[slot] = false;
        keyOf[slot] = null;
        secWrite((long) slot * WORDS + 5, 0);
        for (int d = 0; d < 6; d++) {
            Integer n = slotOf.get(neighbour(k, d));
            if (n != null) {
                secWrite((long) n * WORDS + 6 + (d ^ 1), NONE);
                remesh.add(n);
            }
        }
        pendingReleases.add(slot);
        freedThisFrame.add(slot);
        evicted++;
        return true;
    }

    public static SectionKey neighbour(SectionKey k, int dir) {
        int s = (dir & 1) == 1 ? 1 : -1;
        return switch (dir >> 1) {
            case 0 -> new SectionKey(k.level(), k.x() + s, k.y(), k.z());
            case 1 -> new SectionKey(k.level(), k.x(), k.y() + s, k.z());
            default -> new SectionKey(k.level(), k.x(), k.y(), k.z() + s);
        };
    }

    /** {count, slot...} of the next remesh batch (marked meshed). */
    public int[] takeJobs(int max) {
        int nj = Math.min(max, remesh.size());
        int[] j = new int[1 + nj];
        j[0] = nj;
        var it = remesh.iterator();
        for (int i = 0; i < nj; i++) {
            j[1 + i] = it.next();
            if (!everMeshed[j[1 + i]] && listener != null) listener.meshed(keyOf[j[1 + i]], true);
            everMeshed[j[1 + i]] = true;
            it.remove();
        }
        return j;
    }

    /** {count, slot...} of evicted slots whose pages go back to the free ring. */
    public int[] takeReleases(int max) {
        int nr = Math.min(max, pendingReleases.size());
        int[] r = new int[1 + nr];
        r[0] = nr;
        for (int i = 0; i < nr; i++) r[1 + i] = pendingReleases.get(i);
        pendingReleases.subList(0, nr).clear();
        return r;
    }

    /** The frame's section-table writes as (word, value) pairs; the last write to a word wins. */
    public int[] takeWritePairs() {
        int[] pairs = new int[secWrites.size() * 2];
        int i = 0;
        for (var it = secWrites.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            pairs[i++] = (int) e.getLongKey();
            pairs[i++] = e.getIntValue();
        }
        secWrites.clear();
        return pairs;
    }
}
