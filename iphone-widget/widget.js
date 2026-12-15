// Everwyn SMP: who is on the server now, and this week's top players by playtime.
// Data: the app's public leaderboard (needs "Let anyone see the leaderboard" on in the app).
const BOARD = "https://app.everwynsmp.online/board.json", APP = "https://app.everwynsmp.online/";
const FULL = { maxWidth: "infinity", maxHeight: "infinity" };
const LEFT = { textAlign: "leading", maxWidth: "infinity", frameAlign: "leading" };
const system = ({ ground = { light: "#FFFFFF", dark: "#1F1F1F" }, well = { light: "#F4F4F4", dark: "#2C2C2C" }, ink = { light: "#1A1A1A", dark: "#EFEFEF" }, gray = { light: "#1A1A1AB3", dark: "#EFEFEFB3" }, accent = ink, muted = { light: "#1A1A1A9E", dark: "#EFEFEF8C" } } = {}) => {
  const t = (s, font, weight, o = {}) => Text(String(s), { font, weight, color: ink, lineLimit: 1, ...o });
  return { ground, well, ink, gray, accent, muted, t, second: (s, font = 15, o = {}) => t(s, font, "regular", { color: gray, ...o }),
    round: (icon, label, action, args, o = {}) => Button({ action, args }, Icon(icon, { label, font: 17, color: gray, width: 32, height: 32, ...o })),
    root: { containerBackground: { linear: [ground, ground] }, tint: accent, color: ink, lineGap: 3, padding: 4, ...FULL } }; };
const { well, accent, muted, t, second, round, root } = system({ ground: { light: "#1A1224", dark: "#140E1C" }, well: { light: "#2C1F3D", dark: "#251A32" }, ink: "#F3EBDC", gray: "#F3EBDCB3", accent: "#E3B866", muted: "#F3EBDC8C" });
const SIGN_INK = "#26170A", SIGN_GRAY = "#26170AC0";

const hours = ticks => { const m = Math.floor((ticks || 0) / 1200); return m >= 60 ? Math.floor(m / 60) + "h " + (m % 60) + "m" : m + "m"; };
const num = (v, locale) => new Intl.NumberFormat(locale, { notation: v >= 10000 ? "compact" : "standard", maximumFractionDigits: 1 }).format(v);

widget = {
  layout: 2,
  initialState: { players: [], at: null },
  refreshMinutes: 15,
  async load(ctx) {
    const r = await fetch(BOARD);
    if (!r.ok) throw new Error("HTTP " + r.status + " for leaderboard: " + (await r.text()).slice(0, 200));
    const d = await r.json();
    if (!d || !Array.isArray(d.players)) throw new Error("Leaderboard has no players list");
    ctx.state.players = d.players.filter(p => p && p.name).map(p => ({ n: String(p.name), u: String(p.uuid || ""), on: !!p.online,
      w: (p.week && p.week.playtime) || 0, k: (p.week && p.week.mobKills) || 0 }));
    ctx.state.at = ctx.now;
  },
  actions: { async refresh(ctx) { await widget.load(ctx); } },
  leftOut: { small: ["refresh"] },
  lockScreen: {
    circular: ctx => { const s = info(ctx); return VStack({ spacing: 0 }, Icon("users", { font: 17, label: "Players online" }), Text(s.ready ? String(s.online.length) : "–", { font: 20, weight: "bold", lineLimit: 1, minScale: 0.6 })); },
    rectangular: ctx => { const s = info(ctx); return VStack({ align: "leading", spacing: 0, maxWidth: "infinity", frameAlign: "leading" },
      Text("Everwyn SMP", { font: 15, weight: "semibold", lineLimit: 1 }),
      Text(s.ready ? s.online.length + " online" : "Checking server", { font: 15, lineLimit: 1, minScale: 0.6 }),
      Text(s.online.length ? s.online.map(p => p.n).join(", ") : s.top[0] ? "Top: " + s.top[0].n : "Nobody on now", { font: 15, color: "secondary", lineLimit: 1 })); },
    inline: ctx => { const s = info(ctx); return Text(s.ready ? "Everwyn: " + s.online.length + " online" : "Everwyn SMP"); },
  },
  render(ctx) {
    const f = ctx.family, W = ctx.width, H = ctx.height, s = info(ctx), n = s.online.length;
    const base = { ...root, spacing: 0, align: "leading" };
    const hero = s.ready ? String(n) : "–";
    const names = n ? s.online.map(p => p.n).join(", ") : s.ready ? "Nobody on now" : "Checking the server";
    const short = n === 0 ? (s.ready ? "Everwyn SMP" : "Loading") : n === 1 ? s.online[0].n : s.online[0].n + " +" + (n - 1);
    // The motif: a gold sign, like a gate sign of the realm, holds the count of players online.
    const sign = (w, h, wide) => ZStack({ align: "topLeading", width: w, height: h },
      RoundedRectangle({ radius: "concentric", fill: accent, width: w, height: h }),
      wide
        ? HStack({ align: "top", spacing: 12, padding: 12, width: w, height: h, frameAlign: "topLeading" },
            VStack({ align: "leading", spacing: 2, width: 110 },
              Text("Online now", { font: 15, color: SIGN_GRAY, lineLimit: 1 }),
              Text(hero, { font: 48, weight: "bold", color: SIGN_INK, lineLimit: 1, contentTransition: "numericText", accentable: true })),
            VStack({ align: "leading", spacing: 8, maxWidth: "infinity", frameAlign: "topLeading" },
              HStack({ spacing: 6 }, Icon("crown", { font: 17, style: "fill", color: SIGN_INK }), Text("Everwyn SMP", { font: 15, weight: "semibold", color: SIGN_INK, lineLimit: 1 })),
              Text(names, { font: 15, color: SIGN_INK, lineLimit: 2, ...LEFT })))
        : VStack({ align: "leading", spacing: 2, padding: 12, width: w, height: h, frameAlign: "topLeading" },
            Text("Online now", { font: 15, color: SIGN_GRAY, lineLimit: 1 }),
            Text(hero, { font: 34, weight: "bold", color: SIGN_INK, lineLimit: 1, contentTransition: "numericText", accentable: true }),
            h > 100 ? Text(short, { font: 15, weight: "semibold", color: SIGN_INK, lineLimit: 1, minScale: 0.7, ...LEFT, padding: { top: 4 } }) : null));
    const again = round("arrow-clockwise", "Refresh", "refresh", {}, { frameAlign: "trailing" });
    const face = (p, d) => p.u ? Image(APP + "face?u=" + p.u, { mode: "fill", width: d, height: d, cornerRadius: 4, label: p.n }) : RoundedRectangle({ radius: 4, fill: well, width: d, height: d });
    const dot = p => Circle({ fill: accent, width: 8, height: 8, hidden: !p.on, label: p.on ? "Online" : "Offline" });
    const row = (p, i, rh, two) => HStack({ spacing: 10, height: rh, maxWidth: "infinity" },
      t(String(i + 1), 15, "semibold", { color: i === 0 ? accent : muted, width: 18, monospacedDigit: true }),
      face(p, two ? 28 : 24),
      two
        ? VStack({ align: "leading", spacing: 8, maxWidth: "infinity" }, t(p.n, 15, "semibold", LEFT), second(hours(p.w) + (p.on ? " · online" : ""), 15, LEFT))
        : t(p.n, 15, "semibold", LEFT),
      two ? null : t(hours(p.w), 15, "regular", { monospacedDigit: true, fixedSize: true }),
      two ? null : dot(p));
    const empty = VStack({ spacing: 6, ...FULL }, Icon("crown", { font: 28, style: "duotone", color: accent, fill: well }), second(s.ready ? "No playtime yet this week" : "Loading players", 15, { textAlign: "center" }));
    const board = (rh, two, title) => s.top.length
      ? ZStack({ align: "topTrailing", ...FULL }, List({ id: "top", spacing: 0 }, Header({ height: 32, padding: { trailing: 32 } }, t(title, 17, "semibold", { minScale: 0.8, ...LEFT })), s.top.map((p, i) => row(p, i, rh, two))), again)
      : ZStack({ align: "topTrailing", ...FULL }, empty, again);

    if (f === "small") return VStack({ ...base, spacing: 8 },
      sign(W - 40, 86, false),
      t(short, 15, "semibold", { minScale: 0.7, ...LEFT }),
      Spacer({ minLength: 0 }));
    if (f === "medium") return HStack({ ...base, spacing: 16, align: "top" },
      sign(120, H - 40, false),
      board((H - 68) / 2, true, "This week"));
    // Large and extra large: the sign on top, the week in numbers, then the top players. Extra large adds their hours as bars.
    const xl = f === "extraLarge", signH = 104, statH = 56, chartH = xl ? 136 : 0;
    const listH = H - 40 - signH - 16 - statH - 16 - chartH, per = Math.max(1, Math.min(8, Math.floor((listH - 34) / 34))), rh = (listH - 34) / per;
    const totals = [["Players", num(s.players.length, ctx.locale)], ["Played", hours(s.players.reduce((a, p) => a + p.w, 0))], ["Kills", num(s.players.reduce((a, p) => a + p.k, 0), ctx.locale)]];
    const statRow = HStack({ spacing: 8, height: statH, maxWidth: "infinity" }, totals.map(([l, v]) =>
      VStack({ align: "leading", spacing: 2, height: statH, maxWidth: "infinity", padding: { horizontal: 12 }, background: well, cornerRadius: 16 },
        second(l, 13, LEFT), t(v, 15, "bold", { ...LEFT, contentTransition: "numericText" }))));
    const chart = VStack({ align: "leading", spacing: 4, height: chartH - 16, maxWidth: "infinity" },
      second("Hours this week", 13),
      s.top.length ? Chart({ type: "bar", data: s.top.map(p => ({ x: p.n, y: Math.round(p.w / 7200) / 10 })), color: accent, barRadius: 4, yAxis: false, highlight: 0, label: "Hours this week by player", maxWidth: "infinity", maxHeight: "infinity" })
        : second("Bars show up once someone plays", 13, { ...FULL, frameAlign: "center" }));
    return VStack(base,
      sign(W - 40, signH, true),
      VStack({ height: statH + 16, padding: { top: 16 }, maxWidth: "infinity" }, statRow),
      xl ? VStack({ height: chartH, padding: { top: 16 }, maxWidth: "infinity" }, chart) : null,
      VStack({ height: listH + 16, maxWidth: "infinity", padding: { top: 16 } }, board(rh, false, "Top this week")));
  },
};

function info(ctx) {
  const players = ctx.state.players || [];
  return { players, ready: ctx.state.at != null,
    online: players.filter(p => p.on).sort((a, b) => a.n.localeCompare(b.n)),
    top: players.filter(p => p.w > 0).sort((a, b) => b.w - a.w).slice(0, 8) };
}
