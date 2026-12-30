package fi.alavesa.packcombiner.api;

import java.nio.file.Path;
import java.util.UUID;

/**
 * The cross-plugin pipeline. Registered with Bukkit's ServicesManager by PackCombiner; plugins normally reach it through
 * the copy-in reflection helper {@code hook/PackCombinerHook.java} so they need no compile-time dependency.
 * <p>
 * The combined pack is always sent under the pack id {@code UUID.nameUUIDFromBytes("fi.alavesa.packcombiner:pack")} (= the
 * helper's {@code COMBINED_ID}); that id is part of the API and will not change.
 */
public interface PackCombinerService {
    /** The pack being served right now. {@code url} is a template-free example URL (host as the server sees itself). */
    record ActivePackInfo(String url, String sha1, UUID id, long sizeBytes, long builtAtMillis) { }

    /** Add or replace the source {@code pluginId}: a pack .zip or an unzipped pack folder. Lower priority is applied first, higher wins collisions. */
    void registerSource(String pluginId, Path zipOrDir, int priority);

    /** Remove a source. */
    void unregisterSource(String pluginId);

    /** The plugin rewrote its pack. Debounced (delivery/config.yml), so several plugins finishing together cause ONE rebuild. */
    void notifySourceUpdated(String pluginId, boolean pushToOnlinePlayers);

    /** Null until the first successful build. */
    ActivePackInfo getActivePackInfo();

    /**
     * True while PackCombiner is delivering a good combined pack: child plugins then skip their own join-time pack push
     * (and their own extra HTTP port). False when PackCombiner failed to build or has delivery switched off, so children
     * must call this at SEND time, not just once at startup, and fall back to their own delivery when it is false.
     */
    boolean isCombinerHandlingDelivery();
}
