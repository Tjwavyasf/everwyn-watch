package dev.mrwavy.everwynwatch;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Guilds are FTB Teams parties. Players make and manage them in game with FTB Teams (/ftbteams party create, invite...);
 * the app reads them (name, color, description, owner, members and ranks) and ties them to territories, the theft log
 * and story callings. Read through reflection so the mod works without FTB Teams. Server thread only.
 */
final class Guilds {
    private Guilds() {}

    /** One guild as the app sees it. */
    record Guild(String id, String name, String color, String description, UUID owner, boolean freeToJoin, Map<UUID, String> ranks) {}

    private static boolean triedInit, ok;
    private static Method api, isManagerLoaded, getManager, getTeams, getTeamForPlayerID, sameTeam, getTeamByID;
    private static Method isPartyTeam, getId, getShortName, getOwner, getMembers, getRankForPlayer, getProperty, rgb;
    private static Object pDisplayName, pDescription, pColor, pFreeToJoin;
    private static volatile List<Guild> last = List.of();

    static boolean installed() {
        return FabricLoader.getInstance().isModLoaded("ftbteams");
    }

    private static boolean init() {
        if (triedInit) return ok;
        triedInit = true;
        if (!installed()) return false;
        try {
            Class<?> apiC = Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI");
            Class<?> apiI = Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI$API");
            Class<?> mgr = Class.forName("dev.ftb.mods.ftbteams.api.TeamManager");
            Class<?> team = Class.forName("dev.ftb.mods.ftbteams.api.Team");
            Class<?> props = Class.forName("dev.ftb.mods.ftbteams.api.property.TeamProperties");
            Class<?> prop = Class.forName("dev.ftb.mods.ftbteams.api.property.TeamProperty");
            api = apiC.getMethod("api");
            isManagerLoaded = apiI.getMethod("isManagerLoaded");
            getManager = apiI.getMethod("getManager");
            getTeams = mgr.getMethod("getTeams");
            getTeamForPlayerID = mgr.getMethod("getTeamForPlayerID", UUID.class);
            getTeamByID = mgr.getMethod("getTeamByID", UUID.class);
            sameTeam = mgr.getMethod("arePlayersInSameTeam", UUID.class, UUID.class);
            isPartyTeam = team.getMethod("isPartyTeam");
            getId = team.getMethod("getId");
            getShortName = team.getMethod("getShortName");
            getOwner = team.getMethod("getOwner");
            getMembers = team.getMethod("getMembers");
            getRankForPlayer = team.getMethod("getRankForPlayer", UUID.class);
            getProperty = team.getMethod("getProperty", prop);
            pDisplayName = props.getField("DISPLAY_NAME").get(null);
            pDescription = props.getField("DESCRIPTION").get(null);
            pColor = props.getField("COLOR").get(null);
            pFreeToJoin = props.getField("FREE_TO_JOIN").get(null);
            ok = true;
        } catch (Throwable t) {
            EverwynWatch.LOG.warn("Everwyn Watch: FTB Teams is installed but its API couldn't be read, so guilds are off", t);
        }
        return ok;
    }

    private static Object manager() throws Exception {
        if (!init()) return null;
        Object a = api.invoke(null);
        if (!(Boolean) isManagerLoaded.invoke(a)) return null;
        return getManager.invoke(a);
    }

    /** All guilds (FTB Teams parties), read fresh. Server thread. */
    static List<Guild> all() {
        List<Guild> out = new ArrayList<>();
        try {
            Object m = manager();
            if (m == null) return out;
            for (Object t : (Collection<?>) getTeams.invoke(m)) {
                Guild g = guild(t);
                if (g != null) out.add(g);
            }
        } catch (Throwable e) {
            EverwynWatch.LOG.debug("Couldn't read FTB Teams", e);
        }
        out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        last = out;
        return out;
    }

    private static Guild guild(Object t) throws Exception {
        if (!(Boolean) isPartyTeam.invoke(t)) return null;
        String name = String.valueOf(getProperty.invoke(t, pDisplayName));
        if (name.isBlank()) name = String.valueOf(getShortName.invoke(t));
        String color = "#ffffff";
        try {
            Object c = getProperty.invoke(t, pColor);
            if (rgb == null) rgb = c.getClass().getMethod("rgb");
            color = String.format("#%06x", ((Integer) rgb.invoke(c)) & 0xFFFFFF);
        } catch (Throwable ignored) {
            // keep white
        }
        Map<UUID, String> ranks = new HashMap<>();
        for (Object o : (Set<?>) getMembers.invoke(t)) {
            UUID u = (UUID) o;
            Object r = getRankForPlayer.invoke(t, u);
            ranks.put(u, r instanceof Enum<?> e ? e.name().toLowerCase() : "member");
        }
        return new Guild(getId.invoke(t).toString(), name, color, String.valueOf(getProperty.invoke(t, pDescription)),
                (UUID) getOwner.invoke(t), Boolean.TRUE.equals(getProperty.invoke(t, pFreeToJoin)), ranks);
    }

    /** The guild a player is in, or null (their own one-person team doesn't count). */
    static Guild of(UUID player) {
        try {
            Object m = manager();
            if (m == null) return null;
            Optional<?> t = (Optional<?>) getTeamForPlayerID.invoke(m, player);
            return t.isPresent() ? guild(t.get()) : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** From the last read (any thread): the guild a player is in, or null. */
    static Guild cachedOf(UUID player) {
        for (Guild g : last) if (g.ranks().containsKey(player)) return g;
        return null;
    }

    static Guild cachedById(String id) {
        for (Guild g : last) if (g.id().equals(id)) return g;
        return null;
    }

    /** True if both players are in the same guild. */
    static boolean sameGuild(UUID a, UUID b) {
        if (a == null || b == null || a.equals(b)) return false;
        try {
            Object m = manager();
            if (m == null) return false;
            if (!(Boolean) sameTeam.invoke(m, a, b)) return false;
            Optional<?> t = (Optional<?>) getTeamForPlayerID.invoke(m, a);
            return t.isPresent() && (Boolean) isPartyTeam.invoke(t.get());
        } catch (Throwable e) {
            return false;
        }
    }

    /** For /api/state. Server thread. */
    static JsonObject json(MinecraftServer server, Territories territories) {
        JsonObject o = new JsonObject();
        o.addProperty("installed", installed());
        JsonArray arr = new JsonArray();
        if (installed()) {
            Map<String, JsonArray> lands = new HashMap<>();
            if (territories != null) for (var el : territories.json()) {
                JsonObject t = el.getAsJsonObject();
                if (t.has("guild")) lands.computeIfAbsent(t.get("guild").getAsString(), k -> new JsonArray()).add(t.get("id").getAsString());
            }
            for (Guild g : all()) {
                JsonObject j = new JsonObject();
                j.addProperty("id", g.id());
                j.addProperty("name", g.name());
                j.addProperty("color", g.color());
                if (!g.description().isBlank()) j.addProperty("description", g.description());
                j.addProperty("freeToJoin", g.freeToJoin());
                JsonArray members = new JsonArray();
                for (var en : g.ranks().entrySet()) {
                    JsonObject mm = new JsonObject();
                    mm.addProperty("uuid", en.getKey().toString());
                    mm.addProperty("name", nameOf(server, en.getKey()));
                    mm.addProperty("rank", en.getKey().equals(g.owner()) ? "owner" : en.getValue());
                    mm.addProperty("online", server.getPlayerManager().getPlayer(en.getKey()) != null);
                    members.add(mm);
                }
                j.add("members", members);
                if (g.owner() != null) j.addProperty("owner", nameOf(server, g.owner()));
                j.add("territories", lands.getOrDefault(g.id(), new JsonArray()));
                arr.add(j);
            }
        }
        o.add("list", arr);
        return o;
    }

    static String nameOf(MinecraftServer server, UUID id) {
        var p = server.getPlayerManager().getPlayer(id);
        if (p != null) return p.getGameProfile().getName();
        try {
            Optional<GameProfile> gp = server.getUserCache() == null ? Optional.empty() : server.getUserCache().getByUuid(id);
            if (gp.isPresent() && gp.get().getName() != null) return gp.get().getName();
        } catch (Throwable ignored) {
            // unknown
        }
        return id.toString().substring(0, 8);
    }
}
