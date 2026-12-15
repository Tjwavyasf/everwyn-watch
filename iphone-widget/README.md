# Everwyn SMP iPhone widget

A Home Screen / Lock Screen widget for the Claude app on iPhone (iOS 26.4+), made with Claude's widget builder.
Published as a private Claude artifact; these are its source files (`widget.js`, `widget.json`).

- Shows players online now, this week's top players by playtime, and week totals.
- Reads only the public leaderboard: `https://app.everwynsmp.online/board.json`. It stops updating if
  "Let anyone see the leaderboard" is turned off in the app (Server → Logins).
- No passwords or tokens are in these files.
