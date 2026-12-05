package dev.mrwavy.everwynwatch;

import net.minecraft.server.MinecraftServer;

/** Everything the web server, actions and schedules need, in one place. */
final class Services {
    MinecraftServer server;
    WatchConfig cfg;
    Snapshotter snapshotter;
    EventLog events;
    TileRenderer tiles;
    Markers markers;
    Territories territories;
    Challenges challenges;
    DeathVault vault;
    Accounts accounts;
    Trails trails;
    PerfMonitor perf;
    MobGuard mobGuard;
    Leaderboards boards;
    Scheduler scheduler;
    RestartController restart;
    LedgerBridge ledger;
    Suspicious suspicious;
    StaffLimits limits;
    Lore lore;
    Story story;
    AdvancementWatch advancements;
    CrashReports crashes;
    Jail jail;
    ChestLog chestLog;
    final SchematicPlacer schematics = new SchematicPlacer();
}
