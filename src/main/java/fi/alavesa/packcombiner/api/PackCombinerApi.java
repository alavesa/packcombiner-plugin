package fi.alavesa.packcombiner.api;

import org.bukkit.plugin.Plugin;

import java.io.File;

/**
 * Optional pipeline entry for plugins: register the resource pack (a .zip or a folder) the plugin builds and PackCombiner
 * merges it into the one server pack. Plugins that do not call this are still picked up when their data folder holds a
 * pack zip. Obtain with {@code Bukkit.getServicesManager().load(PackCombinerApi.class)} (null when PackCombiner is absent).
 */
public interface PackCombinerApi {
    /** Add or replace the pack of {@code owner} under {@code id}. The file may be rewritten later; changes are detected. */
    void registerSource(Plugin owner, String id, File zipOrFolder);

    /** Remove everything {@code owner} registered. */
    void unregisterSources(Plugin owner);

    /** Rebuild now instead of waiting for the next change check (after the plugin rewrote its pack). */
    void requestRebuild();
}
