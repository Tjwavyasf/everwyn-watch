# Fugg Pulls

A Fuggler trading-card game with 10 free pulls every hour, a prize wheel, a crate shop and a real-life ownership checklist. Open `index.html` in a browser.

## Duplicates

You can pull the same Fuggler more than once. Each duplicate gives a choice:

- **Sell**: the copy is removed and you earn pull progress. Every full 100% bar becomes a bonus pull.
- **Keep**: you keep the copy and earn ⭐ Fugg Points. Points buy pulls in the shop (100 ⭐ = 1 pull).

| Rarity | Sell | Keep |
|---|---|---|
| Junk / Inferior | 10% of a pull | 5 ⭐ |
| Common | 15% | 8 ⭐ |
| Uncommon | 25% | 12 ⭐ |
| Rare | 40% | 20 ⭐ |
| Very Rare | 75% | 35 ⭐ |
| Epic | 1.5 pulls | 70 ⭐ |
| Legendary | 3 pulls | 140 ⭐ |
| Mythic | 8 pulls | 400 ⭐ |

A duplicate you don't decide on is kept automatically when you pull again. Extra copies can also be sold later from a card's details or with "Sell all extra copies".

## Where the data comes from

- **Characters, series, variants and photos:** the official collection page, https://fuggler.com/pages/collection. Every character card on that page carries `data-character-id`, `-name`, `-series` and `-image-url`, and the app reads those.
- **Prices:** the official store feed, https://fuggler.com/products.json. Rarity comes only from price.
- `index.html` holds a copy of the collection page so the app still works offline. On every launch, and from **Check for new Fugglers**, the app downloads the live page (the site allows this with `Access-Control-Allow-Origin: *`). New Fugglers then show up without rebuilding the app.
- Photos are loaded from fuggler.com's CDN when the app runs. No copies are stored in this repository.

## Rules the app enforces

- A character only goes into the pull pool once its official photo has loaded in your browser. A pull is only revealed after the photo is ready. If no photo can load, for example when you're offline, the pull is given back.
- "I Own This Fuggler" (real-life ownership) is saved separately from in-game discoveries.

## When Fuggler releases a new series

It appears automatically, priced by its format (keyring, Baby, Bigg, 9"). To give it its exact store price, add a line for it to `SERIES_META` in `index.html` with the store product title.

## Image rights

fuggler.com's Terms of Service §7 says site images "may not be copied, reproduced, or used without permission". Keep this app private until you have written permission from the brand owner (Libertas Brands).

## Fugg Wheel

5 free spins every hour (extra spins cost 50 ⭐). Prizes and chances: +1 pull 25%, +2 pulls 18%, 30 coins 13%, 50 ⭐ 11%, spin again 9%, +3 spins 8%, 2× (doubles your next prize, stacks) 8%, +5 pulls 6%, 20× (+20 spins) 2%.

## Leaderboard

The Board tab ranks friends by different Fugglers discovered, then by total pulls. It only works on the hosted site: the site's `_worker.js` serves `/api/board` and stores scores in a Cloudflare KV namespace bound as `BOARD`. A player is keyed by a hash of their Cloudflare Access login, so emails are never stored or shown. Scores are sent by each player's browser, so they rely on trust between friends.
