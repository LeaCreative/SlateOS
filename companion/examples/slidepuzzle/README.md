# Slide Puzzle (Medium 4×4)

JS sub-app port of the local SlidePuzzle project's Medium band on a 4×4 board
with **SIMULTANEOUS** goal mode (all movers on matching goal cells at once).

This is **not** a classic 15-puzzle. Swipes slide every unlocked mover until
blocked; taps actuate extended retractors. Scoring is turns only.

## Controls

| Input | Action |
|---|---|
| Swipe (any direction) | Slide all movers that direction |
| Tap raised (extended) retractor | Actuate that group |
| Undo / Reset / Next | Footer buttons |
| Side button (BACK) | Leave to the watch face |

Left swipe is **not** host BACK for this app (`swipeBack: false` in the
manifest). Other sub-apps still use left-swipe to go back.

## Levels

Three layouts are pre-baked offline (`tools/bake_slidepuzzle_medium4.js`) via
forward BFS goal derivation (same solvability argument as the Android game).
Optimal depths are 14 / 13 / 14. Runtime JS never generates or searches.

## Rebuild levels

```powershell
node tools/bake_slidepuzzle_collect3.js
node tools/verify_slidepuzzle_levels.js
```

Then copy compact fields from `tools/_levels.json` into `LEVELS` in `main.js`.
