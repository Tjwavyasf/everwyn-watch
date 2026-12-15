# Everwyn Watch — Changelog

Built from the git history of `claude/funny-feynman-ifcll1` (which contains all Everwyn Watch commits). Dates are commit dates. Short hashes refer to that history.

## iPhone widget — 2026-12-15 (branch `everwyn-app`, no mod change)
- `iphone-widget/`: source of an "Everwyn SMP" widget for the Claude iPhone app (players online, top playtime this week, week totals, Lock Screen count). It reads only the public `/board.json`, so it needs the public leaderboard on. Nothing in the mod changed.

## 2.18.0 — 2026-12-14 (branch `everwyn-app`)
Owner's request: rebuild step 2, the leaderboard.
- **New Ranks tab:** big title for the chosen board, This week / This month / All time switch, scrolling category buttons, a podium for the top 3 (faces, crown on #1, gold/silver/bronze steps), then places 4–25 with bars. Tap anyone to open their page. Choices are remembered (`ew_bcat`, `ew_bper`).
- **New boards:** Treasure found (diamond, emerald and ancient debris ore mined), Callings finished (story callings, all chapters), Days in a row (streak of days with playtime, from the daily snapshots; missing a day starts again), and "Richest" when a scoreboard looks like money (name has money/coin/balance/bank/cash/dollar/wallet/gold). There is no economy mod on the server, so Richest only shows up once one adds such a scoreboard.
- **Guild ranking** for whatever board is picked (members added up; needs FTB Teams). **Champions**: the leader of every board for the period, tap to open that board. **Longest streaks** (best in the last 100 days).
- Server: `/api/leaderboard` adds `month` per player, `all.callings`, `all.streak`, `bestStreak`, the `treasure` stat, and categories `callings`/`streak` with `allOnly`. Daily history now keeps 100 days (was 40) in the cache file `stats-history.json` (same format). A stat that is new since an old snapshot (treasure) starts counting from that snapshot instead of counting everything as new.
- Story save file gets an additive `answered` map (player name → callings finished) so totals survive chapter changes; on first start it is filled from the running chapter.
- Public `/board` page: This month added, Days in a row shown as days.
- Tested: build; app + board syntax; mock server screenshots (podium, list, guilds, champions, streaks, Richest) with no page errors. Not tested on the real server.

## 2.17.0 — 2026-12-14 (branch `everwyn-app`)
Owner's request: rebuild the app with a new look that's easier to use, remove some features and add some. Done step by step; this is step 1 (new look, new menus, Home screen, removals). Next: big leaderboard, player profile cards, events calendar.
- **New menus:** bottom bar is now Home · Map · Players · Ranks · Lore · Server. Each tab has gold pill sub-tabs at the top (remembered per tab in `localStorage` `ew_panes`):
  - Home: Overview / Activity (the old feed).
  - Players: Online / Guilds (only with FTB Teams) / Places (waypoints, challenges) / Deaths.
  - Ranks: the leaderboard (gets rebuilt in step 2).
  - Server: Safety (jail, chest takes, bans, whitelist, staff limits, achievement check; staff only) / World (time & weather, schedules, mob cleanup and guard, RPG armor, textures & models) / Health (performance, lag finder, map stats, crashes, restart) / Logins.
- **Home dashboard:** greeting, players online, TPS and time/weather; quick buttons (announce, day/night, rain/clear, clear dropped items, jail, story; each only shown if that login may do it); faces of who's online; current story chapter and callings; staff tiles (in jail, chest takes, saved deaths); "Lately" with the newest events. Refreshes every 30 s.
- **Removed (owner's choice):** modpack installer and single mod upload (`PackInstaller`, `SingleModUpload`, `/api/pack`, `/api/mod-upload`, action `pack_undo`); Ledger tools (Ledger sheet, `/api/ledger`, `ledger_rollback`, per-player "What they changed", chest history `/api/containers` + `/api/chest`); suspicious-activity alerts and X-ray check (`Suspicious`, `/api/alerts`, `/api/xray`, `alert_*` actions). `LedgerBridge` is kept only for the Ledger save fix. In game, `/ledger rollback` is blocked for limited moderators.
- The lore now hears about thefts from the "Taken from chests" log instead of the old alerts (same `theft` crime; at most once per thief/owner per 30 min).
- Look: rounder cards, taller buttons, pill nav, same Everwyn night/plum + gold theme and fonts.
- Saved data unchanged. Old `suspicious`/alert settings in the config are simply ignored.
- Tested: build; app syntax; mock server screenshots of every tab and sub-tab with no page errors. Not tested on the real server.

## 2.16.0 — 2026-12-06 (branch `everwyn-app`)
Owner's request: guilds, tied to FTB Teams.
- **Guilds = FTB Teams parties** (`Guilds`, read through reflection; nothing changes when FTB Teams isn't installed). Players make and manage guilds in game with FTB Teams (Teams button / `/ftbteams party create`, invite, ranks, color, description). Checked against FTB Teams 2001.3.2 for 1.20.1 (`FTBTeamsAPI.api().getManager()`, `Team.getProperty(TeamProperties.DISPLAY_NAME/DESCRIPTION/COLOR/FREE_TO_JOIN)`, `getMembers`, `getRankForPlayer`, `arePlayersInSameTeam`).
- `/api/state`: `guilds {installed, list[{id, name, color, description, freeToJoin, owner, members[{uuid,name,rank,online}], territories[ids]}]}`; each player gets `guild`, `guildName`, `guildColor`.
- Territories: optional `guild` field (team id; additive) set in the territory form ("Owned by guild"). The map shows the guild's name under the territory name; the territory page says whose land it is.
- Theft log (`ChestLog`): guildmates taking from each other's chests aren't logged (shared guild chests).
- Story: new calling target `guild:<team id>` ("Guild: name" in Send to / Send now).
- App: Players tab → Guilds (color, members, online count, leader, land); a guild's page lists members by rank (Leader/Officer/Member) and its land (tap = map). Guild tag on players in the list.
- Connector: `server_status` includes guilds and jail; help lists `guild:` targets and territory `guild`. Paste `worker.js` into Cloudflare again to update (optional).
- Tested: build; app syntax; mock server (guild list, guild page, map label). Not tested with FTB Teams on the real server.

## 2.15.0 — 2026-12-06 (branch `everwyn-app`)
Owner's request: when someone dies and their items aren't saved, give them back automatically with "You have been blessed by the Everwyn gods".
- `DeathVault`: 1.5 s after a death with items (keepInventory off), the server looks at the death spot. If it's loaded and there is no grave/corpse (YIGD blocks, any block or entity whose id contains grave/tomb/corpse) and no dropped item above the world's bottom within 12 blocks, the death is marked `lost` (+ `blessPending`, survives a restart for 24 h). When the player is alive again, the saved items go back into their slots (XP not given, current items moved aside), with chat "You have been blessed by the Everwyn gods." and a "Blessed" title. The record gets `blessed` (time). Void deaths with YIGD installed are left alone (YIGD may put the grave elsewhere). Unloaded spot = no blessing (no guessing, no dupes).
- Config `blessLostDeaths` (default true; additive) turns it off.
- App: Deaths list shows "Blessed" / "Lost · comes back on respawn"; the death page explains a blessing.
- Tested: build; app syntax. Not tested on the real server.

## 2.14.1 — 2026-12-05 (branch `everwyn-app`)
Owner's report: moderators could still do anything even after unticking boxes and saving. The app already checked the boxes for app buttons; the gap was in the game (opped moderators could type any command).
- **The ticked boxes now also limit moderators' commands in game.** For a moderator (matched by Minecraft name), a command every player may use still works; an operator command only works if it matches a ticked action (`StaffLimits.commandActions`: /gamemode→gamemode, /tp→teleport, /give→give, /kick, /ban, /pardon, /whitelist remove, /clear, /effect, /time, /weather, /summon, /say, /ledger rollback...). Everything else (op, deop, stop, fill, setblock, gamerule, execute, ...) is blocked for them and logged as `staff_command` in the activity log. Daily creative/teleport counts still apply on top.
- New optional field `mc` on `accounts` entries (additive): the moderator's Minecraft name when the login has a different name. Set in Staff logins → What they can do → "Their Minecraft name". `account_perms` takes `mc`.
- Tested: build; app syntax. Not tested on the real server.

## 2.14.0 — 2026-12-05 (branch `everwyn-app`)
Owner's request: undo stealing, and a jail where people can join but can't do anything and can't move.
- **Jail** (`Jail`, `config/everwyn-watch-jail.json`): actions `jail {player, text?, hours?}` (works for offline players: starts when they join), `unjail {player}`, `jail_spot {dim,x,y,z}` / `{player}` (where they stand) / `{clear:true}`. A jailed player is held at the jail spot (or frozen where they stood if no spot), put in adventure mode, can't break/place/use/attack (Fabric callbacks), can't be hurt or hurt others, and can't use commands except msg/tell/w/r/me/calling (`CommandLimitMixin`). Timed jail lets them out by itself. When let out they get their game mode back and return to where they were jailed. `/api/state` has `jail {spot?, jailed[]}`. App: Jail / Let out buttons on the player page (online and offline), Jail card on the Server tab (list, Let out, Set jail spot).
- **Taken from chests** (`ChestLog`, `config/everwyn-watch-chest-takes.json`, works without Ledger): when a player opens a container block (the one they're looking at, checked against the open screen's slots), its contents are copied; on close the difference is what they took/put. The player who put the most items into a container counts as its owner; takes by the owner aren't logged. Keeps the last 3000 takes. `GET /api/chest-takes?player=` (staff); action `chest_undo {id, takeBack}` puts the items back (what doesn't fit drops on top) and takes them off the taker if they still have them (online inventory, or their save file when offline). Needs the chest's chunk loaded. App: Server tab → Taken from chests, and "Taken from chests" on a player's page.
- New moderator permissions: jail/unjail, jail spot, chest undo. Connector help text lists the new actions (paste `worker.js` into Cloudflare again to update it; optional).
- Tested: build; app syntax; mock server: jail list, set spot, let out, jail from the player page, takes list and Undo. Not tested on the real server.

## 2.13.0 — 2026-12-05 (branch `everwyn-app`)
Owner's request: story callings must work without a reward or an item (that blocked the owner before).
- Two new calling goals: **"Staff check it"** (`staff`, now the default for new callings): free text of what to do (build a shop, roleplay...), the calling runs until its deadline and staff tap **Done** (optionally naming who did it; empty = everyone it was sent to who is online) or **Failed** under "Callings happening now". **"Just the story"** (`story`): the server tells the story and it counts as done right away (reward, story effects and follow-ups still apply).
- New action `story_judge {uid, done, players?}` (grantable to moderators under Story).
- The reward item is clearly optional in the form ("Leave empty for none").
- Saved story data unchanged except the new goal names.
- Tested: build; app syntax; on the mock server: writing both kinds of calling and Done/Failed. Not tested on the real server.

## 2.12.0 — 2026-12-05 (branch `everwyn-app`)
Owner's request: moderators need to be able to do more (before, only admins could do most things).
- **The owner picks what each moderator can do.** Staff logins → "What they can do" on a moderator opens checkboxes in four groups (Players, World, Story, Server); each box switches on one or more app actions. Stored per login as `allow` in the config's `accounts` entries (additive; missing = the old standard set: kick, unwhitelist, gamemode, tp_to_player, tp_coords, to_spawn). New owner-only action `account_perms {name, actions}`; only actions in `Accounts.GRANTABLE` can be granted. Kill, smite, logins, modpack undo and settings (notifications, Discord, mob guard, lore keeper on/off, crash reports, public leaderboard) stay owner/admin only. Daily creative/teleport limits for moderators still apply.
- `Accounts.allowed`/`describe` are now per login (instance methods), so `me.can` in `/api/state` lists exactly what that moderator may do.
- App: screens that checked "admin" now check the specific action, so a moderator sees exactly the buttons they were given: territories (⚑ button, long-press menu, territory menu), care packages and mob waves (builder, long-press menu, cancel), give items, schematics, Ledger rollback, death restores, unban, time/weather (world card), clear items / hostile mobs (lag tools), remove mob, schedules, story (chapters and callings), lore controls (posting, feuds, wars, Heart; the on/off settings stay admin).
- Tested: build; app syntax; on the mock server: the checkbox screen, saving, and a moderator with/without the territory permission seeing/not seeing the territory button. Not tested on the real server.

## 2.11.1 — 2026-12-04 (branch `everwyn-app`)
Owner's server log showed freezes: "Chunk read ... took too long (> 1min)", Valkyrien Skies "Too many physics frames", voice chat timeouts, spark "Timed out waiting for world statistics", plus Everwyn Watch "map problem (reading loaded chunks)" timeouts and a Ledger warning on every scan.
- **The map no longer competes with players for chunk loading** (new `ServerLoad`). The 2D map and the 3D "real blocks" view read saved chunks through the server's own chunk storage queue (`ThreadedAnvilChunkStorage.getNbt`), the same queue that loads chunks for players. Before, one open map could queue up to 6 tiles × 64 chunks a second. Now all saved-chunk reads share a budget of 20 a second (burst 64); after any read slower than 3 s the map stops reading saved chunks for 30 s; and while the server is behind (average tick over 45 ms, or no tick for a second) the map draws nothing new and serves what it already has (tiles from memory/disk cache, 503 "busy" otherwise, which the app retries later).
- **Ledger warning**: the full "couldn't read Ledger's database" warning is logged at most every 30 minutes, and the mod no longer creates an empty `ledger.sqlite` when the file is missing (the fallback connection could do that). The owner's log says the database at `./Everwyn/ledger.sqlite` has no Ledger tables: Ledger is probably writing somewhere else (MySQL or another folder) or that file was reset.
- Not the root cause of the freezes by itself: the server thread was stalling (chunk reads over a minute). Owner was asked for a spark profile during lag.
- Tested: build; rationing logic off-server. Not tested on the real server.

## Claude connector — 2026-12-04 (branch `everwyn-app`, no mod change)
Owner's request: control the server from Claude (the app wasn't reachable because it isn't https).
- New folder `claude-connector/`: `worker.js` is a Cloudflare Worker that is an MCP server for Claude custom connectors. It calls the app's existing API (`/api/state`, `/api/events`, `/api/inventory`, `/api/whitelist`, `/api/action`) with its own staff login token (`X-Watch-Device: claude-connector`, so the device lock is fine). Tools: `server_status`, `recent_activity`, `player_inventory`, `whitelist`, `run_action`. Login, settings and modpack actions are blocked in the Worker (`DEFAULT_BLOCKED`, or a `BLOCKED` variable); the login's role still applies, and kill/smite stay owner-only. The link is protected by a secret path (`/mcp/<CONNECTOR_KEY>`).
- `claude-connector/README.md`: owner's setup steps, including giving the app an https address through Cloudflare (proxied DNS record + Origin Rule port rewrite + SSL Flexible).
- No server restart and no jar change needed. Tested against the mock server (initialize, tools/list, status, an action, a blocked action, wrong key). Not tested on Cloudflare or with the real server.

## 2.11.0 — 2026-12-03 (branch `everwyn-app`)
Owner's request: "draw out kingdom territories and it shows up on the map for everyone, any color, and in the middle it shows the flag, color and name".
- **Kingdom territories** (`Territories`, new file `config/everwyn-watch-territories.json`; existing files unchanged). Each one has a name (up to 40 letters), any color (`#rrggbb`), the world, the border corners (3 to 400 x/z points), an optional flag picture (PNG or JPEG data URL, at most 80 KB) and an optional "about this kingdom" note. At most 100 territories.
- **Drawing (owner and admins)**: the new ⚑ button on the map (or hold the map → "Draw a kingdom territory from here") starts drawing. Tap the map corner by corner; a bar shows Undo corner / Finish / Cancel, and dragging/zooming still works. Tapping the first corner again also finishes. Then a form asks for the name, a color (big square = any color, plus 10 quick colors) and a flag picture (any picture; the app shrinks it to at most 128 × 96 before sending).
- **Everyone sees them** on the 2D map: filled in the kingdom's color with a colored border, and in the middle (the shape's center, or the spot farthest from the border for odd shapes) a flag on a gold pole (the picture, or a pennant in the kingdom's color when there's none) above the name on a chip of the kingdom's color. Tapping a territory (its flag or anywhere inside) shows the flag big, the name, the color, the note, its size, its center and who is inside right now. Owner and admins also get Edit name/color/flag, Redraw the border and Delete.
- Server: the map list comes with `/api/state` (`territories`, without the pictures); pictures load from `/api/flag?id=` and are cached by the app. Actions `territory_save` (new, or change only the fields sent) and `territory_delete` (owner/admin; moderators and viewers can't) save the file on the web thread, not the server thread. `/api/action` now accepts bodies up to 400 KB (for the flag).
- Not in the 3D views yet (2D map only).
- Tested: build; save/change/reload/delete and bad input off-server; drawing, the form, flag upload, map drawing and the territory info on the mock server. Not tested on the real server.

## 2.10.0 — 2026-12-03 (branch `everwyn-app`)
Owner's request: "get EVERY texture in game and put it in the watcher and every model".
- **Every mob has its real 3D model** (`EntityModels`, new endpoints `/api/entitymodel?id=&baby=` and `/api/entitytex?p=`).
  - Vanilla: Java keeps mob shapes in code, so the mod uses Mojang's official Bedrock sample files (same mobs, same texture layout). Only a list of file names ships with the mod (`assets/everwyn-watch/bedrock-index.json`, generated from tag v1.20.10.1, with a newer commit for the few mobs that tag lacks: iron golem, polar bear, snow golem, wither, ender dragon). The model and texture files are downloaded from raw.githubusercontent.com the first time a mob is seen and kept in `config/everwyn-watch-cache/bedrock/` (like the client jar for icons). All 1.20.1 living mobs are covered; inheritance (`geometry.a:geometry.b`), old and new geometry formats, // comments and TGA textures are handled. Java ids that differ are mapped (zombified_piglin, evoker, villager v2, tropical_fish, …).
  - Modded: GeckoLib mobs ship `assets/<mod>/geo/*.geo.json`; the mod finds the best match for the entity id in the mod jars plus its texture under `textures/entity`. Mobs a mod draws only with code stay simple shapes.
  - App: the 3D map swaps each mob's box for its model when it arrives (bones, pivots, bind-pose and cube rotations, box and per-face UVs, mirror, inflate); legs swing and heads turn. The old hand-made models stay as the first fallback.
- **Blocks Minecraft draws with code now have their real shape in 3D**: chests (single, double, trapped, ender), beds, shulker boxes (any facing), standing/wall/hanging signs (all woods, 16 rotations), mob heads (skeleton, wither skeleton, zombie, creeper, piglin, player), the bell under its frame, decorated pots and banners. Faces are cut from the block's entity texture (`everwyn:crop/...` texture refs in the atlas). Before, chests/beds/shulkers were plain stand-ins and signs, heads and banners didn't show at all.
- **Textures & models browser** (Server tab, any login): "Browse textures" lists every texture from Minecraft and every mod (`/api/textures?q=&cat=&offset=`, built once from the client jar and the mod jars; search, categories, 240 at a time, tap for a big view with its size). "Browse mob models" lists every entity type (`/api/mobmodels`) and shows any one as a turning 3D model (drag to turn) with its texture.
- Tested: model lookup off-server for 29 vanilla mobs and the GeckoLib example mobs (downloads, TGA decode, inheritance); renders checked in a test page and in the app's 3D view on the mock server (mobs, chests, beds, shulker, signs, heads, bell, pot, banner); browser screens. Not tested on the real server (needs raw.githubusercontent.com reachable from BisectHosting; if it's blocked, vanilla mobs stay as before).

## 2.9.0 — 2026-12-03 (branch `everwyn-app`)
Owner's request: mods must not kill players with the app; creative auto-ends with "limit reached"; one person per login (logins were being shared to cheat achievements); show whether achievements were earned legit or with creative; lore written like a real story.
- **Only the owner can kill**: `kill` and `smite` are now owner-only (`Accounts.OWNER_ONLY`), even for admins. In game, players on `limitedStaff` (and moderator logins named after their Minecraft name) cannot hurt other players (`ServerLivingEntityEvents.ALLOW_DAMAGE` → `StaffLimits.mayHurt`, action-bar message) and cannot run `/kill` or `/damage` on anyone but themselves (also inside `/execute … run`).
- **Creative is timed and ends by itself**: each creative use lasts `staffCreativeMinutes` (new config, default 30; app setting 1–600). Every second `StaffLimits.tick()` checks limited staff; anyone in creative/spectator without a running use (time up, uses gone, or got there some other way) is put back in survival with Slow Falling and told "Creative limit reached for today (2 of 2 used)…" or "Your creative time is up…". One-minute warning. Limited staff can't put other players in creative. Running uses are saved (`creativeUntil` in the staff-use file).
- **One person per login**: the app now sends a device id (`X-Watch-Device`, random, kept in the browser). Each non-owner login locks to the first device that uses it; other devices get 403 "This login is already used on another device…" and the owner gets an alert ("Login shared?", at most every 10 min) plus an audit entry. Staff logins list shows locked / blocked tries and a "New device" button (owner only, action `account_reset_device`). Config accounts gained `device`, `deviceSince`, `blockedTries`, `lastBlocked`, `lastBlockedIp` (additive).
- **Achievement check** (`AdvancementWatch` + new `mixin/AdvancementMixin` on `PlayerAdvancementTracker.grantCriterion`, file `config/everwyn-watch-advancements.json`): every achievement earned from now on is saved with how: legit survival, in creative/spectator, within 2 hours after creative (likely creative items), or given by `/advancement`. Not-legit ones go in the activity log and send a "suspicious" alert. Achievements view shows a badge per achievement (✔ legit, C creative, / command) and the detail says how; Server tab has a new "Achievement check" list (not legit only / everything, player search). API `/api/achievementlog`.
- **Lore written as a story**: all Chronicle text in `Lore` rewritten as prose with several variants each, and places now read like "in the dark forest under the moon, near 120, -40". Callings (`Story`) have story intros and win/lose lines, framed in chat with ornaments; the chapter summary now opens with "THE TALE OF …": an intro, one section per day, an epilogue, then the old record. App: the Chronicle is a storybook (days as pages, drop caps, gold lead-ins, "Read the whole Chronicle"), and chapter summaries open as a formatted book.
- Tested: build; app syntax and screens on the mock server; summary text off-server. Not tested on a real server (both mixins, auto-survival, damage block, device lock, achievement hook).

## 2.8.0 — 2026-12-03 (branch `everwyn-app`)
- **Story chapters and callings** (`Story`, new file `config/everwyn-watch-story.json`; owner's request: "inject lore for 2 weeks, it makes people do things, rewards them or changes the lore, then gives me a summary").
  - **Chapter**: title, story intro (told to everyone line by line in chat plus a screen title), length in days (default 14), players needed online (default 4), callings per day (default 2), and whether the server writes its own callings when the owner's run out. Ends by itself at the end time or with "End chapter now".
  - **Callings** (the owner's list, kept between chapters, sent in written order): who gets it (everyone, one people, one random player, a named player, or "same players" for follow-ups), goal (`item` = have N of an item in inventory, optionally taken; `kill` = N mobs of an id or `hostile`; `pvp` = N player kills, optionally of one people; `mine` = N blocks of an id; `visit` = get within a radius of x/z in a world; `peace` = no player kills, optionally of one people, until time is up), time limit in hours, reward (item + count, XP levels; given on next join if offline), lines told when it's done and when it fails (several lines, shown 2.5 s apart; defaults like "So... you chose your own path." / "That wasn't supposed to happen this way."), story changes on win/fail (Heart ±, a feud ±, start a war), branching follow-ups (`thenWin` / `thenLose` → another calling sent right after), "not before day N" and "only as a follow-up".
  - **Sending**: every 5 s on the server thread; at most `perDay` a day, at least 45 min apart, at most 3 running at once, only while `minPlayers` are online. The owner can also send any calling right away to anyone ("Send now") and cancel a running one.
  - **Tracking**: item counts in inventories every 5 s; kills via `AFTER_DEATH`; mining via Fabric `PlayerBlockBreakEvents.AFTER` (new); visits every 5 s. Group callings share progress; people/everyone callings include players who log in later. Reminders at half time and 10 minutes left; "halfway there" message.
  - **Server-written callings** (when the owner's run out, `auto`): built from what's going on: monsters around the Heart (everyone), tributes for each people present (iron for Valedorn, saplings for Aeloria, bread for the Bridgeborn, coal for the Underkin), truces between feuding peoples (feud ≥30), strikes when feuds are hostile (≥60), a vision at world spawn or bones for an oracle for one random player.
  - In game: `/calling` (or `/callings`) lists a player's callings with progress and time left; players are reminded when they join; outcomes go in the Chronicle and chat (kinds `calling`, `chapter`).
  - **Chapter summary** (plain text, kept for the last 12 chapters, phone push "Chapter finished"): every calling with day, who, goal, result and helpers; who answered the most; each people's results; player kills by people and the deadliest players; Heart and every feud start → end; wars; "threads to pick up" (failed callings, worst feud, top player, Heart state); the full Chronicle of the chapter. App: Read / Copy / Save as file.
  - API `/api/story` (any login sees the chapter and callings; admins also get the calling list and summaries). Admin actions: `story_start`, `story_edit`, `story_end`, `story_calling_save`, `story_calling_delete`, `story_calling_move`, `story_send`, `story_cancel`, `story_clear_used`.
  - App Lore tab: chapter card (day X of N, running callings with progress bars, finished ones), calling list with ↑ ↓ Edit / Send now / Delete, calling editor (fields change with the goal), chapter summaries.
- Lore: Chronicle keeps 1,500 entries (was 300) so a whole chapter fits; new helpers for the story (`chronicle`, `chronicleQuiet`, `storyHeart`, `storyFeud`, `storyWar`, `peopleFor`).
- Tested off-server: calling validation and errors, chapter start/end, summary text, save/reload; app screens on the mock server. Not tested on a real server (titles, rewards, item checks, mining, /calling).

## 2.7.0 — 2026-12-03 (branch `everwyn-app`)
- **Lore keeper** (`Lore`, state in new file `config/everwyn-watch-lore.json`). The server writes its own story from what players do, using the four peoples from everwynsmp.online (Valedorn/Humans, Aeloria/Elves, the Bridgeborn/Half-Elves, the Underkin/Goblins). A player's people comes from their Medieval Origins origin (`OriginsCompat.origin`, read every minute for online players and remembered by name for offline use).
  - Inputs: PvP kills (`AFTER_DEATH`, attacker is a player), crimes from `Suspicious.push` (theft/grief/pet), boss kills (dragon, wither, warden, elder guardian, or any mob with ≥150 max health or "boss" in its id).
  - 6 feuds (one per pair of peoples, 0–100): cross-people kill +12, theft +6, grief +8, pet kill +10; −3 every hour; boss kill calms the slayer's people's feuds by 4. Chronicle entries at 30 (tension) and 60 (hostile); at 90 a one-hour **Border War** starts (kills between the two count as score; winner announced; feud reset to 40, 24 h cooldown for that pair).
  - **Rivals**: two players who keep killing each other (entries at 2, 4 and 7 kills).
  - **Heart of Everwyn** (0–100, starts 60): −1 per PvP kill (−2 kinslaying), −0.5 per crime, −5 when a war starts, +3/+5 per boss kill, +0.5 each hour with no PvP. Omens when it crosses 80/60/40/20/5 either way.
  - Every entry goes in the Chronicle (300 kept), the app feed, game chat (gold "✦ Title ✦" + italic text; small news at most every 3 minutes, big news always) and Discord (when Discord events are on).
  - Config (additive): `loreEnabled`, `loreBroadcast` (both on). API `/api/lore` (any login). Admin actions: `lore_post`, `lore_war`, `lore_end_war`, `lore_heart`, `lore_calm`, `lore_settings`.
  - App: new **Lore** tab (book icon): Heart meter, people counts, war banner with score and time left, feud bars in each people's color, rivals, the Chronicle, and admin controls (switch on/off, announce on/off, write an entry, declare/end a war, calm all feuds, set the Heart).
- **Staff limits** (`StaffLimits`, use counts in new file `config/everwyn-watch-staff-use.json`): players on `limitedStaff` may go into creative/spectator `staffCreativePerDay` (2) and teleport `staffTeleportPerDay` (2) times a day, reset at midnight server time. In game this is enforced by the new `mixin/CommandLimitMixin` on `CommandManager.execute` (covers /gamemode, /gmc-style aliases, F3+F4 which sends /gamemode, /tp, /teleport, /tphere, /tppos, /tpo, /tpall; going back to survival and /tpa are free). Every use and every blocked try goes in the app's activity log. Moderator app logins can now also use gamemode / tp to player / tp to coords / to spawn, counted against the same limits (403 when used up). API `/api/stafflimits` (staff). Admin actions `staff_limit_add`, `staff_limit_remove`, `staff_limit_settings`. App: Server tab → Staff limits.
- **Whitelist colors**: `/api/whitelist` now returns `[{name, online?, lastSeen?}]` (lastSeen = playerdata file time). App: green = on in the last 10 days, yellow = 11–15 days, red = 16+ days or never seen; sorted longest-gone first with a count of who can be removed.
- Tested: lore feud → tension → hostility → war → end/reset and save/reload off-server; command classifier; app screens on the mock server. Not tested on a real server (mixin, origins lookup, chat announcements).

## 2.6.0 — 2026-12-03 (branch `everwyn-app`)
- **Ledger fix.** Ledger 1.3.18 (1.20.1 backport, same in upstream 1.3.25) inserts unknown players with only `player_id` (`getOrCreatePlayerId`), the `players.player_name NOT NULL` constraint rejects it, and the whole action batch is lost (log: `SQLITE_CONSTRAINT_NOTNULL ... players.player_name`). Usually caused by fake players from other mods. New `mixin/LedgerQueueMixin` (@Pseudo, remap=false, require=0, `@Coerce Object`) on `ActionQueueService.addToQueue` calls `LedgerFix.onQueued`, which reads `ActionType.getSourceProfile()` by reflection and, once per UUID, has `LedgerBridge.ensurePlayer` add the missing row (INSERT OR IGNORE, id and time formats copied from an existing row) on a background thread. Ledger's retry then succeeds. Turns itself off if the Ledger API doesn't match. First mixin in the mod: `everwyn-watch.mixins.json` (required:false).
- **Suspicious activity alerts** (`Suspicious`): every 60 s reads new Ledger actions (id > lastActionId) and flags: item-remove from a container another player placed (theft), breaking ≥ `griefBlocks` (default 8) blocks another player placed within 15 min (grief), entity-kill of a mob whose NBT `Owner` isn't the killer (pet). Placer = latest `block-place` at that position before the action (uses Ledger's `actions_by_location` index). Same FTB team (reflection on `FTBTeamsAPI.api().getManager().arePlayersInSameTeam`) or `trustedPairs` ("A+B") are skipped. Alerts merge per who/victim/kind within 15 min; phone push via ntfy kind `suspicious`. Stored in `config/everwyn-watch-alerts.json` (new file). New config fields: `suspiciousAlerts`, `notifySuspicious`, `griefBlocks`, `trustedPairs` (additive, defaults on). API `/api/alerts` (staff); actions `alert_trust`, `alert_untrust`, `alerts_clear`, `alert_settings` (admin). `/api/state` has `lastAlert` for the red dot on the Server tab.
- **X-ray check** (`LedgerBridge.xray`, `/api/xray?days=`, staff, cached 5 min): per player block-breaks of diamond ore (any id ending `diamond_ore`), ancient debris, other `*_ore`, stone group and netherrack group; rate per 1,000; level 1 at ≥2× server average, 2 at ≥4× or "very few stone per diamond"; needs ≥300 stone/netherrack and ≥8 diamonds / ≥6 debris before judging.
- **Chest history**: `/api/containers?dim&x&z&radius` (containers with item-insert/remove nearby, placer, people took/put) and `/api/chest?dim&x&y&z&before` (every take/put with counts from the item NBT, placer). App: map/waypoint menu "Chests here: who took what", chest detail with "not theirs" marks, Load more; chest lines in a player's history open the chest.
- App Server tab: Alerts (Look / They share / settings / sharing list / clear) and X-ray check (7/30/90 days).
- Tested: SQL against a fake Ledger SQLite with Ledger's schema; time/id format helpers; app screens on the mock server. Not tested on a real server with Ledger.

## 2.5.0 — 2026-12-03 (branch `everwyn-app`)
- Restyled the whole app to match the new website everwynsmp.online (owner's request; replaces the old "pixel look" rule). One override block "Everwyn website theme" at the end of the `<style>` in index.html: the website's colors (--night #07060b, --plum, --gold #e3b866/#f7dc95/#a8732a), fonts (Cinzel Decorative titles, Cinzel caps labels/buttons, Alegreya Sans body), gold gradient primary buttons, framed panels, "kicker" section headings, blurred nav bars, rounded bottom sheet. Silkscreen kept only for item-slot counts and passwords (`--mc`).
- Login screen uses the website's hero picture: `web/hero.webp` (copied from the site), served at `/hero.webp` (WebServer STATIC map + image/webp type).
- manifest/theme-color → #07060b. No features removed, no data formats changed.
- Not restyled yet: `board.html` (public leaderboard page).

## 2.4.0 — 2026-12-03 (branch `everwyn-app`)
- Moderators: the `helper` role (shown as "Moderator" in the app; config value still `helper`, "mod"/"moderator" also accepted) can now only watch (map, players, inventories read-only, Ledger, crash reports), `kick` and `unwhitelist`. Removed: message, broadcast, heal, feed, clear_effects, tp_to_player, tp_coords, to_spawn, waypoint_add, waypoint_share. Moderators can see the whitelist (`/api/whitelist` is staff, not admin).
- Owner action `account_role` (`Accounts.setRole`): change a login's role without changing its password. App: Server tab → Staff logins → Change.
- Ledger player history: `/api/ledger` with `player` and `radius=0` returns everything that player did in every world (rows carry `dim`); new params `before` (id, for Load more) and `action` (e.g. block-break, block-place, item-remove, item-insert, entity-kill). App: "What they changed" now opens on Everywhere with filters Broke / Placed / Took from chests / Put in chests / Killed, Load more, and tap a row to look around that spot. Undo is only offered for an area (Ledger rollback needs a range).
- Still waiting on the owner: the link to the new Everwyn website, so the app can be restyled to match it.

## 2.3.2 — 2026-11-08 (branch `everwyn-app`)
- Bug: if `config/everwyn-watch.json` could not be read (e.g. a typo after a hand edit), `WatchConfig.load` used defaults **and saved them over the file**, wiping the owner's port (9063 → 8125), passwords and webhooks. The live server showed "dashboard running on port 8125" and the app timed out. Now the unreadable file is first copied to `everwyn-watch.json.broken-<time>` (log says so); if even the copy fails, the file is left untouched and nothing is saved.
- Note: the `SQLITE_CONSTRAINT_NOTNULL players.player_name` warnings in the server log come from Ledger 1.3.18 itself (Everwyn only reads Ledger's database).

## 2.3.1 — 2026-11-08 (branch `everwyn-app`)
- Deaths still went missing on the live server. New safety net: `ServerPlayerEvents.AFTER_RESPAWN` (alive=false). If no death was saved for that player in the last 15 minutes, `DeathVault.respawned(oldPlayer)` saves one at the death position from the copy taken at death or the 1-second backup copy (which stops updating while the player is dead), source `respawn`; also adds the map death marker and a feed event. Death screen notes when a death was saved at respawn.

## 2.3.0 — 2026-11-08 (branch `everwyn-app`)
- RPG armor ladder for the owner's RPG Level mod (config in `config/rpglevel/`, restrictions are JSON arrays of `{actions, itemIds, requirements:{"rpglevel:<skill>": level}}`). Problem: many armors weren't listed (so anyone could wear them) and levels weren't linear.
- `ArmorLadder`: groups every `ArmorItem` on the server by armor material, scores a full set (protection + toughness + 10×knockback resistance, per piece, scaled to 4 pieces), finds leather (floor) and Metallurgium (top), and assigns levels lo..hi (default 1..Defense maxLevel from skills/defense.json): "even" = equal steps between distinct strengths, "strength" = proportional. Weaker than leather → lo, stronger than Metallurgium → hi.
- `/api/armorladder` GET = preview; POST = apply (admins): zip backup `restrictions_backup_before_everwyn_ladder_<time>.zip`, removes laddered armor ids from every `equip_item` entry in all restriction files (drops entries left empty; non-armor items and other actions untouched), appends one entry per level to `restrictions/minecraft/defense.json`. Tested against a copy of the owner's uploaded rpglevel folder.
- App: Server tab → RPG armor levels (lowest/highest, Even steps / By armor strength, Preview, Apply).

## 2.2.0 — 2026-11-08 (branch `everwyn-app`)
- Achievements: `Achievements` + `/api/achievements?player=` (all advancements with a display, grouped by root tab; done, date, progress %, frame; secret ones hidden until done). Online: live tracker; offline: world/advancements/<uuid>.json. App: Achievements button on the player panel and offline profile; tabs, gold/gray icon grid, tap for details.
- Inventory editor: action `inv_give_to` (from ref → a player's inventory wherever it fits; online uses offerOrDrop, offline the first free main slot) for **Send to me**; **My inventory** tab. The owner's Minecraft name is asked once and kept on the phone (`localStorage ew_mcname`).

## 2.1.0 — 2026-11-08 (branch `everwyn-app`)
- "mob wave go" in chat: `Challenges.randomWave(player)` builds a challenge 5 blocks from the player (radius 18, so it starts right away): 5–10 waves, 1–3 random hostile mob types per wave (any `allowedMob`, minus bosses/flyers/annoying ones and ids containing "boss"), counts growing per wave, level 1→5 across the waves; time limit 5 + 2×waves minutes; random loot from common/rare/epic vanilla pools scaled by wave count.
- Mob levels: wave entries may carry `level` 1–5 (kept by `cleanWaves`); spawned mobs get a visible "Lv N" name, armor by level (no drops) and Speed/Strength/Resistance/Health Boost/Fire Resistance.
- Max waves per challenge raised from 5 to 10 (the app's builder still offers 5).
- Config: `chatMobWaves` (default true), `chatMobWaveCooldownMin` (default 10). One random wave per player at a time.

## 2.0.1 — 2026-11-08 (branch `everwyn-app`)
- Everwyn SMP logo (owner's artwork, `web/logo.png`) on the login screen and in the header; new app icons (icon-192/512, apple-touch-icon) with the logo on a forest-green tile with gold border. `/logo.png` served as a static file.

## 2.0.0 — 2026-11-08 (branch `everwyn-app`, based on 1.14.0) — renamed "Everwyn App"
- Rebrand: app title, login, manifest and mod display name are "Everwyn App". Mod id, config/data names (`everwyn-watch`) unchanged on purpose.
- Fantasy theme layered at the end of the page's CSS: forest green, gold trim, vine borders (inline SVG), Cinzel Decorative title (Google Fonts), gold buttons/chips, leaf corner on cards. Features and layout unchanged.
- Inventory editor restyled like a Minecraft inventory with a resource-pack look: dark slate slots, gold-trimmed panels, parchment player card showing the player's own skin from the front (`drawSkinFront`, 64x64 and legacy 64x32 skins, outer layer), trinkets row.
- Real mob models in 3D (`MOB_MODELS`, `rbMobModel`, `rbMcBox`): Minecraft's own cuboid sizes/UVs/pivots for zombie, husk, drowned, skeleton, stray, wither skeleton, creeper, cow, mooshroom, pig, sheep (+ wool layer), chicken; textures from `/api/asset` (minecraft/textures/entity/...). Legs swing, heads turn. Others stay boxes.
- Known: in the headless software renderer used for testing, thin brown "spikes" appeared on flat grass in tabletop view; geometry checks found no bad triangles, so it is probably a software-renderer artifact. Check on a real phone.

## 1.14.0 — 2026-11-08 (branch `everwyn-inventory`, based on 1.13.0)
- `InventoryEditor`: actions `inv_move` (from/to refs: `{kind:"player", name, part:"main"|"ender"|"trinket", slot|key}`, `{kind:"block", dim,x,y,z, slot}`, `{kind:"death", id, slot}` copy-only; count 0 = whole stack; stacks merge, otherwise swap) and `inv_delete`. Online players change live (screens synced); offline players' main/armor/offhand/ender are edited in their playerdata file (backup `_old` written first). Trinket slots via the Trinkets API by reflection (no hard dependency; online only).
- `/api/container?dim&x&y&z`: chest (double chests combined), barrel or any block-entity inventory; searches up to 12 blocks up/down for one (the 2D map doesn't know heights) and returns its real `y`.
- `/api/inventory` and death details now include `trinkets` and, for shulker boxes / bundles / backpacks, the `inside` items (any list of item compounds in the item's NBT, 3 levels deep).
- `DeathVault`: snapshots (and the 1-second backup) save trinkets; restore puts them back into their slots (or gives them if the slot is gone); trinkets appear in the death item list from slot 1000.
- App: Minecraft-style inventory editor (player panel → Open inventory, offline profile → Open inventory, death → Open next to their inventory, map hold → Open the chest/container here), tabs Ender chest / Another player / Their deaths, hold bar (Half, Just 1, What's inside, Delete, Cancel).

## 1.13.0 — 2026-11-08 (branch `everwyn-spawn-ledger`, based on 1.12.0)
- Spawn mobs: `Spawner`, `/api/spawnables` (every summonable living mob, vanilla + modded, with tame/baby flags; bosses left out), action `spawn_mob` (dim, x, y, z, type, count 1–20, owner, name, baby; spot must be loaded). App: map hold menu → Spawn a mob here; player panel → Spawn a mob / pet (next to them, owner pre-filled).
- Tame: spawned tameables (TameableEntity, horses/llamas) can be tamed for a player; action `tame_entity` tames a mob on the map or gives a pet to someone else. `/api/mobs` now marks `tamable` and pets' `owner`.
- Fix: Ledger lookups showed "Server error". `LedgerBridge` now finds a custom database location in config/ledger.toml, opens Ledger's WAL database read-only and falls back to a normal (still read-only use) connection, and reports any failure (including driver/native errors) as a readable message in the app plus a warning in the server log.

## 1.12.0 — 2026-11-07 (branch `everwyn-follow-cam`, based on 1.11.0)
- Follow camera in 3D (both modes): picking a player locks an orbit camera on them (smooth live position). Follow bar: Behind / Front / Side / Top / Free, −/+ distance, ✕ stop. One-finger drag orbits, pinch zooms, twist turns. Moving in Free cam (joystick/WASD) or panning in Tabletop stops following; Free cam continues from the follow camera's spot.
- Underground: Free cam no longer stops at the ground (only at y −80). When the camera, or the followed player, is more than 3 blocks under the surface, real-block chunks are drawn as a band around that height (−36…+20, steps of 8) instead of the surface, the simple far terrain is hidden and the sky goes dark. Rock between the camera and the player is see-through (back faces).
- Schematic placer: `SchematicPlacer`, `/api/schematic` (POST upload of a .nbt structure, max 8 MB and 200,000 blocks of space; GET status), actions `schematic_place` (dim, x, y, z, rot 0/90/180/270; refuses if any chunk in the area isn't loaded) and `schematic_undo` (last 3 placements, restores blocks and block-entity data). App: map hold menu → Place schematic here / Undo last schematic. Admins only.

## 1.11.0 — 2026-11-07 (branch `everwyn-crash-reports`, based on 1.10.0)
Crash reports from players' modpacks.
- New subproject `crash-reporter/` (Everwyn Crash Reporter 1.0.0): a client-only Fabric mod with no Minecraft code (needs only Fabric Loader, `preLaunch` entrypoint). Sends new `crash-reports/crash-*.txt` from a shutdown hook when the game crashes; on the next launch sends anything unsent: crash reports, `hs_err_pid*.log` (Java crashes) and archived `logs/*.log.gz` that show a failed start (incompatible mods, mixin errors…). Settings in `config/everwyn-crash-reporter.properties` (enabled, url, key, pack); sent files remembered in `config/everwyn-crash-reporter-sent.txt`; first run only sends the last 3 days; max 3 MB per report (end of file kept).
- Server: `POST /crash` (needs `X-Crash-Key` = new config `crashKey`, generated automatically; not the app password; 20 per hour per address; 4 MB max), `CrashReports` stores them in `config/everwyn-watch-crashes/` (last 300) with a summary: description, root cause, Fabric's incompatible-mods lines, the non-Minecraft packages in the stack trace, and known graphics-driver files for Java crashes. The server's own `crash-reports/` (last 14 days) are imported at start. Feed event, ntfy (`notifyCrash`) and Discord alert.
- `/crash-reporter.jar` (the reporter is packed inside the server jar by the build), `/api/crashes`, `/api/crash?id=`, actions `crash_delete`, `crash_new_key`, `crash_notify`.
- App: Server tab › Crash reports, with a setup card (download, config file to copy, new key, alert toggle) and the full report view (copy, save, delete).
- Build: `settings.gradle` includes `crash-reporter`; root `processResources` packs its jar; the workflow also uploads `everwyn-crash-reporter.jar`.

## 1.10.0 — 2026-11-07 (branch `everwyn-real-blocks`, based on 1.9.3)
Real blocks in the 3D view ("look at the world like a god"):
- Server: `ChunkExport` + `/api/chunk` (every block of a chunk, palette + base64 indexes, gzipped, plus surface biome per 4x4 column with temperature/downfall/colors). Loaded chunks: sections copied on the server thread, encoded on a web thread; others read from region files. Never loads chunks; 40 chunk reads/s max, short cache.
- Server: `/api/asset?p=<ns>/(blockstates|models|textures)/...` serves vanilla + mod assets from the same sources as the item icons (`IconRenderer.asset`).
- Server: `Live` + `/api/live` (players with pose, sneaking, swimming, sleeping, elytra, arm swing, slim arms; mobs near the view with size and spawn-egg colors). `/skin?u=` serves the whole skin (`Faces.skin`), and slim-arm skins are remembered.
- App: block models resolved in the browser (blockstates variants/multipart, parents, element rotation, face UV/rotation, cullface, tint), texture atlas, Minecraft face shading + ambient occlusion, water/lava, biome tints, glass/leaves culling. Chunks within 5 of the view in full detail; height map elsewhere, with a shader mask hiding it under real chunks.
- App: player models with skins and outer layer (walk, sneak, swim, elytra, sleep, arm swing), mobs as boxes, smoothed between 5 updates/s. Players above the slice are hidden (names stay).
- App: **See inside** slider (and ▲/▼) slices the world at a height to look into builds and caves; the Nether is sliced under the roof automatically. **Real/Simple** button.
- Known limits: blocks Minecraft draws with code (signs, banners, skulls, chests, beds) are missing or plain stand-in shapes; no block lighting (caves are fully lit); mobs are boxes, not their real models; animated textures show their first frame.

## 1.9.3 — 2026-11-06 (branch `everwyn-1.9.2`)
Fix: deaths sometimes missing from the Deaths tab, so items couldn't be given back.
- Cause: a death was only saved if the inventory copy taken in Fabric's `ALLOW_DEATH` event existed; if another mod's handler ran first (emptying or cancelling), or the death skipped that event, the death was silently dropped. The death handler also updated the map marker and challenges before saving, so an error there could stop the save.
- The inventory copy now runs in an early event phase (before other mods), and a copy of every online player's inventory is kept in memory, refreshed every second. If the copy from the moment of death is missing or empty, the one from up to a second before is used. A death is now always recorded (marked when items couldn't be copied), the vault is saved first, and each step has its own error handling. Copies older than 10 s (left from a totem save) are ignored.
- Every death is written to the server log ("Everwyn Watch saved X's death: N item stacks …").
- Deaths tab shows a note when items came from the backup copy or couldn't be copied. Death records gain a `source` field (`death` / `backup` / `none`); old records still load.

## 1.9.2 — 2026-11-06 (branch `everwyn-1.9.2`, not yet on main)
Prepared in ChatGPT (imported unchanged as commit "Import the 1.9.2 source…"), then reviewed, fixed and built in Claude.
- **Clear all hostile mobs** (Server tab, admins): removes unnamed, non-persistent, non-challenge hostile mobs from loaded chunks in every dimension. Never loads chunks.
- **Automatic mob protection** (`MobGuard`, Server tab, admins): every 200 ticks trims excess hostiles in loaded chunks, farthest from players first. Defaults: 16 per chunk, 200 per dimension, never within 48 blocks of a player, at most 25 removed per scan. Named, persistent, challenge, riding/ridden mobs are kept. After 60 s below the emergency TPS (default 14) the limits drop to 75% until TPS recovers (one ntfy/Discord alert per 30 min).
- **Whitelist** list with **Unwhitelist** button (admins, with confirmation; does not kick or ban).
- **Typed item quantities** with − / + buttons in the care package / give items builder.
- **Upload mod JAR** (owner only): one Fabric server mod, max 50 MB, checks `fabric.mod.json`, refuses client-only mods and Everwyn Watch itself, backs up older JARs with the same mod id to `everwyn-mod-backups/`, saves it as `mods/ew-upload-<modid>.jar`. Takes effect after a restart; compatibility is not checked.
- **Restart server** (owner only): 10-second in-game countdown, then a clean stop. **Off by default**: it only works after `"hostRestartsOnStop": true` is set in `config/everwyn-watch.json`, which should only be done once BisectHosting is confirmed to start the server again after a normal stop.
- New config fields (added with defaults; old configs keep working): `mobGuardEnabled`, `mobGuardPerChunk`, `mobGuardPerDimension`, `mobGuardPlayerDistance`, `mobGuardMaxRemovedPerScan`, `mobGuardEmergencyTps`, `hostRestartsOnStop`.
- New endpoints: `/api/mob-guard`, `/api/whitelist`, `/api/mod-upload` (POST), `/api/restart` (GET status / POST start). New actions: `mob_guard_settings`, `clear_all_hostiles`, `unwhitelist`.
- Fixes made during review: `clearAllHostiles` and `MobGuard` called entity methods on the `Monster` interface (would not compile) — now use `MobEntity` filtered to hostiles, like the existing `clearHostiles`; the shared number popup had been limited to 0–9999 which broke negative/large teleport and waypoint coordinates — the − / + stepper now only applies to quantity fields; mob protection box could get stuck "loading" for non-admins; Unwhitelist button text was cut off; unwhitelist used `Whitelist.contains()`, which is protected in 1.20.1 (compile error) — now uses `PlayerManager.isWhitelisted()`.

## 1.9.0 — 2026-11-05 (branch `claude/funny-feynman-ifcll1`, not yet on main)
- `3167fd7` **Map: Tabletop 3D and Free cam views of the real terrain.** Map tiles now also store top-block heights (saved as `<x>_<z>.heights` next to each tile PNG); new `/api/heights`; `/api/tile` serves the cached image even while rate-limited; web app gains Map / Tabletop 3D / Free cam modes (three.js 0.160.0 loaded on demand). README updated. Version 1.8.0 → 1.9.0.

## 2026-11-05
- `e587b39` Modpack installer card in the app (Server tab).
- `ea5a904` Modpack installer on the server: install a CurseForge export zip (downloads mods, skips client-only, backs up old mods, undo).

## 2026-11-04
- `7f8a6be` Mobs on the map in spawn egg colors, with filters and remove.
- `37f2f8a` Publish the leaderboard to GitHub Pages every 15 minutes for embedding.
- `0988351` Fix black map (restore tile endpoint), add map diagnostics, voice listening via Simple Voice Chat; **drop screen spectating** (decision).
- `6689045` Spectate: client screen sender, server relay, Simple Voice Chat listening (later removed except voice).
- `a907a05` Show the owner as "Everwyn God" in game and in the app (renameable).
- `e5674e4` Fix Xaero [Add] (dash dimension format); pick which death items to give back.
- `b673ce0` Draw the whole explored world from the save files, not just loaded chunks.
- `9b8adbc` App: Server tab, leaderboard + public page, Ledger panel, trails, offline profiles, schedules, helper logins, Discord settings.
- `df52d6f` Wire new features into startup and ticks.
- `8393182` Server: helper logins, audit log, Ledger, trails, lag monitor, leaderboards, schedules, offline inventories, Discord.
- `dab098a` App: faces, real icons everywhere, new player actions, bans, world controls, Deaths tab, notification settings.
- `bc47410` Server: item icons, player faces, more admin tools, death vault, push notifications.
- `c1f0738` Care package and mob wave builder in the app.
- `883ea86` Fix spawn call for 1.20.1.
- `74ddd03` Care packages and mob wave challenges (server).
- `d860a38` Save map tiles to disk; open the map at world spawn.
- `e4bc914` Publish the built jar as a release download.
- `ef515c9` Initial: server dashboard mod with phone web app.

## Decisions on record
- Screen spectating dropped (0988351); voice listening kept.
- 3D terrain built from the existing map tiles + heights instead of full chunk data (smallest change, phone-friendly). Full-block 3D was proposed as a follow-up; **user has not decided** (see NEXT_STEPS).
- three.js is loaded from a CDN only when 3D is opened (the app already used Google Fonts from the internet).

## Not Everwyn Watch (for reference only)
`main` also contains 8 commits (2026-11-05/06) for the separate Warehouse Showdown / "Clocked In" game in `warehouse-showdown/`, and small workflow edits that publish it on the Pages site at `/clocked-in/` and make the jar build ignore `warehouse-showdown/**`.
