# Creator Hub

One app to post to all your accounts and see everything in one place. It's a web app you open on your phone and add to your home screen.

**Open it:** `https://tjwavyasf.github.io/everwyn-watch/creator-hub/` (after this branch is merged into `main`, the Pages workflow publishes it).

It opens with **sample data**, so you can try every screen before connecting anything.

## What it does

| Screen | What you get |
|---|---|
| **Overview** | Subscribers and followers for every account (with growth over 7, 28 or 90 days), views per day, your **best and worst video**, what the best one did differently, the **next best time to post** with a countdown, and the latest comments |
| **Post** | Pick one video, write one caption, then tap Post. It uploads straight to YouTube, your Facebook Page and Instagram (as a Reel). TikTok and X get a one-tap share with the video ready and the caption copied. You can schedule it, or tap "Use next best time" |
| **Videos** | Every post scored against your usual one (e.g. "3.2× your usual views"). Tap a YouTube video to see the **audience retention graph** with the **exact second people dropped off**, the moment people rewatched, when half your viewers had gone, and a "Watch this moment" link |
| **Comments** | Comments from every account in one inbox, with filters for "Needs reply" and "Questions". Reply from right there |
| **When to post** | A heatmap of every hour of the week plus your top 3 slots. It's built from **your** past posts, **other creators in your niche** (what they post, when, and how well it does for their size), how crowded each hour is, and when your Instagram followers are online. Niche data updates itself every 12 hours |
| **Accounts** | Connect accounts and set your niche keywords and similar creators |

## Connecting your accounts

Everything runs in your browser. Your logins stay on your phone, and there's no server to pay for. Each platform needs a free "developer app" so it lets this page in. The Accounts tab walks you through it step by step. In short:

1. **YouTube:** make a Google Cloud project, turn on *YouTube Data API v3* and *YouTube Analytics API*, add yourself as a test user, then create a *Web application* client with `https://tjwavyasf.github.io` as an authorized JavaScript origin. Paste the Client ID in the app.
2. **Facebook & Instagram:** switch Instagram to a Professional account linked to a Facebook Page. Create a Business app at developers.facebook.com, add Facebook Login for Business and Instagram, and allow the `tjwavyasf.github.io` domain. Paste the App ID in the app. Leave it in Development mode, since as the owner you can use it on your own accounts.
3. **Your niche:** in Accounts, add up to 3 search keywords for your kind of video and a few similar creators' YouTube handles.

## What each platform allows

| | Post | Followers | Views / stats | Comments + reply | Drop-off graph |
|---|---|---|---|---|---|
| YouTube | ✅ video, can schedule | ✅ + history | ✅ watch time, % watched | ✅ | ✅ |
| Instagram | ✅ Reels (photos via Share) | ✅ + history | ✅ views, reach, saves, avg watch time | ✅ | ❌ not offered by Instagram |
| Facebook Page | ✅ video, photo, text, can schedule | ✅ | ✅ where Meta provides it | ✅ | ❌ |
| TikTok | Share button | ❌ | ❌ | ❌ | ❌ |
| X | Share button | ❌ | ❌ | ❌ | ❌ |

**Why TikTok and X are share-only:** TikTok only lets apps post or read stats after a business review of an app with its own server. X charges for API access and blocks browser apps. Both could be added later with a small server and approved developer accounts.

## Limits worth knowing

- **YouTube quota:** Google gives each project 10,000 units a day. A full refresh uses about 10, a niche scan about 300, and a video upload about 1,600, so roughly 5 uploads a day.
- **Google sign-in lasts 1 hour.** After that the app signs you in again quietly, or asks you to tap Connect.
- **Facebook video uploads** over 1 GB need to be posted in the Facebook app.
- **"Best time"** is a smart guess from the data available, not a guarantee. The more you post, the better it fits *your* audience.
