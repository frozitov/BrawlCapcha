package su.brawllife.captcha;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.GlowItemFrame;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapPalette;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.map.MinecraftFont;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;
import org.jetbrains.annotations.NotNull;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class BrawlCaptcha extends JavaPlugin implements Listener, CommandExecutor {

    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final LegacyComponentSerializer SERIALIZER = LegacyComponentSerializer.builder()
            .character('&')
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private final List<BrawlerEntry> brawlers = new ArrayList<>();
    private final Map<UUID, CaptchaSession> sessions = new ConcurrentHashMap<>();
    private final Set<UUID> verifiedCache = ConcurrentHashMap.newKeySet();

    private String prefix;
    private int timeoutSeconds;
    private int maxAttempts;
    private int choicesCount;
    private double wallDistance;
    private double wallHeightOffset;
    private boolean allowBypass;

    private record BrawlerEntry(String id, String displayName, byte[] precomputedMapColors, ItemStack mapItem) {}

    private static final class CaptchaSession {
        final Player player;
        final List<BrawlerEntry> options;
        final int correctIndex;
        final List<ItemFrame> frames = new ArrayList<>();
        final Location lockLocation;
        int attemptsLeft;
        BukkitTask timeoutTask;
        BukkitTask reminderTask;

        CaptchaSession(Player player, List<BrawlerEntry> options, int correctIndex, Location lockLocation, int attemptsLeft) {
            this.player = player;
            this.options = options;
            this.correctIndex = correctIndex;
            this.lockLocation = lockLocation;
            this.attemptsLeft = attemptsLeft;
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        File imagesDir = new File(getDataFolder(), "images");
        if (!imagesDir.exists()) {
            imagesDir.mkdirs();
        }

        loadAllSettings();

        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("brawlcaptcha") != null) {
            getCommand("brawlcaptcha").setExecutor(this);
        }

        // Для поддержки PlugMan reload — запускаем проверку для онлайн игроков если не в кэше
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!verifiedCache.contains(online.getUniqueId())) {
                startCaptcha(online);
            }
        }
        getLogger().info("BrawlCaptcha успешно запущен! Загружено бравлеров: " + brawlers.size());
    }

    @Override
    public void onDisable() {
        for (UUID uuid : new ArrayList<>(sessions.keySet())) {
            cleanupSession(uuid, false);
        }
        sessions.clear();
        verifiedCache.clear();
        HandlerList.unregisterAll((JavaPlugin) this);
    }

    private void loadAllSettings() {
        reloadConfig();
        prefix = getConfig().getString("prefix", "&#ff95f4BʀᴀᴡʟLɪꜰᴇ &7» &f");
        timeoutSeconds = Math.max(5, getConfig().getInt("settings.timeout-seconds", 30));
        maxAttempts = Math.max(1, getConfig().getInt("settings.max-attempts", 2));
        choicesCount = Math.min(5, Math.max(2, getConfig().getInt("settings.choices-count", 4)));
        wallDistance = getConfig().getDouble("settings.wall-distance", 3.0);
        wallHeightOffset = getConfig().getDouble("settings.wall-height-offset", 0.3);
        allowBypass = getConfig().getBoolean("settings.allow-bypass-permission", false);

        brawlers.clear();
        File imagesDir = new File(getDataFolder(), "images");
        ConfigurationSection section = getConfig().getConfigurationSection("brawlers");
        if (section == null) return;

        World defaultWorld = Bukkit.getWorlds().getFirst();

        for (String key : section.getKeys(false)) {
            String name = section.getString(key + ".name", key);
            String fileName = section.getString(key + ".file", key + ".png");
            String hexColor = section.getString(key + ".color", "#FF95F4");

            File imgFile = new File(imagesDir, fileName);
            BufferedImage rawImg = null;
            if (imgFile.exists()) {
                try {
                    rawImg = ImageIO.read(imgFile);
                } catch (Exception e) {
                    getLogger().warning("Ошибка чтения картинки " + fileName + ": " + e.getMessage());
                }
            }

            // Масштабируем до 128x128 или генерируем красивую карточку-заглушку, если PNG ещё не закинут
            BufferedImage prepared = prepareImage(rawImg, name, hexColor);
            // Предварительный кэш байтов цветов карты (0% нагрузки на CPU при входе игроков!)
            byte[] cachedBytes = MapPalette.imageToBytes(prepared);

            MapView mapView = Bukkit.createMap(defaultWorld);
            mapView.setTrackingPosition(false);
            mapView.setUnlimitedTracking(false);
            mapView.getRenderers().clear();
            mapView.addRenderer(new StaticCachedMapRenderer(cachedBytes));

            ItemStack mapStack = new ItemStack(Material.FILLED_MAP);
            MapMeta meta = (MapMeta) mapStack.getItemMeta();
            if (meta != null) {
                meta.setMapView(mapView);
                meta.displayName(colorize("&#ff95f4&l" + name));
                mapStack.setItemMeta(meta);
            }

            brawlers.add(new BrawlerEntry(key, name, cachedBytes, mapStack));
        }
    }

    private BufferedImage prepareImage(BufferedImage source, String brawlerName, String hexColor) {
        BufferedImage canvas = new BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        if (source != null) {
            g.drawImage(source, 0, 0, 128, 128, null);
        } else {
            Color base;
            try {
                base = Color.decode(hexColor);
            } catch (Exception e) {
                base = new Color(255, 149, 244);
            }
            GradientPaint gp = new GradientPaint(0, 0, base, 128, 128, base.darker().darker());
            g.setPaint(gp);
            g.fillRect(0, 0, 128, 128);

            g.setColor(new Color(255, 255, 255, 60));
            g.setStroke(new BasicStroke(4f));
            g.drawRoundRect(6, 6, 116, 116, 16, 16);

            g.setColor(Color.WHITE);
            g.setFont(new Font("SansSerif", Font.BOLD, 16));
            FontMetrics fm = g.getFontMetrics();
            int textWidth = fm.stringWidth(brawlerName);
            g.drawString(brawlerName, Math.max(8, (128 - textWidth) / 2), 68);
        }
        g.dispose();
        return canvas;
    }

    private static final class StaticCachedMapRenderer extends MapRenderer {
        private final byte[] data;
        private final Set<UUID> renderedFor = ConcurrentHashMap.newKeySet();

        StaticCachedMapRenderer(byte[] data) {
            super(true);
            this.data = data;
        }

        @Override
        public void render(@NotNull MapView map, @NotNull MapCanvas canvas, @NotNull Player player) {
            if (!renderedFor.add(player.getUniqueId())) return;
            for (int y = 0; y < 128; y++) {
                int rowOffset = y * 128;
                for (int x = 0; x < 128; x++) {
                    canvas.setPixelColor(x, y, MapPalette.getColor(data[rowOffset + x]));
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (allowBypass && player.hasPermission("brawlcaptcha.bypass")) {
            verifiedCache.add(player.getUniqueId());
            return;
        }
        if (verifiedCache.contains(player.getUniqueId())) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && !verifiedCache.contains(player.getUniqueId())) {
                startCaptcha(player);
            }
        }, 5L);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        cleanupSession(event.getPlayer().getUniqueId(), false);
    }

    private void startCaptcha(Player player) {
        if (brawlers.size() < choicesCount) {
            getLogger().warning("Недостаточно бравлеров в config.yml для запуска капчи!");
            verifiedCache.add(player.getUniqueId());
            return;
        }

        cleanupSession(player.getUniqueId(), false);

        // Выбираем случайных уникальных бравлеров
        List<BrawlerEntry> pool = new ArrayList<>(brawlers);
        Collections.shuffle(pool);
        List<BrawlerEntry> chosen = pool.subList(0, choicesCount);
        int correctIdx = new Random().nextInt(choicesCount);
        BrawlerEntry target = chosen.get(correctIdx);

        // Выравниваем взгляд игрока строго на север (yaw = 180, pitch = 0) для идеального расположения рамок
        Location baseLoc = player.getLocation().clone();
        baseLoc.setYaw(180f);
        baseLoc.setPitch(0f);
        player.teleport(baseLoc);

        CaptchaSession session = new CaptchaSession(player, chosen, correctIdx, baseLoc, maxAttempts);

        // Спавним светящиеся рамки рядом перед игроком (только он их видит!)
        double startOffset = -((choicesCount - 1) / 2.0);
        World world = baseLoc.getWorld();

        for (int i = 0; i < choicesCount; i++) {
            double xOffset = startOffset + i;
            Location frameLoc = baseLoc.clone().add(xOffset, 1.4 + wallHeightOffset, -wallDistance);
            BrawlerEntry entry = chosen.get(i);
            final int slotNumber = i + 1;

            GlowItemFrame frame = world.spawn(frameLoc, GlowItemFrame.class, entity -> {
                entity.setFacingDirection(BlockFace.SOUTH, true);
                entity.setFixed(true);
                entity.setInvulnerable(true);
                entity.setVisible(false);
                entity.setVisibleByDefault(false);
                ItemStack displayItem = entry.mapItem().clone();
                if (displayItem.getItemMeta() != null) {
                    var meta = displayItem.getItemMeta();
                    meta.displayName(colorize("&e#" + slotNumber + " &#ff95f4&l" + entry.displayName()));
                    displayItem.setItemMeta(meta);
                }
                entity.setItem(displayItem, false);
            });

            player.showEntity(this, frame);
            player.sendMap(Bukkit.getMap(((MapMeta) entry.mapItem().getItemMeta()).getMapView().getId()));
            session.frames.add(frame);
        }

        sessions.put(player.getUniqueId(), session);
        sendPrompt(session);

        session.reminderTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!player.isOnline() || !sessions.containsKey(player.getUniqueId())) return;
            BrawlerEntry correct = session.options.get(session.correctIndex);
            sendTitle(player,
                    getMsg("messages.prompt-title", correct.displayName(), session.attemptsLeft),
                    getMsg("messages.prompt-subtitle", correct.displayName(), session.attemptsLeft));
        }, 40L, 40L);

        session.timeoutTask = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (sessions.containsKey(player.getUniqueId())) {
                cleanupSession(player.getUniqueId(), false);
                player.kick(colorize(getRawMsg("messages.kick-timeout")));
            }
        }, timeoutSeconds * 20L);
    }

    private void sendPrompt(CaptchaSession session) {
        BrawlerEntry correct = session.options.get(session.correctIndex);
        session.player.sendMessage(colorize(getMsg("messages.prompt-chat", correct.displayName(), session.attemptsLeft)));
        sendTitle(session.player,
                getMsg("messages.prompt-title", correct.displayName(), session.attemptsLeft),
                getMsg("messages.prompt-subtitle", correct.displayName(), session.attemptsLeft));
    }

    private void handleAnswer(Player player, int pickedIndex) {
        CaptchaSession session = sessions.get(player.getUniqueId());
        if (session == null) return;

        if (pickedIndex == session.correctIndex) {
            cleanupSession(player.getUniqueId(), true);
            verifiedCache.add(player.getUniqueId());
            player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1.0f, 1.2f);
            player.sendMessage(colorize(getRawMsg("messages.success")));
            player.clearTitle();
        } else {
            session.attemptsLeft--;
            player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_NO, 1.0f, 1.0f);
            if (session.attemptsLeft <= 0) {
                cleanupSession(player.getUniqueId(), false);
                player.kick(colorize(getRawMsg("messages.kick-failed")));
            } else {
                BrawlerEntry correct = session.options.get(session.correctIndex);
                player.sendMessage(colorize(getMsg("messages.wrong-attempt", correct.displayName(), session.attemptsLeft)));
            }
        }
    }

    private void cleanupSession(UUID uuid, boolean success) {
        CaptchaSession session = sessions.remove(uuid);
        if (session == null) return;
        if (session.timeoutTask != null) session.timeoutTask.cancel();
        if (session.reminderTask != null) session.reminderTask.cancel();
        for (ItemFrame frame : session.frames) {
            if (frame != null && !frame.isDead()) {
                frame.remove();
            }
        }
        session.frames.clear();
    }

    // Клик ПКМ по рамке с бравлером
    @EventHandler(priority = EventPriority.LOWEST)
    public void onFrameInteract(PlayerInteractEntityEvent event) {
        CaptchaSession session = sessions.get(event.getPlayer().getUniqueId());
        if (session == null) return;
        event.setCancelled(true);
        Entity clicked = event.getRightClicked();
        for (int i = 0; i < session.frames.size(); i++) {
            if (session.frames.get(i).getUniqueId().equals(clicked.getUniqueId())) {
                handleAnswer(event.getPlayer(), i);
                return;
            }
        }
    }

    // Клик ЛКМ (удар) по рамке с бравлером
    @EventHandler(priority = EventPriority.LOWEST)
    public void onFrameHit(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)) return;
        CaptchaSession session = sessions.get(player.getUniqueId());
        if (session == null) return;
        event.setCancelled(true);
        for (int i = 0; i < session.frames.size(); i++) {
            if (session.frames.get(i).getUniqueId().equals(event.getEntity().getUniqueId())) {
                handleAnswer(player, i);
                return;
            }
        }
    }

    // Альтернативный ввод номера рамки (1-4) в чат
    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        CaptchaSession session = sessions.get(player.getUniqueId());
        if (session == null) return;
        event.setCancelled(true);

        String msg = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        try {
            int num = Integer.parseInt(msg);
            if (num >= 1 && num <= session.options.size()) {
                Bukkit.getScheduler().runTask(this, () -> handleAnswer(player, num - 1));
            }
        } catch (NumberFormatException ignored) {
            // Игнорируем любой посторонний текст до прохождения капчи
        }
    }

    // Запрет движения, команд и инвентаря во время капчи
    @EventHandler(priority = EventPriority.LOWEST)
    public void onMove(PlayerMoveEvent event) {
        CaptchaSession session = sessions.get(event.getPlayer().getUniqueId());
        if (session == null) return;
        if (event.getFrom().getX() != event.getTo().getX() || event.getFrom().getZ() != event.getTo().getZ()) {
            Location fixed = session.lockLocation.clone();
            fixed.setYaw(event.getTo().getYaw());
            fixed.setPitch(event.getTo().getPitch());
            event.setTo(fixed);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (sessions.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrop(PlayerDropItemEvent event) {
        if (sessions.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (sessions.containsKey(event.getWhoClicked().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (sessions.containsKey(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onHangingBreak(HangingBreakEvent event) {
        for (CaptchaSession s : sessions.values()) {
            if (s.frames.contains(event.getEntity())) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!sender.hasPermission("brawlcaptcha.admin")) {
            sender.sendMessage(colorize(getRawMsg("messages.no-perm")));
            return true;
        }
        if (args.length > 0 && args[0].equalsIgnoreCase("reload")) {
            loadAllSettings();
            String msg = getRawMsg("messages.reload").replace("{COUNT}", String.valueOf(brawlers.size()));
            sender.sendMessage(colorize(msg));
            return true;
        }
        if (args.length > 1 && args[0].equalsIgnoreCase("test")) {
            Player target = Bukkit.getPlayerExact(args[1]);
            if (target != null) {
                verifiedCache.remove(target.getUniqueId());
                startCaptcha(target);
            }
            return true;
        }
        sender.sendMessage(colorize(prefix + "&e/bc reload &7- перезагрузить конфиг и PNG | &e/bc test <ник> &7- тест капчи"));
        return true;
    }

    private String getRawMsg(String path) {
        return getConfig().getString(path, "").replace("{PRFX}", prefix);
    }

    private String getMsg(String path, String brawlerName, int attempts) {
        return getRawMsg(path)
                .replace("{BRAWLER}", brawlerName)
                .replace("{ATTEMPTS}", String.valueOf(attempts))
                .replace("{MAX}", String.valueOf(choicesCount));
    }

    private void sendTitle(Player player, String title, String subtitle) {
        Title t = Title.title(
                colorize(title),
                colorize(subtitle),
                Title.Times.times(Duration.ZERO, Duration.ofSeconds(3), Duration.ofMillis(200))
        );
        player.showTitle(t);
    }

    private Component colorize(String text) {
        if (text == null || text.isEmpty()) return Component.empty();
        Matcher matcher = HEX_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String hex = matcher.group(1);
            StringBuilder replacement = new StringBuilder("&x");
            for (char c : hex.toCharArray()) {
                replacement.append('&').append(c);
            }
            matcher.appendReplacement(sb, replacement.toString());
        }
        matcher.appendTail(sb);
        return SERIALIZER.deserialize(sb.toString());
    }
}
