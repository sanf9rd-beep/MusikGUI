package musik;

import com.google.gson.*;
import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats;
import com.sedmelluq.discord.lavaplayer.player.*;
import com.sedmelluq.discord.lavaplayer.source.soundcloud.SoundCloudAudioSourceManager;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.track.*;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;
import de.maxhenkel.voicechat.api.events.*;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class MusikGUI extends JavaPlugin implements Listener, VoicechatPlugin {
    private volatile VoicechatServerApi voice;
    private final AudioPlayerManager manager = new DefaultAudioPlayerManager();
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<UUID> searching = ConcurrentHashMap.newKeySet();
    private final HttpClient http = HttpClient.newHttpClient();

    static class Menu implements InventoryHolder {
        final List<AudioTrack> results;
        Inventory inv;
        Menu(List<AudioTrack> results) { this.results = results; }
        public Inventory getInventory() { return inv; }
    }

    static class Session {
        AudioPlayer source;
        de.maxhenkel.voicechat.api.audiochannel.AudioPlayer out;
        TextDisplay text;
        final TreeMap<Long, String> lyrics = new TreeMap<>();
        volatile long position;
    }

    @Override public void onEnable() {
        manager.getConfiguration().setOutputFormat(StandardAudioDataFormats.DISCORD_PCM_S16_BE);
        manager.registerSourceManager(SoundCloudAudioSourceManager.createDefault());
        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service != null) service.registerPlugin(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tickLyrics, 2L, 2L);
    }

    @Override public void onDisable() {
        new ArrayList<>(sessions.keySet()).forEach(this::stop);
        manager.shutdown();
    }

    @Override public String getPluginId() { return "musikgui"; }

    @Override public void registerEvents(EventRegistration r) {
        r.registerEvent(VoicechatServerStartedEvent.class, e -> voice = e.getVoicechat());
    }

    @Override public boolean onCommand(CommandSender s, Command c, String label, String[] args) {
        if (s instanceof Player p) open(p, List.of());
        return true;
    }

    private ItemStack icon(Material m, String name) {
        ItemStack item = new ItemStack(m);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.YELLOW));
        item.setItemMeta(meta);
        return item;
    }

    private void open(Player p, List<AudioTrack> results) {
        Menu menu = new Menu(results);
        menu.inv = Bukkit.createInventory(menu, 27, Component.text("Musik"));
        for (int i = 0; i < Math.min(18, results.size()); i++) {
            AudioTrackInfo info = results.get(i).getInfo();
            menu.inv.setItem(i, icon(Material.MUSIC_DISC_CAT, info.title + " - " + info.author));
        }
        menu.inv.setItem(21, icon(Material.COMPASS, "Cari lagu"));
        menu.inv.setItem(23, icon(Material.BARRIER, "Stop"));
        p.openInventory(menu.inv);
    }

    @EventHandler public void click(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        Player p = (Player) e.getWhoClicked();
        int slot = e.getRawSlot();
        if (slot == 21) {
            searching.add(p.getUniqueId());
            p.closeInventory();
            p.sendMessage("Ketik judul lagu di chat, atau ketik batal");
        } else if (slot == 23) {
            stop(p.getUniqueId());
        } else if (slot >= 0 && slot < Math.min(18, menu.results.size())) {
            p.closeInventory();
            play(p, menu.results.get(slot).makeClone());
        }
    }

    @EventHandler public void drag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler public void chat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!searching.remove(p.getUniqueId())) return;
        e.setCancelled(true);
        String query = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        if (query.equalsIgnoreCase("batal")) return;
        manager.loadItem("scsearch:" + query, new AudioLoadResultHandler() {
            public void trackLoaded(AudioTrack t) { show(List.of(t)); }
            public void playlistLoaded(AudioPlaylist list) { show(list.getTracks()); }
            public void noMatches() { later(() -> p.sendMessage("Lagu tidak ditemukan")); }
            public void loadFailed(FriendlyException ex) { later(() -> p.sendMessage("Gagal mencari: " + ex.getMessage())); }
            void show(List<AudioTrack> tracks) { later(() -> open(p, tracks)); }
        });
    }

    private void later(Runnable r) { getServer().getScheduler().runTask(this, r); }

    private void play(Player p, AudioTrack track) {
        stop(p.getUniqueId());
        VoicechatConnection con = voice == null ? null : voice.getConnectionOf(p.getUniqueId());
        if (con == null || !con.isConnected()) {
            p.sendMessage("Simple Voice Chat kamu belum tersambung");
            return;
        }
        StaticAudioChannel channel = voice.createStaticAudioChannel(
                UUID.randomUUID(), voice.fromServerLevel(p.getWorld()), con);
        if (channel == null) return;
        Session s = new Session();
        s.source = manager.createPlayer();
        s.source.playTrack(track);
        s.out = voice.createAudioPlayer(channel, voice.createEncoder(), () -> {
            if (s.source.getPlayingTrack() == null) return null;
            short[] mono = new short[960];
            AudioFrame frame = s.source.provide();
            if (frame != null) {
                ByteBuffer data = ByteBuffer.wrap(frame.getData());
                for (int i = 0; i < 960 && data.remaining() >= 4; i++)
                    mono[i] = (short) ((data.getShort() + data.getShort()) / 2);
                s.position = frame.getTimecode();
            }
            return mono;
        });
        s.out.setOnStopped(() -> later(() -> {
            if (sessions.get(p.getUniqueId()) == s) stop(p.getUniqueId());
        }));
        s.text = p.getWorld().spawn(p.getLocation().add(0, 2.6, 0), TextDisplay.class, d -> {
            d.setPersistent(false);
            d.setBillboard(Display.Billboard.CENTER);
            d.setTeleportDuration(2);
            d.text(Component.text("♪ " + track.getInfo().title, NamedTextColor.AQUA));
        });
        sessions.put(p.getUniqueId(), s);
        s.out.startPlaying();
        loadLyrics(s, track.getInfo());
    }

    private void loadLyrics(Session s, AudioTrackInfo info) {
        String q = URLEncoder.encode(info.title, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://lrclib.net/api/search?q=" + q))
                .header("User-Agent", "MusikGUI/0.1").build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenAccept(res -> later(() -> {
            for (JsonElement el : JsonParser.parseString(res.body()).getAsJsonArray()) {
                JsonObject o = el.getAsJsonObject();
                if (!o.has("syncedLyrics") || o.get("syncedLyrics").isJsonNull()) continue;
                if (Math.abs(o.get("duration").getAsDouble() * 1000 - info.length) > 5000) continue;
                for (String line : o.get("syncedLyrics").getAsString().split("\n")) {
                    var m = java.util.regex.Pattern.compile("\\[(\\d+):(\\d+\\.\\d+)](.*)").matcher(line);
                    if (m.matches()) s.lyrics.put(Long.parseLong(m.group(1)) * 60000
                            + (long) (Double.parseDouble(m.group(2)) * 1000), m.group(3).trim());
                }
                break;
            }
        }));
    }

    private void tickLyrics() {
        sessions.forEach((id, s) -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null || !s.text.isValid()) return;
            s.text.teleport(p.getLocation().add(0, 2.6, 0));
            var line = s.lyrics.floorEntry(s.position);
            if (line != null) s.text.text(Component.text(line.getValue(), NamedTextColor.AQUA));
        });
    }

    private void stop(UUID id) {
        Session s = sessions.remove(id);
        if (s == null) return;
        s.out.stopPlaying();
        s.source.destroy();
        s.text.remove();
    }

    @EventHandler public void quit(PlayerQuitEvent e) {
        searching.remove(e.getPlayer().getUniqueId());
        stop(e.getPlayer().getUniqueId());
    }
}
