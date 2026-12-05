package dev.mrwavy.everwynwatch;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.stat.Stats;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Everwyn Watch: a server-side mod that hosts a small web dashboard
 * (map, players, chat feed, admin tools) you can open on your phone.
 */
public class EverwynWatch implements DedicatedServerModInitializer {
    public static final String MOD_ID = "everwyn-watch";
    public static final Logger LOG = LoggerFactory.getLogger("EverwynWatch");

    private static WatchConfig CONFIG;

    public static WatchConfig config() {
        return CONFIG;
    }

    private final Services s = new Services();
    private WebServer web;
    private int tickCounter = 0;
    private long tickStartNanos = 0;

    @Override
    public void onInitializeServer() {
        Path configDir = FabricLoader.getInstance().getConfigDir();
        Path cacheDir = configDir.resolve("everwyn-watch-cache");
        WatchConfig config = WatchConfig.load(configDir.resolve("everwyn-watch.json"));
        CONFIG = config;
        s.cfg = config;
        s.events = new EventLog(config.eventBufferSize);
        s.markers = new Markers(configDir.resolve("everwyn-watch-markers.json"));
        s.territories = new Territories(configDir.resolve("everwyn-watch-territories.json"));
        s.accounts = new Accounts(config, configDir.resolve("everwyn-watch-audit.json"));
        s.trails = new Trails(cacheDir.resolve("trails.json"));
        s.perf = new PerfMonitor(config);
        s.mobGuard = new MobGuard(config);
        s.crashes = new CrashReports(configDir.resolve("everwyn-watch-crashes"));
        IconRenderer.init(configDir);
        EntityModels.init(configDir);

        // Copy the inventory right before a player dies (before graves/drops take it).
        // Runs in an early phase so other mods' "before death" handlers can't empty or skip it first.
        Identifier beforeOthers = new Identifier("everwyn-watch", "copy_inventory_first");
        ServerLivingEntityEvents.ALLOW_DEATH.addPhaseOrdering(beforeOthers, Event.DEFAULT_PHASE);
        ServerLivingEntityEvents.ALLOW_DEATH.register(beforeOthers, (entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity p && s.vault != null) {
                try {
                    s.vault.snapshot(p);
                } catch (Exception e) {
                    LOG.error("Everwyn Watch couldn't back up {}'s inventory", p.getGameProfile().getName(), e);
                }
            }
            return true;
        });

        // Jail: jailed players can't break, place, use or attack anything, and can't be hurt
        net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) -> !Jail.isJailed(player));
        net.fabricmc.fabric.api.event.player.AttackBlockCallback.EVENT.register((player, world, hand, pos, dir) -> Jail.isJailed(player) ? net.minecraft.util.ActionResult.FAIL : net.minecraft.util.ActionResult.PASS);
        net.fabricmc.fabric.api.event.player.UseBlockCallback.EVENT.register((player, world, hand, hit) -> Jail.isJailed(player) ? net.minecraft.util.ActionResult.FAIL : net.minecraft.util.ActionResult.PASS);
        net.fabricmc.fabric.api.event.player.UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> Jail.isJailed(player) ? net.minecraft.util.ActionResult.FAIL : net.minecraft.util.ActionResult.PASS);
        net.fabricmc.fabric.api.event.player.AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> Jail.isJailed(player) ? net.minecraft.util.ActionResult.FAIL : net.minecraft.util.ActionResult.PASS);
        net.fabricmc.fabric.api.event.player.UseItemCallback.EVENT.register((player, world, hand) -> Jail.isJailed(player)
                ? net.minecraft.util.TypedActionResult.fail(player.getStackInHand(hand)) : net.minecraft.util.TypedActionResult.pass(player.getStackInHand(hand)));

        // Story: mined blocks count for callings
        net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (s.story != null && player instanceof ServerPlayerEntity sp)
                safe("story mine", () -> s.story.onMine(sp, net.minecraft.registry.Registries.BLOCK.getId(state.getBlock()).toString()));
        });
        // Story: /calling shows a player their callings
        net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            for (String name : new String[]{"calling", "callings"}) {
                dispatcher.register(net.minecraft.server.command.CommandManager.literal(name).executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayer();
                    if (p == null || s.story == null) {
                        ctx.getSource().sendFeedback(() -> Text.literal("Only players have callings."), false);
                        return 0;
                    }
                    for (Text line : s.story.describeFor(p)) p.sendMessage(line, false);
                    return 1;
                }));
            }
        });

        // Join / leave alerts
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            ServerPlayerEntity p = handler.getPlayer();
            if (s.jail != null) safe("jail join", () -> s.jail.onJoin(p));
            if (s.story != null) safe("story join", () -> s.story.onJoin(p));
            String name = p.getGameProfile().getName();
            int online = server.getPlayerManager().getCurrentPlayerCount();
            boolean first = p.getStatHandler().getStat(Stats.CUSTOM.getOrCreateStat(Stats.LEAVE_GAME)) == 0;
            if (first) Notifier.send("firstJoin", "New player: " + name, name + " joined " + config.serverName + " for the first time! (" + online + " online)", "tada");
            else Notifier.send("join", name + " joined", name + " is on " + config.serverName + " (" + online + " online)", "video_game");
            Discord.send("join", (first ? ":tada: **" + Discord.clean(name) + "** joined for the first time!" : ":green_circle: **" + Discord.clean(name) + "** joined")
                    + " (" + online + " online)", null, null);
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            if (s.chestLog != null) safe("chest log leave", () -> s.chestLog.onLeave(handler.getPlayer()));
            String name = handler.getPlayer().getGameProfile().getName();
            int online = Math.max(0, server.getPlayerManager().getCurrentPlayerCount() - 1);
            Notifier.send("leave", name + " left", name + " left " + config.serverName + " (" + online + " online)", "wave");
            Discord.send("join", ":red_circle: **" + Discord.clean(name) + "** left (" + online + " online)", null, null);
        });

        // Limited staff can't hurt or kill players
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayerEntity jailed && Jail.isJailed(jailed)) return false;
            if (source.getAttacker() instanceof ServerPlayerEntity a && Jail.isJailed(a)) return false;
            if (entity instanceof ServerPlayerEntity victim && source.getAttacker() instanceof ServerPlayerEntity attacker) return StaffLimits.mayHurt(attacker, victim);
            return true;
        });

        // Deaths
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            // The lore keeper hears about player kills and great beasts slain; the story counts kills for callings
            if (s.story != null && source.getAttacker() instanceof ServerPlayerEntity killer && entity != killer) safe("story kill", () -> s.story.onKill(killer, entity));
            if (s.lore != null && source.getAttacker() instanceof ServerPlayerEntity killer) {
                if (entity instanceof ServerPlayerEntity victim) {
                    if (victim != killer) safe("lore pvp", () -> s.lore.onPlayerKill(killer, victim));
                } else if (Lore.isBoss(entity)) safe("lore boss", () -> s.lore.onBossKill(killer, entity));
            }
            if (!(entity instanceof ServerPlayerEntity p)) return;
            String name = p.getGameProfile().getName();
            String msg;
            try {
                msg = source.getDeathMessage(p).getString();
            } catch (Exception e) {
                msg = name + " died";
            }
            final String message = msg;
            // Save the items first and keep every step separate, so one problem can't lose the death
            if (s.vault != null) safe("death vault (" + name + ")", () -> s.vault.commit(p, message));
            safe("death marker", () -> s.markers.recordDeath(name, p.getWorld().getRegistryKey().getValue().toString(), p.getX(), p.getY(), p.getZ(), message));
            if (s.challenges != null) safe("challenge death", () -> s.challenges.onPlayerDeath(p));
            Notifier.send("death", p.getGameProfile().getName() + " died", msg, "skull");
            Discord.send("death", ":skull: " + Discord.clean(msg), null, null);
        });

        // Safety net: a respawn after dying always gets a death record, even if the death event never reached us
        net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            if (alive || s.vault == null) return; // alive = coming back from the End, not a death
            safe("respawn death record", () -> {
                if (s.vault.respawned(oldPlayer)) {
                    String name = oldPlayer.getGameProfile().getName();
                    s.markers.recordDeath(name, oldPlayer.getWorld().getRegistryKey().getValue().toString(), oldPlayer.getX(), oldPlayer.getY(), oldPlayer.getZ(), name + " died");
                    s.events.add("death", name, name + " died (saved when they respawned)");
                }
            });
        });

        // Clean up leftover wave mobs after a crash or restart
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
            if (s.challenges != null) s.challenges.onEntityLoad(entity);
        });

        // Chat
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            String text = message.getContent().getString();
            s.events.add("chat", sender.getGameProfile().getName(), text);
            // "mob wave go": a random mob wave challenge around the player
            String cmd = text.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z ]", "").replaceAll("\\s+", " ").trim();
            if (config.chatMobWaves && s.challenges != null && (cmd.equals("mob wave go") || cmd.equals("mobwave go"))) {
                sender.getServer().execute(() -> {
                    try {
                        String msg = s.challenges.randomWave(sender);
                        s.events.add("event", sender.getGameProfile().getName(), msg);
                    } catch (IllegalArgumentException e) {
                        sender.sendMessage(Text.literal("[Everwyn] ").formatted(Formatting.GOLD).append(Text.literal(e.getMessage()).formatted(Formatting.YELLOW)));
                    } catch (Exception e) {
                        LOG.error("Everwyn mob wave go failed", e);
                    }
                });
            }
            Discord.send("chat", Discord.clean(text), sender.getGameProfile().getName(), sender.getUuidAsString());
        });
        ServerMessageEvents.COMMAND_MESSAGE.register((message, source, params) ->
                s.events.add("chat", source.getName(), message.getContent().getString()));
        ServerMessageEvents.GAME_MESSAGE.register((server, message, overlay) -> {
            if (!overlay) s.events.addGameMessage(message);
        });

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            s.server = server;
            VoiceBridge.server = server;
            s.vault = new DeathVault(server, config);
            Thread crashImport = new Thread(s.crashes::importServerReports, "EverwynWatch-CrashImport");
            crashImport.setDaemon(true);
            crashImport.start();
            s.challenges = new Challenges(server, s.events, configDir.resolve("everwyn-watch-challenges.json"));
            s.ledger = new LedgerBridge(server);
            LedgerFix.bridge = s.ledger;
            s.limits = new StaffLimits(s, configDir.resolve("everwyn-watch-staff-use.json"));
            StaffLimits.instance = s.limits;
            s.suspicious = new Suspicious(server, config, s.ledger, configDir.resolve("everwyn-watch-alerts.json"));
            if (s.ledger.installed()) s.suspicious.start();
            s.lore = new Lore(server, config, s.events, configDir.resolve("everwyn-watch-lore.json"));
            s.lore.start();
            s.suspicious.lore = s.lore;
            s.story = new Story(server, s.lore, s.events, configDir.resolve("everwyn-watch-story.json"));
            s.jail = new Jail(server, s.events, configDir.resolve("everwyn-watch-jail.json"));
            Jail.instance = s.jail;
            s.chestLog = new ChestLog(server, configDir.resolve("everwyn-watch-chest-takes.json"));
            s.advancements = new AdvancementWatch(server, s.events, configDir.resolve("everwyn-watch-advancements.json"));
            AdvancementWatch.instance = s.advancements;
            s.boards = new Leaderboards(server, cacheDir.resolve("stats-history.json"));
            s.snapshotter = new Snapshotter(server, config, s.markers, s.challenges);
            s.scheduler = new Scheduler(s, configDir.resolve("everwyn-watch-schedule.json"));
            s.restart = new RestartController(s);
            s.snapshotter.services = s;
            s.tiles = new TileRenderer(server, config);
            s.snapshotter.refresh();
            try {
                web = new WebServer(s);
                web.start();
                LOG.info("Everwyn Watch dashboard running on port {}. Your login token is in config/everwyn-watch.json", config.port);
            } catch (IOException e) {
                LOG.error("Everwyn Watch could not start on port {}. Is the port open on your host?", config.port, e);
            }

            // Crash detection: this file exists only while the server is running
            Path flag = cacheDir.resolve("running.flag");
            boolean crashed = Files.exists(flag);
            try {
                Files.createDirectories(cacheDir);
                Files.writeString(flag, Long.toString(System.currentTimeMillis()));
            } catch (Exception ignored) {
                // can't tell next time
            }
            if (crashed) {
                Notifier.send("server", config.serverName + " restarted after a crash", "The server didn't shut down cleanly last time. It's back up now.", "rotating_light");
                Discord.send("server", ":rotating_light: The server crashed and is back online.", null, null);
            } else {
                Notifier.send("server", config.serverName + " is online", "The server finished starting.", "white_check_mark");
                Discord.send("server", ":white_check_mark: The server is online.", null, null);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (web != null) web.stop();
            web = null;
            if (s.challenges != null) s.challenges.shutdown();
            if (s.suspicious != null) s.suspicious.stop();
            if (s.story != null) s.story.stop();
            AdvancementWatch.instance = null;
            Jail.instance = null;
            if (s.chestLog != null) safe("chest log save", s.chestLog::stop);
            if (s.advancements != null) s.advancements.stop();
            s.story = null;
            if (s.lore != null) s.lore.stop();
            LedgerFix.bridge = null;
            StaffLimits.instance = null;
            s.trails.save();
            Notifier.send("server", config.serverName + " is shutting down", "The server is stopping (restart or shutdown).", "stop_sign");
            Discord.send("server", ":octagonal_sign: The server is shutting down.", null, null);
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            try {
                Files.deleteIfExists(cacheDir.resolve("running.flag"));
            } catch (Exception ignored) {
                // next start will think it crashed
            }
        });

        ServerTickEvents.START_SERVER_TICK.register(server -> tickStartNanos = System.nanoTime());

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (s.snapshotter == null) return;
            s.snapshotter.recordTick((System.nanoTime() - tickStartNanos) / 1_000_000.0);
            safe("challenges", s.challenges::tick);
            if (s.vault != null) safe("death backup", s.vault::tick);
            safe("trails", () -> s.trails.tick(server));
            safe("perf", () -> s.perf.tick(server, s.snapshotter.mspt(), s.snapshotter.tps()));
            safe("mobGuard", () -> s.mobGuard.tick(server, s.snapshotter.tps()));
            safe("leaderboards", s.boards::tick);
            safe("schedules", s.scheduler::tick);
            safe("restart", s.restart::tick);
            safe("voice", () -> VoiceBridge.tick(server));
            if (s.story != null) safe("story", s.story::tick);
            if (s.limits != null) safe("staff creative time", s.limits::tick);
            if (s.advancements != null) safe("advancement watch", s.advancements::tick);
            if (s.jail != null) safe("jail", s.jail::tick);
            if (s.chestLog != null) safe("chest log", s.chestLog::tick);
            if (++tickCounter >= Math.max(5, config.snapshotIntervalTicks)) {
                tickCounter = 0;
                safe("snapshot", s.snapshotter::refresh);
            }
        });
    }

    /** A bug in one feature should never crash the server. */
    private static void safe(String what, Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            LOG.error("Everwyn Watch {} error", what, e);
        }
    }
}
