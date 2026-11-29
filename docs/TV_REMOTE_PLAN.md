# TV remote control — REAL requirement (not prototype-only)

User confirmation (2026-11-29): the remote-control plan being written
now (full button map per screen + first-focus rules + anticipated
problems and solutions) is a **REAL requirement for the real app**.
When the TV interface (Leanback) is added to the real app later,
remote control must work for real exactly per that plan.

## Architecture decision

Focus handling, focus memory, Back behavior, and key handling live
in a **shared layer** so the TV UI can implement the plan fully when
it lands — not scattered per screen, not inside the phone UI:

- `app/src/main/java/com/zenoplayer/app/ui/tv/TvRemote.kt`
  - `TvFocusMemory` — remembers the last focused view per screen, so
    returning to a screen restores focus where the user left it.
  - `TvKeyHandler` — central key routing: DPAD directions, OK/Enter,
    Back, media keys; each screen declares its own map on top of it.
  - `TvBackBehavior` — the Back rules per screen (close sheet first,
    then player, then screen — never an abrupt exit).

## Scope

- v1.0.0 is **phone-first**: the TV UI (Leanback) is NOT built yet.
  This file is the shared layer home only; the phone UI does not use
  it and nothing in it changes phone behavior.
- When the TV UI lands, it consumes this layer and the remote plan;
  the phone UI stays untouched.
