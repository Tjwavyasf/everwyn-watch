# Fugg Pulls

A Fuggler trading-card game with 3 free pulls a day, a crate shop and a real-life ownership checklist. Open `index.html` in a browser.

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
