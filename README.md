# PackCombiner

Paper 26.3 plugin that merges the resource packs of all your plugins into **one** pack and sends that to every player
through the Minecraft port. No more one pack (and one open port) per plugin.

## What it does
1. **Finds the packs.** Every `.zip` with a `pack.mcmeta` or `assets/` in another plugin's data folder (two levels deep),
   plus `sources:` from the config, plus packs plugins register through `PackCombinerApi`.
2. **Merges them properly** (never a blind copy):
   | file | merge |
   |---|---|
   | `items/*.json` | dispatch trees merged: `select`/`range_dispatch` cases of both packs stay selectable; `hand_animation_on_swap` is false if any pack says so |
   | `models/**.json` | legacy `overrides` lists joined |
   | `lang/*.json`, `font/*.json`, `atlases/*.json`, `sounds.json`, `blockstates/*.json` | key/list unions, duplicates dropped |
   | `shaders/**.vsh/.fsh` | **block merge**: each plugin's `// ===== NAME BEGIN/END =====` hooks are lifted out and applied to the most complete copy; all of a plugin's blocks go in or none do; 26.2 (`#moj_import`) copies are dropped |
   | anything else that differs (textures, models, ...) | the pack with the lower priority number wins, the clash is listed in the report |
   | identical files | written once |
   Overlay folders that cover the target format are folded into the root, wrapper folders / `__MACOSX` / `.DS_Store` /
   `../` paths / reports and readmes are dropped. The zip is deterministic (same inputs = same sha1).
3. **Delivers one pack**, same-port (default), own port, or a URL you upload to, and drops the other plugins' pack
   packets (`ClientboundResourcePackPush/Pop`) in each player's connection. Their `PlayerResourcePackStatusEvent`s are
   replayed when the combined pack loads, so features gated on "my pack loaded" (SCP079 captions...) keep working.
4. **Watches** the source packs; a rewritten pack (e.g. `/firearms pack`) rebuilds the combined pack and re-sends it.

## Commands (`packcombiner.admin`, alias `/pcombiner`)
`/packcombiner status | sources | report | rebuild | reload | send [player]`. Details of every merge: `plugins/PackCombiner/merge-report.txt`.

## Install / update
Put `packcombiner-<version>.jar` in `plugins/` (**delete older copies**), restart. Nothing else needs changing in the other
plugins. Other plugins' own pack hosting can stay on; their pushes are held back. If PackCombiner cannot build a pack it
does **not** hold anything back.

## Limits
- Same-port delivery does not work behind Velocity/BungeeCord (use `delivery: self` or `url`).
- Packs pushed during the *configuration* phase (before join) are not intercepted; the server's own `server.properties`
  pack is untouched.
- Shaders are only merged when plugins mark their additions with the NAME BEGIN/END convention (CCTV, Intercom, Radio,
  SCP049, SCP079, ScpAccess do). Unmarked code is kept only from the most complete copy (SuperbVehicles' inline HUD survives
  because Intercom/Radio/SCP079 carry it); the report warns when a copy has lines the base lacks.
- Not verified with a real client yet: that the client accepts the combined pack, that the hooks of all HUDs work side by side.
