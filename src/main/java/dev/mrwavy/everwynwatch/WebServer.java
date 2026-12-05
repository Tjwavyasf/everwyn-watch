package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Tiny built-in web server (no extra libraries) that serves the app and its API. */
public final class WebServer {
    private static final String WEB_ROOT = "/assets/everwyn-watch/web/";
    private static final Map<String, String> STATIC = Map.of(
            "/", "index.html",
            "/index.html", "index.html",
            "/manifest.webmanifest", "manifest.webmanifest",
            "/icon-192.png", "icon-192.png",
            "/icon-512.png", "icon-512.png",
            "/apple-touch-icon.png", "apple-touch-icon.png",
            "/logo.png", "logo.png",
            "/hero.webp", "hero.webp");

    private final Services s;
    private final Map<String, int[]> failures = new ConcurrentHashMap<>(); // ip -> {count, windowStartSeconds}
    private HttpServer http;
    private ExecutorService pool;

    WebServer(Services s) {
        this.s = s;
    }

    public void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress(s.cfg.bindAddress, s.cfg.port), 0);
        AtomicInteger n = new AtomicInteger();
        pool = Executors.newFixedThreadPool(6, r -> {
            Thread t = new Thread(r, "EverwynWatch-Web-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        http.setExecutor(pool);
        http.createContext("/", this::handle);
        http.start();
    }

    public void stop() {
        if (http != null) http.stop(0);
        if (pool != null) pool.shutdownNow();
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            boolean get = "GET".equals(ex.getRequestMethod());
            if (path.equals("/icon") && get) {
                sendImage(ex, IconRenderer.icon(query(ex).getOrDefault("id", "")), 604800);
            } else if (path.equals("/crash") && "POST".equals(ex.getRequestMethod())) {
                receiveCrash(ex);
            } else if (path.equals("/crash-reporter.jar") && get) {
                try (InputStream in = WebServer.class.getResourceAsStream("/assets/everwyn-watch/crash-reporter.jar")) {
                    if (in == null) {
                        send(ex, 404, "text/plain", "The crash reporter isn't included in this build.");
                    } else {
                        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"everwyn-crash-reporter.jar\"");
                        send(ex, 200, "application/java-archive", in.readAllBytes());
                    }
                }
            } else if (path.equals("/skin") && get) {
                String u = query(ex).getOrDefault("u", "");
                sendImage(ex, u.matches("[0-9a-fA-F-]{32,36}") ? Faces.skin(u) : null, 3600);
            } else if (path.equals("/face") && get) {
                String u = query(ex).getOrDefault("u", "");
                sendImage(ex, u.matches("[0-9a-fA-F-]{32,36}") ? Faces.face(u) : null, 3600);
            } else if ((path.equals("/board") || path.equals("/board.json")) && get) {
                if (!s.cfg.publicLeaderboard) {
                    send(ex, 404, "text/plain", "The leaderboard isn't public.");
                } else if (path.equals("/board")) {
                    serveStatic(ex, "board.html");
                } else {
                    String json = onServer(s.boards::json, 20);
                    JsonObject o = JsonParser.parseString(json).getAsJsonObject();
                    o.addProperty("serverName", s.cfg.serverName);
                    sendJson(ex, 200, o.toString());
                }
            } else if (path.startsWith("/api/")) {
                api(ex, path);
            } else if (STATIC.containsKey(path) && get) {
                serveStatic(ex, STATIC.get(path));
            } else {
                send(ex, 404, "text/plain", "Not found");
            }
        } catch (BadRequest | IllegalArgumentException e) {
            try {
                sendJson(ex, 400, error(e.getMessage()));
            } catch (Exception ignored) {
                // connection already gone
            }
        } catch (Exception e) {
            EverwynWatch.LOG.debug("Dashboard request failed", e);
            try {
                sendJson(ex, 500, error("Server error"));
            } catch (Exception ignored) {
                // connection already gone
            }
        } finally {
            ex.close();
        }
    }

    private void api(HttpExchange ex, String path) throws Exception {
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        if (isLockedOut(ip)) {
            sendJson(ex, 429, error("Too many wrong tokens. Try again in a few minutes."));
            return;
        }
        Accounts.Account me = s.accounts.auth(ex.getRequestHeaders().getFirst("X-Watch-Token"));
        if (me == null) {
            recordFailure(ip);
            sendJson(ex, 401, error("Wrong token"));
            return;
        }
        failures.remove(ip);
        // One person per login: every login except the owner's works on one device only
        String deviceProblem = s.accounts.checkDevice(me, ex.getRequestHeaders().getFirst("X-Watch-Device"), ip);
        if (deviceProblem != null) {
            JsonObject o = new JsonObject();
            o.addProperty("error", deviceProblem);
            o.addProperty("deviceLocked", true);
            sendJson(ex, 403, o.toString());
            return;
        }
        boolean staff = me.role() != Accounts.Role.VIEWER;
        boolean admin = me.role() == Accounts.Role.OWNER || me.role() == Accounts.Role.ADMIN;

        Map<String, String> q = query(ex);
        switch (path) {
            case "/api/ping" -> {
                JsonObject o = new JsonObject();
                o.addProperty("ok", true);
                o.addProperty("serverName", s.cfg.serverName);
                sendJson(ex, 200, o.toString());
            }
            case "/api/state" -> {
                String state = s.snapshotter.json();
                sendJson(ex, 200, "{\"me\":" + s.accounts.describe(me) + "," + state.substring(1));
            }
            case "/api/deaths" -> sendJson(ex, 200, onServer(() -> s.vault.summaries().toString(), 5));
            case "/api/death" -> {
                String id = q.getOrDefault("id", "");
                sendJson(ex, 200, onServer(() -> s.vault.detail(id).toString(), 5));
            }
            case "/api/catalog" -> sendJson(ex, 200, onServer(Catalog::json, 20));
            case "/api/tile" -> {
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                TileRenderer.Result r = s.tiles.get(dim, (int) parseLong(q.get("x"), 0), (int) parseLong(q.get("z"), 0));
                if (r.png() != null) {
                    send(ex, 200, "image/png", r.png());
                } else if (r.busy()) {
                    sendJson(ex, 503, error("busy"));
                } else {
                    ex.getResponseHeaders().set("Cache-Control", "no-store");
                    ex.sendResponseHeaders(204, -1);
                }
            }
            case "/api/heights" -> {
                // Block heights for one map tile, for the 3D view (gzipped little-endian int16, 128x128).
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                TileRenderer.Result r = s.tiles.get(dim, (int) parseLong(q.get("x"), 0), (int) parseLong(q.get("z"), 0));
                if (r.png() == null && !r.busy()) {
                    ex.getResponseHeaders().set("Cache-Control", "no-store");
                    ex.sendResponseHeaders(204, -1);
                } else if (r.heights() == null) {
                    sendJson(ex, 503, error("busy"));
                } else {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    try (java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bos)) {
                        gz.write(TileRenderer.heightBytes(r.heights()));
                    }
                    ex.getResponseHeaders().set("Content-Encoding", "gzip");
                    send(ex, 200, "application/octet-stream", bos.toByteArray());
                }
            }
            case "/api/chunk" -> {
                // Every block of one chunk for the "real blocks" 3D view (gzipped JSON, see ChunkExport)
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                try {
                    byte[] gz = ChunkExport.get(s.server, dim, (int) parseLong(q.get("x"), 0), (int) parseLong(q.get("z"), 0));
                    if (gz == null) {
                        ex.getResponseHeaders().set("Cache-Control", "no-store");
                        ex.sendResponseHeaders(204, -1);
                    } else {
                        ex.getResponseHeaders().set("Content-Encoding", "gzip");
                        send(ex, 200, "application/json; charset=utf-8", gz);
                    }
                } catch (ChunkExport.Busy b) {
                    sendJson(ex, 503, error("busy"));
                }
            }
            case "/api/armorladder" -> {
                if (!admin) { sendJson(ex, 403, error("Only admins can change armor levels")); return; }
                int lo = (int) parseLong(q.get("lo"), 1), hi = (int) parseLong(q.get("hi"), ArmorLadder.defenseMax());
                String spacing = q.getOrDefault("spacing", "even");
                if ("POST".equals(ex.getRequestMethod())) {
                    if (me.role() != Accounts.Role.OWNER && me.role() != Accounts.Role.ADMIN) { sendJson(ex, 403, error("Admins only")); return; }
                    String msg = onServer(() -> ArmorLadder.apply(lo, hi, spacing), 20);
                    s.accounts.record(me, "armor_ladder", msg);
                    JsonObject o = new JsonObject();
                    o.addProperty("ok", true);
                    o.addProperty("message", msg);
                    sendJson(ex, 200, o.toString());
                } else {
                    sendJson(ex, 200, onServer(() -> ArmorLadder.preview(lo, hi, spacing).toString(), 10));
                }
            }
            case "/api/achievements" -> {
                String name = q.getOrDefault("player", "");
                sendJson(ex, 200, onServer(() -> Achievements.get(s.server, name).toString(), 10));
            }
            case "/api/container" -> {
                if (!staff) { sendJson(ex, 403, error("Viewers can't open containers")); return; }
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                int x = (int) parseLong(q.get("x"), 0), y = (int) parseLong(q.get("y"), 0), z = (int) parseLong(q.get("z"), 0);
                sendJson(ex, 200, onServer(() -> {
                    for (net.minecraft.server.world.ServerWorld w : s.server.getWorlds()) {
                        if (w.getRegistryKey().getValue().toString().equals(dim)) return InventoryEditor.container(w, x, y, z).toString();
                    }
                    throw new IllegalArgumentException("Unknown world");
                }, 5));
            }
            case "/api/spawnables" -> {
                if (!admin) { sendJson(ex, 403, error("Only admins can spawn mobs")); return; }
                sendJson(ex, 200, onServer(() -> Spawner.catalog(s.server), 20));
            }
            case "/api/schematic" -> {
                // upload a .nbt structure (POST, body = the file) or ask what's ready (GET)
                if (!admin) { sendJson(ex, 403, error("Only admins can place schematics")); return; }
                if ("POST".equals(ex.getRequestMethod())) {
                    if (!s.cfg.allowAdminActions) { sendJson(ex, 403, error("Admin actions are turned off in the config")); return; }
                    JsonObject info = s.schematics.upload(ex.getRequestBody(), ex.getRequestHeaders().getFirst("X-File-Name"));
                    s.accounts.record(me, "schematic_upload", "Uploaded " + info.get("name").getAsString());
                    sendJson(ex, 200, info.toString());
                } else {
                    sendJson(ex, 200, s.schematics.status().toString());
                }
            }
            case "/api/crashes" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see crash reports")); return; }
                JsonObject o = new JsonObject();
                o.add("reports", s.crashes.list());
                if (admin) o.addProperty("key", s.cfg.crashKey);
                o.addProperty("reporter", WebServer.class.getResource("/assets/everwyn-watch/crash-reporter.jar") != null);
                sendJson(ex, 200, o.toString());
            }
            case "/api/crash" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see crash reports")); return; }
                send(ex, 200, "text/plain; charset=utf-8", s.crashes.text(q.getOrDefault("id", "")));
            }
            case "/api/asset" -> {
                // Block models, blockstates and textures (vanilla + mods) for the 3D view
                String p = q.getOrDefault("p", "");
                byte[] data = IconRenderer.asset(p);
                if (data == null) {
                    ex.getResponseHeaders().set("Cache-Control", "public, max-age=600");
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.getResponseHeaders().set("Content-Type", p.endsWith(".png") ? "image/png" : "application/json; charset=utf-8");
                    ex.getResponseHeaders().set("Cache-Control", "private, max-age=86400");
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(data);
                    }
                }
            }
            case "/api/entitymodel" -> {
                // 3D model of a mob type (vanilla from Mojang's Bedrock samples, modded from GeckoLib files)
                String m = EntityModels.model(q.getOrDefault("id", ""), "1".equals(q.get("baby")));
                if (m == null) {
                    ex.getResponseHeaders().set("Cache-Control", "private, max-age=300");
                    sendJson(ex, 404, "{\"error\":\"No model\"}");
                } else {
                    ex.getResponseHeaders().set("Cache-Control", "private, max-age=86400");
                    sendJson(ex, 200, m);
                }
            }
            case "/api/mobmodels" -> sendJson(ex, 200, EntityModels.mobList().toString());
            case "/api/textures" -> {
                // the texture browser: every texture from Minecraft and every mod, filtered and a page at a time
                String find = q.getOrDefault("q", "").toLowerCase(java.util.Locale.ROOT).trim(), cat = q.getOrDefault("cat", "");
                int offset = (int) Math.max(0, parseLong(q.get("offset"), 0));
                java.util.List<String> all = IconRenderer.allTextures();
                JsonObject cats = new JsonObject();
                JsonArray items = new JsonArray();
                int total = 0;
                for (String p : all) {
                    String c = textureCat(p);
                    cats.addProperty(c, (cats.has(c) ? cats.get(c).getAsInt() : 0) + 1);
                    if (!cat.isEmpty() && !cat.equals(c)) continue;
                    if (!find.isEmpty() && !p.contains(find)) continue;
                    if (total >= offset && items.size() < 240) items.add(p);
                    total++;
                }
                JsonObject o = new JsonObject();
                o.addProperty("total", total);
                o.addProperty("all", all.size());
                o.addProperty("offset", offset);
                o.add("items", items);
                o.add("cats", cats);
                o.addProperty("vanilla", !"failed".equals(IconRenderer.status()));
                sendJson(ex, 200, o.toString());
            }
            case "/api/entitytex" -> {
                byte[] data = EntityModels.texture(q.getOrDefault("p", ""));
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.getResponseHeaders().set("Content-Type", "image/png");
                    ex.getResponseHeaders().set("Cache-Control", "private, max-age=604800");
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(data);
                    }
                }
            }
            case "/api/flag" -> {
                String id = q.getOrDefault("id", "");
                byte[] data = s.territories.flag(id);
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.getResponseHeaders().set("Content-Type", s.territories.flagType(id));
                    ex.getResponseHeaders().set("Cache-Control", "private, max-age=604800");
                    ex.sendResponseHeaders(200, data.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(data);
                    }
                }
            }
            case "/api/live" -> {
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                double x = parseLong(q.get("x"), 0), z = parseLong(q.get("z"), 0);
                int r = (int) parseLong(q.get("r"), 64);
                sendJson(ex, 200, onServer(() -> Live.json(s.server, dim, x, z, r), 5));
            }
            case "/api/mobs" -> {
                String dim = q.getOrDefault("dim", "minecraft:overworld");
                int x0 = (int) parseLong(q.get("x0"), 0), z0 = (int) parseLong(q.get("z0"), 0);
                int x1 = (int) parseLong(q.get("x1"), 0), z1 = (int) parseLong(q.get("z1"), 0);
                sendJson(ex, 200, onServer(() -> Mobs.near(s.server, dim, x0, z0, x1, z1).toString(), 5));
            }
            case "/api/events" -> sendJson(ex, 200, s.events.since(parseLong(q.get("after"), 0)).toString());
            case "/api/trail" -> sendJson(ex, 200, s.trails.trail(q.getOrDefault("player", ""), (int) parseLong(q.get("hours"), 1)).toString());
            case "/api/perf" -> sendJson(ex, 200, s.perf.history((int) parseLong(q.get("hours"), 1)).toString());
            case "/api/mob-guard" -> {
                if (!admin) { sendJson(ex, 403, error("Only admins can view mob protection")); return; }
                sendJson(ex, 200, onServer(() -> s.mobGuard.status().toString(), 5));
            }
            case "/api/lag" -> sendJson(ex, 200, onServer(() -> PerfMonitor.lagReport(s.server).toString(), 10));
            case "/api/leaderboard" -> sendJson(ex, 200, onServer(s.boards::json, 20));
            case "/api/whitelist" -> {
                if (!staff) { sendJson(ex, 403, error("Viewers can't view the whitelist")); return; }
                // name + when they were last on (online now, else when their player file was last saved)
                sendJson(ex, 200, onServer(() -> {
                    JsonArray arr = new JsonArray();
                    java.nio.file.Path dataDir = s.server.getSavePath(net.minecraft.util.WorldSavePath.PLAYERDATA);
                    for (String name : s.server.getPlayerManager().getWhitelistedNames()) {
                        JsonObject o = new JsonObject();
                        o.addProperty("name", name);
                        if (s.server.getPlayerManager().getPlayer(name) != null) {
                            o.addProperty("online", true);
                            o.addProperty("lastSeen", System.currentTimeMillis());
                        } else if (s.server.getUserCache() != null) {
                            s.server.getUserCache().findByName(name).ifPresent(gp -> {
                                try {
                                    java.nio.file.Path f = dataDir.resolve(gp.getId() + ".dat");
                                    if (java.nio.file.Files.exists(f)) o.addProperty("lastSeen", java.nio.file.Files.getLastModifiedTime(f).toMillis());
                                } catch (Exception ignored) {
                                    // unknown
                                }
                            });
                        }
                        arr.add(o);
                    }
                    return arr.toString();
                }, 10));
            }
            case "/api/players" -> {
                JsonArray arr = new JsonArray();
                for (String[] p : onServer(s.boards::knownPlayers, 10)) {
                    JsonObject o = new JsonObject();
                    o.addProperty("uuid", p[0]);
                    o.addProperty("name", p[1]);
                    arr.add(o);
                }
                sendJson(ex, 200, arr.toString());
            }
            case "/api/inventory" -> {
                if (!staff) {
                    sendJson(ex, 403, error("Viewers can't open inventories"));
                    return;
                }
                String name = q.getOrDefault("player", "");
                sendJson(ex, 200, onServer(() -> Inventories.get(s.server, name).toString(), 10));
            }
            case "/api/achievementlog" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see this")); return; }
                sendJson(ex, 200, s.advancements == null ? "{\"entries\":[]}" : s.advancements.json("1".equals(q.get("flagged")), q.get("player"), 200).toString());
            }
            case "/api/stafflimits" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see this")); return; }
                JsonObject o = s.limits.json();
                if (me.role() == Accounts.Role.HELPER) {
                    o.addProperty("creativeLeft", s.limits.left(me.name(), StaffLimits.Kind.CREATIVE));
                    o.addProperty("teleportLeft", s.limits.left(me.name(), StaffLimits.Kind.TELEPORT));
                }
                sendJson(ex, 200, o.toString());
            }
            case "/api/story" -> {
                sendJson(ex, 200, s.story == null ? "{}" : s.story.json(admin).toString());
            }
            case "/api/lore" -> sendJson(ex, 200, s.lore == null ? "{\"chronicle\":[]}" : s.lore.json().toString());
            case "/api/alerts" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see alerts")); return; }
                sendJson(ex, 200, s.suspicious == null ? "{\"alerts\":[]}" : s.suspicious.json().toString());
            }
            case "/api/xray" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can run the X-ray check")); return; }
                sendJson(ex, 200, s.ledger.xray((int) parseLong(q.get("days"), 30)).toString());
            }
            case "/api/containers" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see chest history")); return; }
                sendJson(ex, 200, s.ledger.containers(q.getOrDefault("dim", "minecraft:overworld"), (int) parseLong(q.get("x"), 0),
                        (int) parseLong(q.get("z"), 0), (int) parseLong(q.get("radius"), 8)).toString());
            }
            case "/api/chest-takes" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see this")); return; }
                sendJson(ex, 200, s.chestLog == null ? "{\"entries\":[]}" : s.chestLog.json(q.get("player"), (int) Math.min(500, parseLong(q.get("limit"), 200))).toString());
            }
            case "/api/chest" -> {
                if (!staff) { sendJson(ex, 403, error("Only staff can see chest history")); return; }
                sendJson(ex, 200, s.ledger.chest(q.getOrDefault("dim", "minecraft:overworld"), (int) parseLong(q.get("x"), 0),
                        (int) parseLong(q.get("y"), 0), (int) parseLong(q.get("z"), 0), parseLong(q.get("before"), 0)).toString());
            }
            case "/api/ledger" -> {
                if (!staff) {
                    sendJson(ex, 403, error("Viewers can't use Ledger"));
                    return;
                }
                JsonObject o = s.ledger.lookup(q.getOrDefault("dim", "minecraft:overworld"), (int) parseLong(q.get("x"), 0),
                        (int) parseLong(q.get("z"), 0), (int) parseLong(q.get("radius"), 8), (int) parseLong(q.get("hours"), 24),
                        q.get("player"), (int) parseLong(q.get("limit"), 200), parseLong(q.get("before"), 0), q.get("action"));
                sendJson(ex, 200, o.toString());
            }
            case "/api/audio" -> {
                if (!admin) {
                    sendJson(ex, 403, error("Only admins can listen"));
                    return;
                }
                if (!VoiceBridge.svcLoaded) {
                    sendJson(ex, 409, error("novoice"));
                    return;
                }
                net.minecraft.server.network.ServerPlayerEntity p = s.server.getPlayerManager().getPlayer(q.getOrDefault("player", ""));
                if (p == null) {
                    sendJson(ex, 404, error("offline"));
                    return;
                }
                send(ex, 200, "application/octet-stream", VoiceBridge.read(p.getUuid(), parseLong(q.get("after"), 0)));
            }
            case "/api/mod-upload" -> {
                if (me.role() != Accounts.Role.OWNER) { sendJson(ex, 403, error("Only the owner can upload mods")); return; }
                if (!"POST".equals(ex.getRequestMethod())) { sendJson(ex, 405, error("Use POST")); return; }
                if (!s.cfg.allowAdminActions) { sendJson(ex, 403, error("Admin actions are disabled")); return; }
                String filename = ex.getRequestHeaders().getFirst("X-Mod-Filename");
                String result = SingleModUpload.install(ex.getRequestBody(), filename);
                s.accounts.record(me, "mod_upload", result);
                s.events.add("admin", me.name(), result);
                JsonObject o = new JsonObject();
                o.addProperty("ok", true);
                o.addProperty("message", result);
                sendJson(ex, 200, o.toString());
            }
            case "/api/restart" -> {
                if (me.role() != Accounts.Role.OWNER) { sendJson(ex, 403, error("Only the owner can restart")); return; }
                if ("POST".equals(ex.getRequestMethod())) {
                    if (!s.cfg.allowAdminActions) { sendJson(ex, 403, error("Admin actions are disabled")); return; }
                    onServer(() -> { s.restart.begin(); return true; }, 5);
                    s.accounts.record(me, "server_restart", "Requested restart in 10 seconds");
                } else if (!"GET".equals(ex.getRequestMethod())) { sendJson(ex, 405, error("Use GET or POST")); return; }
                sendJson(ex, 200, onServer(() -> s.restart.status().toString(), 5));
            }
            case "/api/pack" -> {
                if (me.role() != Accounts.Role.OWNER) {
                    sendJson(ex, 403, error("Only the owner can install modpacks"));
                    return;
                }
                if ("POST".equals(ex.getRequestMethod())) {
                    PackInstaller.start(ex.getRequestBody(), 300L * 1024 * 1024);
                    s.accounts.record(me, "pack_install", "Started installing a modpack");
                    s.events.add("admin", me.name(), "Started installing a modpack");
                }
                sendJson(ex, 200, PackInstaller.status().toString());
            }
            case "/api/accounts" -> {
                if (!admin) {
                    sendJson(ex, 403, error("Only admins can see this"));
                    return;
                }
                JsonObject o = new JsonObject();
                o.add("accounts", me.role() == Accounts.Role.OWNER ? s.accounts.list() : new JsonArray());
                o.add("audit", s.accounts.auditLog(200));
                sendJson(ex, 200, o.toString());
            }
            case "/api/action" -> {
                if (!"POST".equals(ex.getRequestMethod())) {
                    sendJson(ex, 405, error("Use POST"));
                    return;
                }
                if (!s.cfg.allowAdminActions) {
                    sendJson(ex, 403, error("Admin actions are turned off in the config"));
                    return;
                }
                byte[] body = ex.getRequestBody().readNBytes(400_000); // room for a territory flag picture
                JsonObject req = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                String action = req.has("action") ? req.get("action").getAsString() : "";
                if (!s.accounts.allowed(me, action)) {
                    sendJson(ex, 403, error("Your login (" + me.role().name().toLowerCase() + ") can't do that"));
                    return;
                }
                if (me.role() == Accounts.Role.HELPER && s.limits != null) {
                    String over = s.limits.checkApp(me.name(), req);
                    if (over != null) {
                        s.accounts.record(me, action, "tried to use it again but has none left today");
                        sendJson(ex, 403, error(over));
                        return;
                    }
                }
                // Territories are only a file, no game state: save them here so a flag picture never slows the server.
                String msg = switch (action) {
                    case "territory_save" -> s.territories.save(req, me.name());
                    case "territory_delete" -> s.territories.delete(req.has("id") ? req.get("id").getAsString() : "");
                    default -> onServer(() -> AdminActions.run(s, me.name(), req), 8);
                };
                s.accounts.record(me, action, msg.startsWith("TOKEN:") ? "Created login " + req.get("name").getAsString() : msg);
                s.server.execute(s.snapshotter::refresh); // show the change in the app right away
                JsonObject o = new JsonObject();
                o.addProperty("ok", true);
                if (msg.startsWith("TOKEN:")) {
                    o.addProperty("token", msg.substring(6));
                    o.addProperty("message", "Login created");
                } else {
                    o.addProperty("message", msg);
                }
                sendJson(ex, 200, o.toString());
            }
            default -> sendJson(ex, 404, error("Unknown endpoint"));
        }
    }

    /** Runs on the server thread and turns "bad input" errors into a 400 for the app. */
    private <T> T onServer(Callable<T> task, int seconds) throws Exception {
        try {
            return s.server.submit(() -> {
                try {
                    return task.call();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            }).get(seconds, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IllegalArgumentException iae) throw new BadRequest(iae.getMessage());
            throw e;
        }
    }

    private static final class BadRequest extends RuntimeException {
        BadRequest(String msg) {
            super(msg);
        }
    }

    private boolean isLockedOut(String ip) {
        int[] f = failures.get(ip);
        if (f == null) return false;
        long nowSec = System.currentTimeMillis() / 1000;
        if (nowSec - f[1] > 600) {
            failures.remove(ip);
            return false;
        }
        return f[0] >= 10;
    }

    private void recordFailure(String ip) {
        int nowSec = (int) (System.currentTimeMillis() / 1000);
        failures.compute(ip, (k, f) -> {
            if (f == null || nowSec - f[1] > 600) return new int[]{1, nowSec};
            f[0]++;
            return f;
        });
    }

    private void serveStatic(HttpExchange ex, String file) throws IOException {
        try (InputStream in = WebServer.class.getResourceAsStream(WEB_ROOT + file)) {
            if (in == null) {
                send(ex, 404, "text/plain", "Missing " + file);
                return;
            }
            byte[] data = in.readAllBytes();
            String type = file.endsWith(".html") ? "text/html; charset=utf-8"
                    : file.endsWith(".png") ? "image/png"
                    : file.endsWith(".webp") ? "image/webp"
                    : file.endsWith(".webmanifest") ? "application/manifest+json"
                    : "application/octet-stream";
            send(ex, 200, type, data);
        }
    }

    private static void sendImage(HttpExchange ex, byte[] png, int maxAge) throws IOException {
        if (png == null) {
            send(ex, 404, "text/plain", "Not found");
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "image/png");
        ex.getResponseHeaders().set("Cache-Control", "public, max-age=" + maxAge);
        ex.sendResponseHeaders(200, png.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(png);
        }
    }

    private static String error(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", msg);
        return o.toString();
    }

    /** POST /crash from the Everwyn Crash Reporter mod in a player's modpack. */
    private void receiveCrash(HttpExchange ex) throws IOException {
        String key = ex.getRequestHeaders().getFirst("X-Crash-Key");
        if (key == null || s.cfg.crashKey == null || s.cfg.crashKey.isBlank()
                || !java.security.MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), s.cfg.crashKey.getBytes(StandardCharsets.UTF_8))) {
            send(ex, 401, "text/plain", "Wrong crash key");
            return;
        }
        byte[] body = ex.getRequestBody().readNBytes(4 * 1024 * 1024 + 1);
        if (body.length > 4 * 1024 * 1024) {
            send(ex, 413, "text/plain", "Too big");
            return;
        }
        Map<String, String> q = query(ex);
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        JsonObject added;
        try {
            added = s.crashes.addFromPlayer(ip, body, "gzip".equalsIgnoreCase(ex.getRequestHeaders().getFirst("Content-Encoding")),
                    q.get("player"), q.get("kind"), q.get("file"), q.get("pack"), q.get("mods"));
        } catch (IllegalStateException tooMany) {
            send(ex, 429, "text/plain", tooMany.getMessage());
            return;
        } catch (Exception bad) {
            send(ex, 400, "text/plain", "Couldn't read the report");
            return;
        }
        if (added == null) {
            send(ex, 409, "text/plain", "Already received");
            return;
        }
        String who = added.get("player").getAsString().isEmpty() ? "A player" : added.get("player").getAsString();
        String cause = added.get("cause").getAsString();
        s.events.add("event", null, who + "'s game crashed" + (cause.isEmpty() ? "" : ": " + cause));
        Notifier.send("crash", who + "'s game crashed", cause.isEmpty() ? "Open the app: Server tab > Crash reports" : cause, "boom");
        Discord.send("server", ":boom: **" + Discord.clean(who) + "**'s game crashed" + (cause.isEmpty() ? "" : ": `" + Discord.clean(cause) + "`"), null, null);
        send(ex, 200, "text/plain", "Thanks, the admins got it");
    }

    /** block / item / entity / gui / other, from a texture path like "ns/textures/block/stone.png". */
    private static String textureCat(String p) {
        int i = p.indexOf("/textures/");
        String rest = i < 0 ? p : p.substring(i + 10);
        String first = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : "";
        return switch (first) {
            case "block", "blocks" -> "block";
            case "item", "items" -> "item";
            case "entity", "entities", "mob", "mobs", "models" -> "entity";
            case "gui", "font", "painting", "particle", "mob_effect", "environment", "map", "misc", "effect" -> "gui";
            default -> "other";
        };
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        send(ex, code, "application/json; charset=utf-8", json);
    }

    private static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        send(ex, code, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        }
    }

    private static Map<String, String> query(HttpExchange ex) {
        String raw = ex.getRequestURI().getRawQuery();
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            m.put(URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static long parseLong(String v, long def) {
        if (v == null) return def;
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
