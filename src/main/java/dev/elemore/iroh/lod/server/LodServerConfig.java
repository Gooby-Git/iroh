// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors. Originally Vista (owner code), relicensed into Iroh.

package dev.elemore.iroh.lod.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.elemore.iroh.lod.config.LodConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The server half's settings. On a dedicated server (no iroh.json: that is the client's settings file) they come from
 * {@code config/iroh-lod-server.json}, written with defaults on first run; in singleplayer and LAN the integrated server
 * reads {@code lod.*} from {@link LodConfig} (iroh.json) and only the landmark list comes from this file (the Vista
 * migration writes it there). Server-safe: Gson, Fabric Loader and {@link LodConfig} only.
 */
public final class LodServerConfig {
    public static final String FILE = "iroh-lod-server.json";
    private static final Logger LOG = LogManager.getLogger("Iroh");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public record Landmark(String name, int x, int z, int radius) {}

    private static volatile List<Landmark> landmarks = List.of();

    private LodServerConfig() {}

    public static List<Landmark> landmarks() {
        return landmarks;
    }

    /** @param dedicated true on a dedicated server: the file also carries the scalar options and is created when missing */
    public static void load(boolean dedicated) {
        load(FabricLoader.getInstance().getConfigDir().resolve(FILE), dedicated, LodConfig.INSTANCE);
    }

    /** Test seam: a given file and config object. */
    public static void load(Path file, boolean dedicated, LodConfig c) {
        JsonObject o = null;
        try {
            if (Files.isRegularFile(file)) o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            LOG.warn("Distant Terrain: could not read {}, using defaults ({})", file, e.toString());
        }
        List<Landmark> lm = new ArrayList<>();
        if (o != null && o.has("landmarks") && o.get("landmarks").isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray("landmarks")) {
                try {
                    JsonObject l = e.getAsJsonObject();
                    int r = l.has("radius") ? l.get("radius").getAsInt() : 0;
                    if (r > 0) lm.add(new Landmark(l.get("name").getAsString(), l.get("x").getAsInt(), l.get("z").getAsInt(), Math.min(r, 1024)));
                } catch (RuntimeException ignored) {
                    LOG.warn("Distant Terrain: skipped a malformed landmark in {}", file);
                }
            }
        }
        landmarks = List.copyOf(lm);
        if (!dedicated) return;
        if (o != null) {
            c.enabled = bool(o, "enabled", c.enabled);
            c.serverStructurePass = bool(o, "structurePass", c.serverStructurePass);
            c.serverStructureRange = num(o, "structureRange", c.serverStructureRange, 0, LodConfig.STRUCTURE_RANGE_MAX);
            c.serverShareSeedTerrain = bool(o, "shareSeedTerrain", c.serverShareSeedTerrain);
            c.serverSharePlayerPositions = bool(o, "sharePlayerPositions", c.serverSharePlayerPositions);
            c.workerThreads = num(o, "workerThreads", c.workerThreads, 0, LodConfig.THREADS_MAX);
        }
        try {
            JsonObject out = new JsonObject();
            out.addProperty("enabled", c.enabled);
            out.addProperty("sharePlayerPositions", c.serverSharePlayerPositions);
            out.addProperty("shareSeedTerrain", c.serverShareSeedTerrain);
            out.addProperty("structurePass", c.serverStructurePass);
            out.addProperty("structureRange", c.serverStructureRange);
            out.addProperty("workerThreads", c.workerThreads);
            JsonArray arr = new JsonArray();
            if (o != null && o.has("landmarks") && o.get("landmarks").isJsonArray()) arr = o.getAsJsonArray("landmarks");
            out.add("landmarks", arr);
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(out), StandardCharsets.UTF_8);
        } catch (Exception e) {
            LOG.warn("Distant Terrain: could not write {} ({})", file, e.toString());
        }
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : d;
    }

    private static int num(JsonObject o, String k, int d, int min, int max) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? LodConfig.clamp(e.getAsInt(), min, max) : d;
    }
}
