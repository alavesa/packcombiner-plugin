# PackCombiner

Paper 26.3 plugin (Java 25, resource pack format **97.1**) that merges the resource packs of all your plugins into **one**
pack and delivers that single pack to every player. No more one pack, one prompt and one open port per plugin.

## What it does
1. **Takes packs in four ways** (all listed by `/packcombiner list`):
   - the `PackCombinerService` (Firearms, SuperbVehicles, SCP079, CCTV ... register their zip and announce rebuilds),
   - `sources.yml` entries: any zip or folder, also of plugins that know nothing about PackCombiner,
   - the `manual-packs/` drop-in folder (`100_base_ui.zip` = priority 100; no prefix = `manual-base-priority`) and `overrides/` (raw `assets/` that always win),
   - auto-discovery of pack zips in other plugins' data folders.
2. **Merges them properly** (never a blind copy):

   | file | merge |
   |---|---|
   | `items/*.json` | `select`/`range_dispatch`/`condition` trees merged: the cases of both packs stay selectable; `hand_animation_on_swap` is false if any pack says so |
   | `models/**.json` | legacy `overrides` lists joined |
   | `font/*.json` | `providers` joined and deduplicated; **`[FONT GLYPH COLLISION]`** when two packs claim the same codepoint |
   | `atlases/*.json`, `lang/*.json`, `blockstates/*.json` | `sources` / keys / variants+multipart unions |
   | `sounds.json` | events only one pack has are kept; a clash follows `sounds-policy` (`APPEND_SOUNDS_ARRAY` or `HIGHEST_PRIORITY_WINS`) and is listed |
   | `shaders/**.vsh/.fsh` | **block merge** (see below) |
   | `post_effect/`, `shaders/post/`, textures, models ... | distinct files kept; a clash: the higher priority wins and it is listed |
   | identical files | written once |

   Source hygiene: overlay folders that cover the target format (97.1) are folded into the root, wrapper folders are unwrapped,
   `__MACOSX` / `.DS_Store` / `../` and absolute paths / reports and readmes are dropped, and **every JSON file is syntax-checked
   before merging** (a broken file is quarantined or its whole pack skipped, per `merge-rules.yml`; the report names file and line).
3. **Validates and builds safely.** After merging: dangling references (font bitmaps/ttf/reference, item `model`s, post-effect shaders of
   custom namespaces) are reported, the size ceiling (default 245 MB; Minecraft's limit is 250) is enforced, the zip is streamed to a `.tmp`
   while its SHA-1 is computed, opened as a zip, and only then moved into `build/merged_<sha1>.zip` (atomic where the file system allows).
   `build/last_known_good.zip` is always the newest build that passed; **if a rebuild fails the server keeps serving the last good pack**, and
   after a restart it serves it before the first new build finishes. `png`/`ogg` are STORED, text is DEFLATED; the zip is deterministic.
4. **Delivers one pack**: same-port on the Minecraft port (default), or its own HTTP port, or a URL you upload to. The pack is pushed
   **on the loading screen** (`AsyncPlayerConnectionConfigureEvent`) or at join, a new build is pushed to everyone online with `replace(true)`,
   and `required: true` is enforced by disconnecting players whose client could not load it (`packcombiner.bypass` exempts).
5. **Holds back the other plugins' pack pushes** (only while a good combined pack is delivered) and replays their pack-status events, see below.
6. **Watches** the sources; a rewritten pack (e.g. `/firearms pack`) rebuilds the combined pack (debounced, so several plugins finishing together cause one build).

## Decisions worth knowing
- **Priority: HIGHER number wins** (and is applied last). Ties: alphabetical by id. Defaults: facility 100, cctv 200, scp079 300, superbvehicles 400, firearms 500, manual 600+, overrides 1000. (0.1.0 used "lower wins"; a 0.1.0 `config.yml` is saved as `config.yml.0.1.bak`.)
- **Shaders are block-merged, not text-concatenated and not "first wins".** Minecraft runs ONE copy of a core shader, and CCTV, Intercom, Radio, SCP049, SCP079 and ScpAccess all patch `core/text` with marked blocks (`// ===== NAME BEGIN =====` ... `END`). "Highest priority wins" would silently switch off every other plugin's HUD or captions (the real packs prove it). `BLOCK_MERGE` lifts each plugin's blocks out and applies them to the most complete copy (SuperbVehicles' unmarked inline HUD survives because other packs carry it); a plugin's blocks go in all together or not at all. `shader-policy: PRIORITY` and per-path `shader-pins` are available; every non-merge conflict is a loud `[SHADER CONFLICT]`.
- **`pack.mcmeta`** is generated: `min_format` and `max_format` are `[97, 1]` (the 26.3 client's `version.json` says resource 97 minor 1). `pack_format` is only written when `legacy-pack-format` is set, `supported_formats` never. Source overlays are folded in for 97.1 instead of re-emitted.
- **Paper's `required` only changes the prompt**; the disconnect is PackCombiner's.

## Config (plugins/PackCombiner/)
`config.yml` (pack metadata, build behaviour, debug) - `http.yml` (mode, port, public URL, limits) - `sources.yml` (sources, priorities, disabled) - `merge-rules.yml` (shader/sounds/invalid-JSON policy, pins, exclude globs, size ceiling) - `delivery.yml` (phase, required, prompt, kick, bypass, retry, hold-back) - `messages.yml` (all texts, MiniMessage). Folders: `manual-packs/`, `overrides/`, `build/`, `reports/` (`latest_merge_report.txt` + `.json`).
All files are created with comments on first run and validated on `/packcombiner reload`; a wrong value is reported and replaced by its default.

## Commands
`/packcombiner` (alias `/pcombiner`; `packcombiner.admin`, `apply` needs `packcombiner.apply`, default everyone)
`reload [--no-push]` - `status` - `list` - `conflicts [page]` - `add <id> <path> [priority]` - `remove <id>` - `enable|disable <id>` - `priority <id> <n>` - `send <player|all>` - `apply` - `doctor`
`doctor` checks: config, active pack and last-known-good, `pack.mcmeta` 97.1, text-shader hooks of every installed plugin, glyph collisions, dangling references, HTTP reachability, which of Firearms/SuperbVehicles/SCP079/CCTV are registered through the service, other plugins still holding an HTTP port, heap and threads.

## For plugin authors (the pipeline)
`PackCombinerService` is registered with Bukkit's `ServicesManager`: `registerSource(id, zipOrDir, priority)`, `unregisterSource`, `notifySourceUpdated(id, push)` (debounced), `getActivePackInfo()`, `isCombinerHandlingDelivery()`. Copy `hook/PackCombinerHook.java` (reflection, no compile dependency) into your plugin: register after building, call `handlingDelivery()` **at send time** before pushing a pack or opening an extra HTTP port (it is false when PackCombiner failed or delivers nothing, so your plugin falls back to its own delivery).

### Pack id and status replay (no double firing)
The combined pack is always sent under pack id `UUID.nameUUIDFromBytes("fi.alavesa.packcombiner:pack")` (`PackCombinerHook.COMBINED_ID`) - part of the API, it will not change.
Plugins gate features on `PlayerResourcePackStatusEvent` for *their* pack id. Two mechanisms keep that working, for **different** plugins:
- a plugin that **still pushes** its own pack: the connection filter drops the push and, when the combined pack settles, PackCombiner fires the status under that plugin's id (the *mirror*, `delivery.yml mirror-status`);
- a plugin that **skips its push** because `handlingDelivery()` is true: it never pushed, so the filter never sees an id for it; its helper's `bridgeStatus(plugin, ownPackId)` re-fires the combined pack's status under its own id.
An id therefore belongs to exactly one mechanism per send decision. Where they could still overlap (e.g. a plugin pushed before the first build finished and its bridge answers later) PackCombiner records every status event of other ids and does not mirror the same status for the same player and id again within 3 seconds; a repeated `SUCCESSFULLY_LOADED` is harmless to status-gated logic anyway (it only sets a flag).

## Install / update
Put `packcombiner-<version>.jar` in `plugins/` (**delete older copies**), restart. Other plugins can keep their own pack hosting on: their pushes are held back and, if PackCombiner cannot build or deliver, **nothing is held back**.

## 0.2.1 - why the combined pack "failed to load" (found on a real 26.3 client)
Players did not get a bad zip, they got a **reload loop**: the client reloaded its resource packs every ~5 seconds with the combined
pack AND 6-10 other plugins' packs stacked on top. The filter that is meant to hold those packs back never saw them, because Paper's
`Player#sendResourcePacks` sends the pack packets **inside a `ClientboundBundlePacket`** and the filter only looked at single packets.
It now opens bundles and drops only the other plugins' push/pop packets. Verified: 2 client reloads (startup + the combined pack), every
other pack held back exactly once, no re-push loop. `pack.mcmeta` is written as `pack_format` + integer `min_format`/`max_format` (the form
of every plugin pack known to load); `[97,1]` arrays also load and are available with `pack.legacy-pack-format: 0`.

New: `/packcombiner verify` (disk SHA-1 == advertised, every entry read back with CRC, every JSON, shader includes + markers, dangling
references, real HTTP HEAD/GET of the download URL, stale hash = 404, push filter installed for every online player) and the same read-back
runs on every build before it may replace the served pack. `/packcombiner selftest-push <player>` pushes a throwaway pack to prove the
filter holds it back. Loopback/wildcard `public-url`/`public-host` is warned about. Two packs overriding one VANILLA post effect get a
`[POST-EFFECT CONFLICT]` warning (all plugin post effects are namespaced, so in practice they never collide).

## Limits / not verified
- Same-port delivery does not work behind Velocity/BungeeCord (use `dedicated` or `url`). Per-IP limits apply to the dedicated server only.
- Packs pushed before the player joins by other plugins (configuration phase) are not intercepted; the server's own `server.properties` pack is untouched.
- Verified on Paper 26.3 with the real packs of CCTV, SCP079, Intercom, Radio, IdCards, Phone, Lighting, SuperbVehicles and Firearms (merge, shader compile with glslang, HTTP). **Not verified with a real client**: that the client accepts the combined pack, that all HUDs work side by side, config-phase delivery, required/kick, the connection filter on a live connection.
