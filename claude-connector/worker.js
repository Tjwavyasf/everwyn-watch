// Everwyn App connector for Claude (a Cloudflare Worker).
//
// Claude talks to this Worker (MCP over HTTPS); the Worker talks to the Everwyn App on the server exactly like
// the phone app does, with its own staff login. Nothing on the Minecraft server changes and it never needs a
// restart. Everything Claude does shows up in the app's audit log under that login's name.
//
// Settings (Cloudflare → this Worker → Settings → Variables and Secrets):
//   APP_URL        the app's secure address, e.g. https://app.everwynsmp.online   (no slash at the end)
//   APP_TOKEN      the token of the staff login made for Claude (Secret)
//   CONNECTOR_KEY  a long random password; it is part of the link you give Claude (Secret)
//   BLOCKED        optional: actions Claude may never use, comma separated (replaces the default list below)

const DEFAULT_BLOCKED = [
  "account_add", "account_remove", "account_role", "account_reset_device", "admin_name", "pack_undo",
  "kill", "smite", "discord_settings", "notify_settings", "crash_new_key", "crash_notify", "alert_settings",
  "lore_settings", "staff_limit_settings", "staff_limit_add", "staff_limit_remove", "mob_guard_settings",
  "leaderboard_public", "xaero_style",
];

const ACTIONS_HELP = `Actions (pass extra fields in "params"):
Players (player = exact Minecraft name, must be online unless noted):
- broadcast {text}: message to everyone in chat
- message {player, text}: private message to one player
- kick {player, text?}
- ban {player, text?, hours?} (no hours = forever) · unban {player}
- unwhitelist {player} (works offline)
- heal {player} · feed {player} · clear_effects {player}
- gamemode {player, mode: survival|creative|adventure|spectator}
- tp_to_player {player, target} · tp_coords {player, x, y, z, dim?} · to_spawn {player}
- give {player, items: [{id: "minecraft:diamond", count: 10}, ...]}
- clear_inventory {player}
- jail {player, text?, hours?} (works offline; no hours = until let out) · unjail {player} · jail_spot {dim, x, y, z} or {player} or {clear: true}
- chest_undo {id, takeBack?: true} (id from the app's "Taken from chests" list)
World:
- time {value: day|noon|night|midnight} · weather {value: clear|rain|thunder}
- clear_hostiles {dim, cx, cz} (cx/cz = chunk coords, block/16) · clear_all_hostiles {}
- spawn_mob {dim, x, y, z, type: "minecraft:zombie", count?, name?, baby?, owner?}
- package {name?, dim, x, y, z, items?: [{id, count}], announce?: true}: care package chest
- wave_create {name, dim, x, y, z, radius, waves, ...} · wave_cancel {id}
- waypoint_add {name, dim, x, y, z, color?: 0-15} · waypoint_delete {id} · waypoint_share {id, to: "all"|player}
- territory_save {name, color: "#rrggbb", dim, points: [[x,z],...], note?, guild?: GUILD_ID} (add {id} to change one; guild "" = no owner) · territory_delete {id}
- restore_death {id} (give back a saved death inventory)
Lore & story:
- lore_post {title, text, broadcast?} · lore_war {a, b} · lore_end_war {} · lore_heart {value} · lore_calm {}
- story targets: everyone | random | same | people:VALEDORN|AELORIA|BRIDGEBORN|UNDERKIN | player:NAME | guild:GUILD_ID (guild ids from server_status)
- story_send {id, target?} · story_cancel {uid} · story_judge {uid, done, players?} · story_end {}
Schedules: schedule_add {...} · schedule_remove {id} · schedule_run {id}
dim is like "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end".`;

const TOOLS = [
  {
    name: "server_status",
    description: "Everwyn server right now: TPS, who is online (world, x/y/z, health, food, gamemode, ping), time and weather, waypoints, recent deaths, mob-wave challenges, kingdom territories, bans and scheduled jobs.",
    inputSchema: { type: "object", properties: {}, additionalProperties: false },
    annotations: { title: "Server status", readOnlyHint: true },
  },
  {
    name: "recent_activity",
    description: "Recent activity log: chat, joins and leaves, deaths, achievements, staff actions, server events. Newest last.",
    inputSchema: { type: "object", properties: { limit: { type: "integer", minimum: 1, maximum: 200, description: "How many entries (default 40)" } }, additionalProperties: false },
    annotations: { title: "Recent activity", readOnlyHint: true },
  },
  {
    name: "player_inventory",
    description: "A player's inventory, armor, ender chest and trinkets (online or offline).",
    inputSchema: { type: "object", properties: { player: { type: "string", description: "Minecraft name" } }, required: ["player"], additionalProperties: false },
    annotations: { title: "Player inventory", readOnlyHint: true },
  },
  {
    name: "whitelist",
    description: "Everyone on the whitelist and when they were last online.",
    inputSchema: { type: "object", properties: {}, additionalProperties: false },
    annotations: { title: "Whitelist", readOnlyHint: true },
  },
  {
    name: "run_action",
    description: "Do something on the Minecraft server through the Everwyn App, the same as pressing a button in the app. Check server_status first for exact player names and coordinates.\n" + ACTIONS_HELP,
    inputSchema: {
      type: "object",
      properties: {
        action: { type: "string", description: "Action name from the list" },
        params: { type: "object", description: "The action's fields", additionalProperties: true },
      },
      required: ["action"],
      additionalProperties: false,
    },
    annotations: { title: "Run an action", readOnlyHint: false, destructiveHint: true },
  },
];

const PROTOCOLS = ["2025-06-18", "2025-03-26", "2024-11-05"];

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (!env.CONNECTOR_KEY || url.pathname !== "/mcp/" + env.CONNECTOR_KEY) {
      return new Response(url.pathname === "/" ? "Everwyn connector is running." : "Not found", { status: url.pathname === "/" ? 200 : 404 });
    }
    if (request.method === "GET") return new Response("Use POST", { status: 405, headers: { Allow: "POST" } });
    if (request.method === "DELETE") return new Response(null, { status: 204 });
    if (request.method !== "POST") return new Response("Use POST", { status: 405 });

    let msg;
    try { msg = await request.json(); } catch (e) { return rpcError(null, -32700, "Bad JSON"); }
    if (Array.isArray(msg)) {
      const out = [];
      for (const m of msg) { const r = await handle(m, env); if (r) out.push(r); }
      return out.length ? json(out) : new Response(null, { status: 202 });
    }
    const r = await handle(msg, env);
    return r ? json(r) : new Response(null, { status: 202 });
  },
};

async function handle(m, env) {
  if (!m || typeof m !== "object") return { jsonrpc: "2.0", id: null, error: { code: -32600, message: "Bad request" } };
  if (m.id === undefined || m.id === null) return null; // notifications need no answer
  const ok = result => ({ jsonrpc: "2.0", id: m.id, result });
  switch (m.method) {
    case "initialize": {
      const asked = m.params?.protocolVersion;
      return ok({
        protocolVersion: PROTOCOLS.includes(asked) ? asked : PROTOCOLS[0],
        capabilities: { tools: {} },
        serverInfo: { name: "everwyn", title: "Everwyn SMP", version: "1.0.0" },
        instructions: "Controls the Everwyn SMP Minecraft server (Fabric 1.20.1) through the Everwyn App. Look things up with server_status / recent_activity before acting, use exact player names, and tell the owner what each action did.",
      });
    }
    case "ping": return ok({});
    case "tools/list": return ok({ tools: TOOLS });
    case "tools/call": {
      try {
        const text = await callTool(m.params?.name, m.params?.arguments || {}, env);
        return ok({ content: [{ type: "text", text }] });
      } catch (e) {
        return ok({ content: [{ type: "text", text: String(e.message || e) }], isError: true });
      }
    }
    default: return { jsonrpc: "2.0", id: m.id, error: { code: -32601, message: "Unknown method " + m.method } };
  }
}

async function app(env, path, body) {
  if (!env.APP_URL || !env.APP_TOKEN) throw new Error("The connector isn't set up yet: APP_URL and APP_TOKEN are missing in the Worker's settings.");
  const res = await fetch(env.APP_URL.replace(/\/+$/, "") + path, {
    method: body ? "POST" : "GET",
    headers: { "X-Watch-Token": env.APP_TOKEN, "X-Watch-Device": "claude-connector", ...(body ? { "Content-Type": "application/json" } : {}) },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let data;
  try { data = JSON.parse(text); } catch (e) { data = null; }
  if (res.status === 401) throw new Error("The app refused the login token. Check APP_TOKEN (the login may have been removed).");
  if (!res.ok) throw new Error((data && data.error) || `The app answered ${res.status}`);
  return data;
}

async function callTool(name, args, env) {
  switch (name) {
    case "server_status": {
      const s = await app(env, "/api/state");
      const out = {
        server: s.serverName, tps: s.tps, mspt: s.mspt, online: `${(s.players || []).length}/${s.maxPlayers}`,
        players: (s.players || []).map(p => ({ name: p.name, dim: p.dim, x: Math.round(p.x), y: Math.round(p.y), z: Math.round(p.z), health: p.health, food: p.food, gamemode: p.gamemode, ping: p.ping, origin: p.origin })),
        spawn: s.spawn, worlds: (s.worlds || []).map(w => w.id || w),
        waypoints: s.waypoints, recentDeaths: s.deaths, challenges: s.challenges,
        territories: (s.territories || []).map(t => ({ id: t.id, name: t.name, color: t.color, dim: t.dim, corners: t.points, note: t.note })),
        bans: s.bans, schedules: s.schedules, restartAt: s.restartAt,
        guilds: (s.guilds?.list || []).map(g => ({ id: g.id, name: g.name, color: g.color, description: g.description, leader: g.owner, members: g.members.map(m => `${m.name} (${m.rank}${m.online ? ", online" : ""})`), territories: g.territories })),
        jail: s.jail,
      };
      for (const k of ["time", "timeOfDay", "raining", "thundering"]) if (s[k] !== undefined) out[k] = s[k];
      return JSON.stringify(out);
    }
    case "recent_activity": {
      const d = await app(env, "/api/events?after=0");
      const n = Math.max(1, Math.min(200, args.limit || 40));
      return JSON.stringify((d.events || []).slice(-n).map(e => ({ when: new Date(e.time).toISOString(), type: e.type, who: e.who, text: e.text })));
    }
    case "player_inventory": {
      if (!args.player) throw new Error("Which player?");
      return JSON.stringify(await app(env, "/api/inventory?player=" + encodeURIComponent(args.player)));
    }
    case "whitelist": return JSON.stringify(await app(env, "/api/whitelist"));
    case "run_action": {
      const action = String(args.action || "");
      const blocked = env.BLOCKED ? env.BLOCKED.split(",").map(x => x.trim()).filter(Boolean) : DEFAULT_BLOCKED;
      if (!action) throw new Error("Which action?");
      if (blocked.includes(action)) throw new Error(`"${action}" is turned off for Claude. The owner can do it in the app.`);
      const body = { ...(args.params || {}), action };
      const d = await app(env, "/api/action", body);
      if (d && d.ok === false) throw new Error(d.error || "The server said no");
      return (d && d.message) || "Done";
    }
    default: throw new Error("Unknown tool " + name);
  }
}

const json = o => new Response(JSON.stringify(o), { headers: { "Content-Type": "application/json" } });
const rpcError = (id, code, message) => json({ jsonrpc: "2.0", id, error: { code, message } });
