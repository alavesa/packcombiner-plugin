package fi.alavesa.packcombiner.command;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import fi.alavesa.packcombiner.PackCombinerPlugin;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

/** /packcombiner status | sources | rebuild | reload | send [player] | report */
public final class PackCombinerCommand {
    private final PackCombinerPlugin plugin;
    public PackCombinerCommand(PackCombinerPlugin plugin) { this.plugin = plugin; }

    public void register() {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, e -> e.registrar().register(build().build(), "Merge every plugin's resource pack into one", List.of("pcombiner")));
    }

    private LiteralArgumentBuilder<CommandSourceStack> build() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("packcombiner");
        root.requires(s -> s.getSender().hasPermission("packcombiner.admin")).executes(c -> status(c));
        root.then(Commands.literal("status").executes(this::status));
        root.then(Commands.literal("sources").executes(c -> { lines(c, plugin.sourceLines()); return 1; }));
        root.then(Commands.literal("report").executes(c -> {
            lines(c, plugin.report());
            lines(c, plugin.warnings().stream().map(w -> "warning: " + w).toList());
            return 1; }));
        root.then(Commands.literal("rebuild").executes(c -> {
            say(c, "Rebuilding the combined pack...");
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> plugin.rebuild(true));
            return 1; }));
        root.then(Commands.literal("reload").executes(c -> {
            plugin.reload();
            say(c, "Config reloaded, rebuilding.");
            return 1; }));
        root.then(Commands.literal("send").executes(c -> {
            for (Player p : Bukkit.getOnlinePlayers()) plugin.send(p);
            say(c, "Combined pack sent to everyone online.");
            return 1; })
            .then(Commands.argument("player", StringArgumentType.word()).suggests((ctx, b) -> {
                for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase().startsWith(b.getRemainingLowerCase())) b.suggest(p.getName());
                return b.buildFuture(); })
                .executes(c -> {
                    Player p = Bukkit.getPlayerExact(StringArgumentType.getString(c, "player"));
                    if (p == null) { say(c, "No such player online."); return 0; }
                    plugin.send(p);
                    say(c, "Sent to " + p.getName() + ".");
                    return 1; })));
        return root;
    }

    private int status(CommandContext<CommandSourceStack> c) {
        PackCombinerPlugin.Built b = plugin.built();
        say(c, "PackCombiner " + plugin.getPluginMeta().getVersion() + ", delivery: " + plugin.delivery());
        if (b == null) { say(c, "No combined pack yet (first build runs 3 s after startup)."); return 1; }
        say(c, b.sources() + " pack(s): " + String.join(", ", b.sourceNames()));
        say(c, b.files() + " files, " + b.merged() + " merged, " + b.conflicts() + " clash(es) by priority, " + plugin.warnings().size() + " warning(s), sha1 " + b.sha1());
        var sender = c.getSource().getSender();
        if (sender instanceof Player p) say(c, "You: pack status " + plugin.statusOf(p) + ", " + plugin.suppressedCount(p) + " other pack(s) held back");
        long loaded = Bukkit.getOnlinePlayers().stream().filter(p -> plugin.statusOf(p) == org.bukkit.event.player.PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED).count();
        say(c, loaded + "/" + Bukkit.getOnlinePlayers().size() + " players have it loaded");
        return 1;
    }

    private void lines(CommandContext<CommandSourceStack> c, List<String> lines) {
        CommandSender s = c.getSource().getSender();
        if (lines.isEmpty()) { say(c, "(nothing)"); return; }
        int n = 0;
        for (String l : lines) { if (n++ >= 60) { say(c, "... " + (lines.size() - 60) + " more in plugins/PackCombiner/merge-report.txt"); break; } s.sendMessage(Component.text(l, NamedTextColor.GRAY)); }
    }

    private void say(CommandContext<CommandSourceStack> c, String msg) { c.getSource().getSender().sendMessage(Component.text(msg, NamedTextColor.GOLD)); }
}
