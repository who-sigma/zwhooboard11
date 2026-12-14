package dev.zwho.zwhooboard;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ZwhooBoard extends JavaPlugin implements Listener, TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static final Pattern PLACEHOLDER = Pattern.compile("%[^%\\s]+%");

    private final Map<UUID, Board> boards = new HashMap<>();
    private final Set<UUID> hidden = new HashSet<>();
    private BukkitTask task;
    private Method papiMethod;
    private Plugin essentials;
    private Method essGetUser;
    private Method userGetMoney;
    private Object vaultEco;
    private Method vaultBalance;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("zwhooboard");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        start();
    }

    @Override
    public void onDisable() {
        stop();
    }

    private void start() {
        papiMethod = null;
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                Class<?> c = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
                papiMethod = c.getMethod("setPlaceholders", OfflinePlayer.class, String.class);
            } catch (Exception e) {
                getLogger().warning("Could not hook PlaceholderAPI: " + e.getMessage());
            }
        } else {
            getLogger().warning("PlaceholderAPI not found, %placeholders% will show as text.");
        }
        long interval = Math.max(5L, getConfig().getLong("update-ticks", 20L));
        task = Bukkit.getScheduler().runTaskTimer(this, this::tickAll, 20L, interval);
    }

    private void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        Scoreboard main = Bukkit.getScoreboardManager().getMainScoreboard();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (boards.containsKey(p.getUniqueId())) {
                p.setScoreboard(main);
            }
        }
        boards.clear();
    }

    private void tickAll() {
        List<String> lines = new ArrayList<>(getConfig().getStringList("lines"));
        if (lines.size() > 15) {
            lines = lines.subList(0, 15);
        }
        List<String> disabledWorlds = getConfig().getStringList("disabled-worlds");
        String title = getConfig().getString("title", "");
        Scoreboard main = Bukkit.getScoreboardManager().getMainScoreboard();

        for (Player p : Bukkit.getOnlinePlayers()) {
            UUID id = p.getUniqueId();
            boolean off = hidden.contains(id) || disabledWorlds.contains(p.getWorld().getName());
            Board b = boards.get(id);

            if (off) {
                if (b != null) {
                    p.setScoreboard(main);
                    boards.remove(id);
                }
                continue;
            }
            if (b == null || b.size != lines.size()) {
                b = new Board(lines.size());
                boards.put(id, b);
                p.setScoreboard(b.sb);
            }
            b.obj.displayName(render(p, title));
            for (int i = 0; i < lines.size(); i++) {
                b.teams.get(i).prefix(render(p, lines.get(i)));
            }
        }
    }

    private Component render(Player p, String template) {
        int kills = p.getStatistic(Statistic.PLAYER_KILLS);
        int deaths = p.getStatistic(Statistic.DEATHS);
        String kdr = deaths == 0
                ? String.valueOf(kills)
                : String.format(Locale.US, "%.2f", (double) kills / deaths);

        String s = template
                .replace("{player}", p.getName())
                .replace("{online}", String.valueOf(Bukkit.getOnlinePlayers().size()))
                .replace("{max}", String.valueOf(Bukkit.getMaxPlayers()))
                .replace("{kills}", String.valueOf(kills))
                .replace("{deaths}", String.valueOf(deaths))
                .replace("{kdr}", kdr)
                .replace("{money}", money(p))
                .replace("{rank}", rank(p))
                .replace("{ip}", getConfig().getString("server-address", "zwhoo.aternos.me"));

        List<TagResolver> resolvers = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(s);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find()) {
            String value = papi(p, m.group());
            String tag = "ph" + n++;
            resolvers.add(Placeholder.component(tag, LEGACY.deserialize(value.replace('\u00a7', '&'))));
            m.appendReplacement(sb, Matcher.quoteReplacement("<" + tag + ">"));
        }
        m.appendTail(sb);

        try {
            return MM.deserialize(sb.toString(), TagResolver.resolver(resolvers));
        } catch (Exception e) {
            return Component.text("Bad line: " + e.getMessage());
        }
    }

    private String rank(Player p) {
        for (String e : getConfig().getStringList("ranks")) {
            int idx = e.indexOf('|');
            if (idx < 1) {
                continue;
            }
            if (p.hasPermission(e.substring(0, idx).trim())) {
                return e.substring(idx + 1).trim();
            }
        }
        return getConfig().getString("default-rank", "Member");
    }

    @SuppressWarnings("unchecked")
    private String money(Player p) {
        try {
            // 1) EssentialsX directly
            if (essGetUser == null) {
                Plugin ess = Bukkit.getPluginManager().getPlugin("Essentials");
                if (ess != null && ess.isEnabled()) {
                    essentials = ess;
                    essGetUser = ess.getClass().getMethod("getUser", Player.class);
                }
            }
            if (essGetUser != null) {
                Object user = essGetUser.invoke(essentials, p);
                if (user != null) {
                    if (userGetMoney == null) {
                        userGetMoney = user.getClass().getMethod("getMoney");
                    }
                    Object m = userGetMoney.invoke(user);
                    if (m instanceof Number n) {
                        return formatMoney(n.doubleValue());
                    }
                }
            }
            // 2) Vault fallback
            if (vaultBalance == null) {
                try {
                    Class<?> ec = Class.forName("net.milkbowl.vault.economy.Economy");
                    var rsp = Bukkit.getServicesManager().getRegistration((Class<Object>) ec);
                    if (rsp != null) {
                        vaultEco = rsp.getProvider();
                        vaultBalance = ec.getMethod("getBalance", OfflinePlayer.class);
                    }
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (vaultBalance != null) {
                Object m = vaultBalance.invoke(vaultEco, p);
                if (m instanceof Number n) {
                    return formatMoney(n.doubleValue());
                }
            }
        } catch (Exception ignored) {
        }
        return "?";
    }

    private String formatMoney(double v) {
        if (!getConfig().getBoolean("compact-money", true)) {
            return String.format(Locale.US, "%,.2f", v);
        }
        String[] suffix = {"", "K", "M", "B", "T"};
        int i = 0;
        while (Math.abs(v) >= 1000 && i < suffix.length - 1) {
            v /= 1000;
            i++;
        }
        String s = i == 0 ? String.format(Locale.US, "%.2f", v) : String.format(Locale.US, "%.1f", v);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s + suffix[i];
    }

    private String papi(Player p, String placeholder) {
        if (papiMethod == null) {
            return placeholder;
        }
        try {
            Object out = papiMethod.invoke(null, p, placeholder);
            return out == null ? "" : out.toString();
        } catch (Exception e) {
            return placeholder;
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        boards.remove(e.getPlayer().getUniqueId());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";
        switch (sub) {
            case "reload" -> {
                if (!sender.hasPermission("zwhooboard.admin")) {
                    sender.sendMessage(MM.deserialize("<red>You don't have permission."));
                    return true;
                }
                reloadConfig();
                stop();
                start();
                sender.sendMessage(MM.deserialize("<#c084fc>ZwhooBoard <gray>reloaded."));
            }
            case "toggle" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage("Players only.");
                    return true;
                }
                if (hidden.remove(p.getUniqueId())) {
                    p.sendMessage(MM.deserialize("<#c084fc>Scoreboard <green>on"));
                } else {
                    hidden.add(p.getUniqueId());
                    p.sendMessage(MM.deserialize("<#c084fc>Scoreboard <red>off"));
                }
            }
            default -> sender.sendMessage(MM.deserialize("<#c084fc>Usage: <gray>/zb <reload|toggle>"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            out.add("toggle");
            if (sender.hasPermission("zwhooboard.admin")) {
                out.add("reload");
            }
            return out;
        }
        return List.of();
    }

    private static final class Board {
        final Scoreboard sb;
        final Objective obj;
        final List<Team> teams = new ArrayList<>();
        final int size;

        Board(int size) {
            this.size = size;
            this.sb = Bukkit.getScoreboardManager().getNewScoreboard();
            this.obj = sb.registerNewObjective("zwhoo", Criteria.DUMMY, Component.empty());
            obj.setDisplaySlot(DisplaySlot.SIDEBAR);
            try {
                // hides the red score numbers on the right
                obj.numberFormat(NumberFormat.blank());
            } catch (Throwable ignored) {
            }
            for (int i = 0; i < size; i++) {
                String entry = "\u00a7" + Integer.toHexString(i) + "\u00a7r";
                Team t = sb.registerNewTeam("l" + i);
                t.addEntry(entry);
                obj.getScore(entry).setScore(size - i);
                teams.add(t);
            }
        }
    }
}
