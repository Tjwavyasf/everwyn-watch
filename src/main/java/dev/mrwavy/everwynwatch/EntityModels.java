package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 3D models for every mob in the 3D view.
 *
 * Java Minecraft keeps its mob shapes in code, not in files, so for vanilla mobs this uses the official Bedrock
 * sample files Mojang publishes (same mobs, same texture layout). Like the client jar for item icons, they are
 * downloaded from Mojang's GitHub the first time a mob is seen and kept in config/everwyn-watch-cache/bedrock.
 * Only a list of file names is bundled with the mod.
 *
 * Modded mobs made with GeckoLib ship their models as files (assets/&lt;mod&gt;/geo/*.geo.json), so those are read
 * straight from the mod jars. Mobs without a model file stay simple shapes.
 */
final class EntityModels {
    private static final String RAW = "https://raw.githubusercontent.com/Mojang/bedrock-samples/";
    private static JsonObject index;
    private static Path dir;
    private static HttpClient http;
    private static final Map<String, String> MODELS = new ConcurrentHashMap<>();
    private static final Map<String, Long> FAILED = new ConcurrentHashMap<>();
    private static final Map<String, JsonObject> GEO_FILES = new ConcurrentHashMap<>();

    private EntityModels() {}

    static void init(Path configDir) {
        dir = configDir.resolve("everwyn-watch-cache").resolve("bedrock");
        try (InputStream in = EntityModels.class.getResourceAsStream("/assets/everwyn-watch/bedrock-index.json")) {
            if (in != null) index = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Everwyn Watch: couldn't read the mob model list", e);
        }
    }

    private static HttpClient http() {
        if (http == null) http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).build();
        return http;
    }

    /** The model of an entity type as JSON for the app, or null if there is none. Runs on a web thread (may download). */
    static String model(String id, boolean baby) {
        if (id == null || !id.matches("[a-z0-9_.\\-]+:[a-z0-9_./\\-]+")) return null;
        String key = id + (baby ? "|baby" : "");
        String cached = MODELS.get(key);
        if (cached != null) return cached.isEmpty() ? null : cached;
        Long failedAt = FAILED.get(key);
        if (failedAt != null && System.currentTimeMillis() - failedAt < 10 * 60_000L) return null;
        String out;
        try {
            JsonObject m = id.startsWith("minecraft:") ? vanilla(id, baby) : modded(id);
            out = m == null ? "" : m.toString();
        } catch (Exception e) {
            EverwynWatch.LOG.debug("No model for {}: {}", id, e.toString());
            FAILED.put(key, System.currentTimeMillis());
            return null;
        }
        MODELS.put(key, out);
        return out.isEmpty() ? null : out;
    }

    /* ---------------- vanilla (Bedrock sample files) ---------------- */

    private static JsonObject vanilla(String id, boolean baby) throws Exception {
        if (index == null) return null;
        JsonObject alias = index.getAsJsonObject("alias");
        if (alias.has(id)) id = alias.get(id).getAsString();
        JsonObject e = index.getAsJsonObject("entities").getAsJsonObject(id);
        if (e == null) return null;
        String src = e.get("s").getAsString();
        String geo = baby && e.has("gb") ? e.get("gb").getAsString() : e.get("g").getAsString();
        String tex = baby && e.has("tb") ? e.get("tb").getAsString() : e.get("t").getAsString();
        JsonObject g = bedrockGeometry(src, geo, 0);
        if (g == null) return null;
        g.addProperty("tex", "/api/entitytex?p=" + src + "/" + tex);
        g.addProperty("from", "bedrock");
        g.addProperty("babyModel", baby && e.has("gb"));
        return g;
    }

    /** Resolves a Bedrock geometry id (with inheritance) to {tw, th, bones}. */
    private static JsonObject bedrockGeometry(String src, String geoId, int depth) throws Exception {
        if (depth > 6) return null;
        JsonObject geos = index.getAsJsonObject("geos");
        String file = null, from = src;
        if (geos.getAsJsonObject(src).has(geoId)) file = geos.getAsJsonObject(src).get(geoId).getAsString();
        else for (String other : geos.keySet()) {
            if (geos.getAsJsonObject(other).has(geoId)) { file = geos.getAsJsonObject(other).get(geoId).getAsString(); from = other; break; }
        }
        if (file == null) return null;
        JsonObject doc = GEO_FILES.get(from + "/" + file);
        if (doc == null) {
            byte[] data = fetch(from, "resource_pack/models/entity/" + file);
            doc = parseLenient(new String(data, StandardCharsets.UTF_8));
            GEO_FILES.put(from + "/" + file, doc);
        }
        // new format
        if (doc.has("minecraft:geometry")) {
            for (JsonElement el : doc.getAsJsonArray("minecraft:geometry")) {
                JsonObject g = el.getAsJsonObject();
                JsonObject d = g.getAsJsonObject("description");
                if (d != null && geoId.equals(str(d, "identifier"))) return normalize(g, d);
            }
        }
        // old format: "geometry.name" or "geometry.name:geometry.parent"
        for (Map.Entry<String, JsonElement> en : doc.entrySet()) {
            String k = en.getKey();
            int colon = k.indexOf(':');
            String name = colon < 0 ? k : k.substring(0, colon);
            if (!name.equals(geoId) || !en.getValue().isJsonObject()) continue;
            JsonObject g = en.getValue().getAsJsonObject();
            JsonObject mine = normalize(g, g);
            if (colon < 0) return mine;
            JsonObject parent = bedrockGeometry(from, k.substring(colon + 1), depth + 1);
            if (parent == null) return mine;
            // child bones replace the parent's bones with the same name
            Map<String, JsonObject> bones = new LinkedHashMap<>();
            for (JsonElement b : parent.getAsJsonArray("bones")) bones.put(str(b.getAsJsonObject(), "name"), b.getAsJsonObject());
            for (JsonElement b : mine.getAsJsonArray("bones")) bones.put(str(b.getAsJsonObject(), "name"), b.getAsJsonObject());
            JsonArray arr = new JsonArray();
            bones.values().forEach(arr::add);
            mine.add("bones", arr);
            if (!g.has("texturewidth") && !g.has("texture_width")) mine.addProperty("tw", parent.get("tw").getAsInt());
            if (!g.has("textureheight") && !g.has("texture_height")) mine.addProperty("th", parent.get("th").getAsInt());
            return mine;
        }
        return null;
    }

    private static JsonObject normalize(JsonObject g, JsonObject desc) {
        JsonObject out = new JsonObject();
        out.addProperty("tw", num(desc, "texture_width", num(g, "texturewidth", 64)));
        out.addProperty("th", num(desc, "texture_height", num(g, "textureheight", 64)));
        JsonArray bones = new JsonArray();
        if (g.has("bones") && g.get("bones").isJsonArray()) {
            for (JsonElement b : g.getAsJsonArray("bones")) if (b.isJsonObject() && b.getAsJsonObject().has("name")) bones.add(b.getAsJsonObject().deepCopy());
        }
        out.add("bones", bones);
        return out;
    }

    /** Downloads a file from Mojang's Bedrock samples (pinned version) once and keeps it on disk. */
    private static synchronized byte[] fetch(String src, String rel) throws Exception {
        String sha = index.getAsJsonObject("sources").get(src).getAsString();
        if (!rel.matches("[A-Za-z0-9_./\\-]+") || rel.contains("..")) throw new IllegalArgumentException("bad path");
        Path file = dir.resolve(sha.substring(0, 10)).resolve(rel);
        if (Files.isRegularFile(file)) return Files.readAllBytes(file);
        HttpResponse<byte[]> res = http().send(HttpRequest.newBuilder(URI.create(RAW + sha + "/" + rel)).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode() + " for " + rel);
        Files.createDirectories(file.getParent());
        Files.write(file, res.body());
        return res.body();
    }

    /** A mob texture as PNG. p = "&lt;source&gt;/textures/entity/....png|tga" from a model this class handed out. */
    static byte[] texture(String p) {
        if (index == null || p == null || p.length() > 200 || p.contains("..") || !p.matches("[a-z]/textures/[a-z0-9_./\\-]+\\.(png|tga)")) return null;
        String src = p.substring(0, 1), rel = "resource_pack/" + p.substring(2);
        if (!index.getAsJsonObject("sources").has(src)) return null;
        try {
            byte[] data = fetch(src, rel);
            if (rel.endsWith(".png")) return data;
            Path png = dir.resolve(index.getAsJsonObject("sources").get(src).getAsString().substring(0, 10)).resolve(rel.replaceAll("\\.tga$", ".png"));
            if (Files.isRegularFile(png)) return Files.readAllBytes(png);
            BufferedImage img = readTga(data);
            if (img == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            Files.write(png, out.toByteArray());
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** Minimal TGA reader (uncompressed or RLE true-color, 24/32 bit), enough for Mojang's mob textures. */
    static BufferedImage readTga(byte[] b) {
        if (b.length < 18) return null;
        int idLen = b[0] & 255, type = b[2] & 255;
        int w = (b[12] & 255) | (b[13] & 255) << 8, h = (b[14] & 255) | (b[15] & 255) << 8;
        int bpp = b[16] & 255, desc = b[17] & 255;
        if ((type != 2 && type != 10) || (bpp != 24 && bpp != 32) || w <= 0 || h <= 0 || w > 4096 || h > 4096) return null;
        int bytes = bpp / 8, pos = 18 + idLen + ((b[1] & 255) == 1 ? ((b[5] & 255) | (b[6] & 255) << 8) * ((b[7] & 255) / 8) : 0);
        int[] px = new int[w * h];
        int i = 0;
        while (i < px.length && pos < b.length) {
            int count = 1;
            boolean rle = false;
            if (type == 10) {
                int hdr = b[pos++] & 255;
                count = (hdr & 127) + 1;
                rle = (hdr & 128) != 0;
            }
            for (int k = 0; k < count && i < px.length; k++) {
                if (pos + bytes > b.length) break;
                int bl = b[pos] & 255, gr = b[pos + 1] & 255, rd = b[pos + 2] & 255, al = bytes == 4 ? b[pos + 3] & 255 : 255;
                px[i++] = al << 24 | rd << 16 | gr << 8 | bl;
                if (!rle || k == count - 1) pos += bytes;
            }
        }
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        boolean topDown = (desc & 0x20) != 0;
        for (int y = 0; y < h; y++) {
            int row = topDown ? y : h - 1 - y;
            img.setRGB(0, row, w, 1, px, y * w, w);
        }
        return img;
    }

    /* ---------------- modded (GeckoLib files in mod jars) ---------------- */

    private static JsonObject modded(String id) throws Exception {
        String ns = id.substring(0, id.indexOf(':')), path = id.substring(id.indexOf(':') + 1);
        String leaf = path.substring(path.lastIndexOf('/') + 1);
        List<Path> roots = IconRenderer.roots(ns);
        if (roots.isEmpty()) return null;
        Path best = null;
        int bestScore = 0;
        List<Path> geoDirs = new ArrayList<>();
        for (Path r : roots) for (String d : new String[] {"geo", "models/entity", "models/geo", "geckolib"}) {
            Path p = r.resolve(d);
            if (Files.isDirectory(p)) geoDirs.add(p);
        }
        for (Path d : geoDirs) {
            try (Stream<Path> s = Files.walk(d, 5)) {
                for (Path f : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".json"))::iterator) {
                    String n = f.getFileName().toString().replace("/", "").replaceAll("(\\.geo)?\\.json$", "").toLowerCase(Locale.ROOT);
                    int score = n.equals(leaf) ? 100 : n.equals(leaf + "_model") || n.equals("entity_" + leaf) || n.equals(leaf + "_entity") ? 90
                            : n.startsWith(leaf + "_") || n.startsWith(leaf + ".") ? 60 : n.endsWith("_" + leaf) ? 50 : 0;
                    if (score > bestScore) { bestScore = score; best = f; }
                }
            }
        }
        if (best == null) return null;
        JsonObject doc = parseLenient(Files.readString(best, StandardCharsets.UTF_8));
        JsonObject g = null, d = null;
        if (doc.has("minecraft:geometry")) {
            for (JsonElement el : doc.getAsJsonArray("minecraft:geometry")) {
                JsonObject cand = el.getAsJsonObject();
                if (g == null) { g = cand; d = cand.getAsJsonObject("description"); }
            }
        } else {
            for (Map.Entry<String, JsonElement> en : doc.entrySet()) {
                if (en.getKey().startsWith("geometry.") && en.getValue().isJsonObject()) { g = en.getValue().getAsJsonObject(); d = g; break; }
            }
        }
        if (g == null) return null;
        JsonObject out = normalize(g, d == null ? g : d);
        String geoName = best.getFileName().toString().replace("/", "").replaceAll("(\\.geo)?\\.json$", "").toLowerCase(Locale.ROOT);
        String tex = modTexture(roots, ns, leaf, geoName);
        if (tex == null) return null;
        out.addProperty("tex", "/api/asset?p=" + tex);
        out.addProperty("from", "mod");
        return out;
    }

    /** Finds the texture for a modded mob: textures/entity/**&#47;&lt;name&gt;.png (best match first). */
    private static String modTexture(List<Path> roots, String ns, String leaf, String geoName) throws Exception {
        Path best = null;
        int bestScore = 0;
        for (Path r : roots) {
            Path texRoot = r.resolve("textures");
            if (!Files.isDirectory(texRoot)) continue;
            try (Stream<Path> s = Files.walk(texRoot, 6)) {
                for (Path f : (Iterable<Path>) s.filter(f -> f.toString().endsWith(".png"))::iterator) {
                    String rel = texRoot.relativize(f).toString().replace('\\', '/');
                    String n = f.getFileName().toString().replace("/", "").replaceAll("\\.png$", "").toLowerCase(Locale.ROOT);
                    if (n.contains("_glow") || n.contains("_emissive") || n.endsWith("_e") || n.contains("_overlay") || n.contains("_saddle")) continue;
                    boolean entityDir = rel.startsWith("entity/") || rel.startsWith("entities/") || rel.startsWith("mob/") || rel.startsWith("mobs/");
                    int score = n.equals(leaf) ? 100 : n.equals(geoName) ? 95 : rel.contains("/" + leaf + "/") && (n.startsWith(leaf) || n.equals("default") || n.equals("base")) ? 85
                            : n.startsWith(leaf + "_") ? 60 : rel.contains("/" + leaf + "/") ? 55 : 0;
                    if (score > 0 && entityDir) score += 5;
                    if (score > bestScore) { bestScore = score; best = f; }
                }
            }
            if (best != null) {
                return ns + "/textures/" + texRoot.relativize(best).toString().replace('\\', '/');
            }
        }
        return null;
    }

    /* ---------------- helpers ---------------- */

    /** Mojang's and mod authors' files sometimes have // comments; read them leniently. */
    private static JsonObject parseLenient(String s) {
        if (s.startsWith("﻿")) s = s.substring(1);
        JsonReader r = new JsonReader(new StringReader(s));
        r.setLenient(true);
        return JsonParser.parseReader(r).getAsJsonObject();
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    private static int num(JsonObject o, String k, int def) {
        try {
            return o != null && o.has(k) ? o.get(k).getAsInt() : def;
        } catch (Exception e) {
            return def;
        }
    }

    /** Every entity type on the server, for the model browser. */
    static JsonObject mobList() {
        JsonArray arr = new JsonArray();
        JsonObject alias = index == null ? new JsonObject() : index.getAsJsonObject("alias");
        JsonObject ents = index == null ? new JsonObject() : index.getAsJsonObject("entities");
        for (net.minecraft.entity.EntityType<?> type : net.minecraft.registry.Registries.ENTITY_TYPE) {
            String id = net.minecraft.registry.Registries.ENTITY_TYPE.getId(type).toString();
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("group", type.getSpawnGroup().getName());
            String bid = alias.has(id) ? alias.get(id).getAsString() : id;
            o.addProperty("known", id.startsWith("minecraft:") ? ents.has(bid) : !IconRenderer.roots(id.substring(0, id.indexOf(':'))).isEmpty());
            arr.add(o);
        }
        JsonObject out = new JsonObject();
        out.add("mobs", arr);
        return out;
    }

    /** Status for the app: how many mob models are cached. */
    static JsonObject status() {
        JsonObject o = new JsonObject();
        o.addProperty("vanillaMobs", index == null ? 0 : index.getAsJsonObject("entities").size());
        o.addProperty("loaded", MODELS.values().stream().filter(v -> !v.isEmpty()).count());
        return o;
    }
}
