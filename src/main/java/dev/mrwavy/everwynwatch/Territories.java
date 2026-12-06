package dev.mrwavy.everwynwatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Kingdom territories drawn on the map by the owner: a border (list of x/z corners), a color, a name and a flag
 * picture. Everyone with the app sees them on the map. Saved to config/everwyn-watch-territories.json.
 */
final class Territories {
    private static final Gson GSON = new GsonBuilder().create();
    private static final int MAX = 100, MAX_POINTS = 400, MAX_FLAG_BYTES = 80_000;

    private final Path file;
    private final Map<String, JsonObject> all = new LinkedHashMap<>();

    Territories(Path file) {
        this.file = file;
        load();
    }

    /** Adds a territory, or changes one when req has an id. Only the fields sent are changed. */
    synchronized String save(JsonObject req, String by) {
        String id = req.has("id") && !req.get("id").getAsString().isEmpty() ? req.get("id").getAsString() : null;
        JsonObject t = id == null ? new JsonObject() : all.get(id);
        if (t == null) throw new IllegalArgumentException("That territory no longer exists");
        boolean isNew = id == null;
        if (isNew && all.size() >= MAX) throw new IllegalArgumentException("Too many territories (max " + MAX + ")");

        if (req.has("name") || isNew) {
            String name = req.has("name") ? req.get("name").getAsString().replaceAll("[\\p{Cntrl}<>]", "").trim() : "";
            if (name.isEmpty() || name.length() > 40) throw new IllegalArgumentException("Give the territory a name (up to 40 letters)");
            t.addProperty("name", name);
        }
        if (req.has("color") || isNew) {
            String color = req.has("color") ? req.get("color").getAsString().trim() : "#e3b866";
            if (!color.matches("#[0-9a-fA-F]{6}")) throw new IllegalArgumentException("Pick a color");
            t.addProperty("color", color.toLowerCase());
        }
        if (req.has("points") || isNew) {
            if (!req.has("points") || !req.get("points").isJsonArray()) throw new IllegalArgumentException("Draw the border first");
            JsonArray pts = new JsonArray();
            for (JsonElement el : req.getAsJsonArray("points")) {
                JsonArray p = el.getAsJsonArray();
                int x = (int) Math.floor(p.get(0).getAsDouble()), z = (int) Math.floor(p.get(1).getAsDouble());
                if (Math.abs(x) > 30_000_000 || Math.abs(z) > 30_000_000) throw new IllegalArgumentException("Corner out of range");
                JsonArray q = new JsonArray();
                q.add(x);
                q.add(z);
                pts.add(q);
            }
            if (pts.size() < 3) throw new IllegalArgumentException("A territory needs at least 3 corners");
            if (pts.size() > MAX_POINTS) throw new IllegalArgumentException("Too many corners (max " + MAX_POINTS + ")");
            t.add("points", pts);
            String dim = req.has("dim") ? req.get("dim").getAsString() : "minecraft:overworld";
            if (!dim.matches("[a-z0-9_.\\-]+:[a-z0-9_./\\-]+")) throw new IllegalArgumentException("Unknown world");
            t.addProperty("dim", dim);
        }
        if (req.has("flag")) {
            String flag = req.get("flag").isJsonNull() ? "" : req.get("flag").getAsString();
            if (flag.isEmpty()) {
                t.remove("flag");
            } else {
                if (!flag.startsWith("data:image/png;base64,") && !flag.startsWith("data:image/jpeg;base64,")) throw new IllegalArgumentException("The flag must be a picture");
                byte[] raw = Base64.getDecoder().decode(flag.substring(flag.indexOf(',') + 1));
                if (raw.length > MAX_FLAG_BYTES) throw new IllegalArgumentException("That flag picture is too big");
                t.addProperty("flag", flag);
            }
            t.addProperty("flagVer", System.currentTimeMillis());
        }
        if (req.has("guild")) {
            String g = req.get("guild").isJsonNull() ? "" : req.get("guild").getAsString().trim();
            if (g.isEmpty()) t.remove("guild");
            else if (g.matches("[0-9a-fA-F-]{36}")) t.addProperty("guild", g.toLowerCase());
            else throw new IllegalArgumentException("Unknown guild");
        }
        if (req.has("note")) {
            String note = req.get("note").getAsString().replaceAll("[\\p{Cntrl}&&[^\n]]", "").trim();
            if (note.length() > 500) note = note.substring(0, 500);
            t.addProperty("note", note);
        }
        if (isNew) {
            id = UUID.randomUUID().toString().substring(0, 8);
            t.addProperty("id", id);
            t.addProperty("by", by);
            t.addProperty("created", System.currentTimeMillis());
            all.put(id, t);
        }
        t.addProperty("updated", System.currentTimeMillis());
        save();
        return (isNew ? "Added the territory " : "Saved the territory ") + t.get("name").getAsString();
    }

    synchronized String delete(String id) {
        JsonObject t = all.remove(id);
        if (t == null) throw new IllegalArgumentException("That territory no longer exists");
        save();
        return "Deleted the territory " + t.get("name").getAsString();
    }

    /** For the map: everything except the flag pictures (those load separately from /api/flag). */
    synchronized JsonArray json() {
        JsonArray arr = new JsonArray();
        for (JsonObject t : all.values()) {
            JsonObject o = t.deepCopy();
            boolean hasFlag = o.has("flag");
            o.remove("flag");
            o.addProperty("hasFlag", hasFlag);
            arr.add(o);
        }
        return arr;
    }

    /** The flag picture of a territory, or null. */
    synchronized byte[] flag(String id) {
        JsonObject t = all.get(id);
        if (t == null || !t.has("flag")) return null;
        String f = t.get("flag").getAsString();
        return Base64.getDecoder().decode(f.substring(f.indexOf(',') + 1));
    }

    synchronized String flagType(String id) {
        JsonObject t = all.get(id);
        return t != null && t.has("flag") && t.get("flag").getAsString().startsWith("data:image/jpeg") ? "image/jpeg" : "image/png";
    }

    private void load() {
        if (!Files.exists(file)) return;
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (JsonElement el : JsonParser.parseReader(r).getAsJsonArray()) {
                JsonObject t = el.getAsJsonObject();
                if (t.has("id")) all.put(t.get("id").getAsString(), t);
            }
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not read {}", file, e);
        }
    }

    private void save() {
        JsonArray arr = new JsonArray();
        all.values().forEach(arr::add);
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(arr, w);
            }
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            EverwynWatch.LOG.warn("Could not save {}", file, e);
        }
    }
}
