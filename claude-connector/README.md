# Everwyn App connector for Claude

Lets Claude (claude.ai, the Claude phone app or desktop app) see and control the Everwyn SMP server through the Everwyn App. You can ask things like "who's online?", "teleport Walker to spawn", "give Jumper 10 diamonds" or "drop a care package at the Iron Crown".

It is a small free program (`worker.js`) that runs on Cloudflare. Claude talks to it, and it talks to your app like the phone app does, using its own staff login. **Nothing on the Minecraft server changes and the server never needs a restart.** Everything Claude does shows in the app's audit log under that login's name.

## Before you start
The app needs its secure address (https), for example `https://app.everwynsmp.online`. See "Give the app a secure address" at the end of this file.

## 1. Make a login for Claude (in the app)
Server tab → Staff logins → add a login:
- Name: `Claude`
- Role: **admin** to let it do most things, **helper** for only kick/teleport/gamemode/spawn, or **viewer** to only look.
- Copy the **token** it shows. You need it in step 2.

Even as admin, Claude can never kill or smite (owner only). The connector also blocks login, settings and modpack actions (the list is in `worker.js`, `DEFAULT_BLOCKED`).

## 2. Put the connector on Cloudflare (free)
1. Go to dash.cloudflare.com → **Workers & Pages** → **Create** → **Create Worker**. Name it `everwyn-claude` and click **Deploy**.
2. Click **Edit code**. Delete everything in the editor, paste in all of `worker.js`, then click **Deploy**.
3. Go back to the Worker → **Settings** → **Variables and Secrets** → **Add**:
   - `APP_URL` (Text): `https://app.everwynsmp.online` (your app's address, no `/` at the end)
   - `APP_TOKEN` (Secret): the token from step 1
   - `CONNECTOR_KEY` (Secret): make up a long password, 30 or more letters and numbers, no spaces
   - Click **Deploy** / **Save**.
4. Your connector link is:
   `https://everwyn-claude.<your-account>.workers.dev/mcp/<your CONNECTOR_KEY>`
   (the first part is shown on the Worker's page). Opening the address without `/mcp/...` should say "Everwyn connector is running."

Keep the link private: anyone with it can control the server as the Claude login.

## 3. Add it to Claude
claude.ai → **Settings** → **Connectors** → **Add custom connector**:
- Name: `Everwyn SMP`
- URL: the link from step 2.4
- Click **Add**. In a chat, turn it on with the tools button (sliders icon) if needed.

Try: "What's going on on the Everwyn server?" The first time Claude wants to do something, it asks you to allow it.

## Turning it off
- Quick: Claude → Settings → Connectors → remove it.
- Completely: in the app, delete the `Claude` login, and Claude can't do anything any more.
- To change what it may do: change the login's role in the app, or add a `BLOCKED` variable on the Worker (action names, comma separated; this replaces the default list).

## What Claude can use
- `server_status`: TPS, players and where they are, health, time, weather, waypoints, deaths, challenges, territories, bans, schedules
- `recent_activity`: chat, joins, deaths, achievements, staff actions
- `player_inventory`, `whitelist`
- `run_action`: any app action the login is allowed (messages, kick, ban/unban, heal, feed, gamemode, teleport, give items, time, weather, clear mobs, spawn mobs, care packages, mob waves, waypoints, territories, lore, story callings, schedules)

## Give the app a secure address (needed once)
Your domain `everwynsmp.online` must be on Cloudflare (free plan is fine).
1. **DNS** → Add record: type **A**, name **app**, IPv4 = the server's IP (no port), orange cloud **on** (Proxied).
2. **Rules** → **Origin Rules** → Create rule: when *Hostname equals* `app.everwynsmp.online`, then *Destination port* → *Rewrite to* the app's port (`port` in `config/everwyn-watch.json`).
3. **SSL/TLS** → Overview → **Flexible**.
4. Open https://app.everwynsmp.online. It should show the app with the padlock.
