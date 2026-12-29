package giveaway;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletionStage;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

public class GiveawayMod implements ClientModInitializer {
    private static final String TIKFINITY = "ws://localhost:21213/";
    private final Path keywordFile = FabricLoader.getInstance().getConfigDir().resolve("tiktokgiveaway.txt");
    private final Map<String, String> entries = new LinkedHashMap<>(); // TikTok user -> Minecraft name
    private final SecureRandom random = new SecureRandom();
    private String keyword = "!join";
    private boolean open = false;
    private long money = 0;        // 0 means item giveaway
    private String prize = null;
    private String winner = null;
    private boolean paid = false;
    private WebSocket socket;
    private boolean connecting = false;
    private int seconds = 60;
    private long endsAt = 0;
    private long lastJoin = 0;
    private long total = 60_000;
    private int size = 150; // panel size in percent
    private final Path sizeFile = FabricLoader.getInstance().getConfigDir().resolve("tiktokgiveaway-size.txt");
    private int posX = 100, posY = 0; // percent of free screen space
    private final Path posFile = FabricLoader.getInstance().getConfigDir().resolve("tiktokgiveaway-pos.txt");

    @Override
    public void onInitializeClient() {
        try { keyword = Files.readString(keywordFile).trim(); } catch (Exception ignored) {}

        try {
            String[] p = Files.readString(posFile).trim().split(" ");
            posX = Integer.parseInt(p[0]);
            posY = Integer.parseInt(p[1]);
        } catch (Exception ignored) {}

        try { size = Integer.parseInt(Files.readString(sizeFile).trim()); } catch (Exception ignored) {}

        HudElementRegistry.addLast(Identifier.of("tiktokgiveaway", "panel"), (context, tick) -> render(context));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (open && System.currentTimeMillis() >= endsAt) {
                open = false;
                if (entries.isEmpty()) say("Time's up, nobody joined");
                else draw();
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(literal("tg")
            .then(literal("keyword").then(argument("word", StringArgumentType.greedyString()).executes(c -> {
                keyword = StringArgumentType.getString(c, "word").trim().split("\\s+")[0];
                try { Files.writeString(keywordFile, keyword); } catch (Exception ignored) {}
                say("Join word is now " + keyword);
                return 1;
            })))
            .then(literal("time").then(argument("seconds", StringArgumentType.word()).executes(c -> {
                String t = StringArgumentType.getString(c, "seconds");
                if (!t.matches("\\d{1,4}") || Integer.parseInt(t) < 10 || Integer.parseInt(t) > 3600) say("Use 10 to 3600 seconds");
                else { seconds = Integer.parseInt(t); say("Next giveaway lasts " + seconds + " seconds"); }
                return 1;
            })))
            .then(literal("move")
                .then(argument("across", StringArgumentType.word())
                .then(argument("down", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "across");
                    String b = StringArgumentType.getString(c, "down");
                    if (!a.matches("\\d{1,3}") || !b.matches("\\d{1,3}")) { say("Use numbers 0 to 100, like /tg move 0 50"); return 1; }
                    posX = Math.min(100, Integer.parseInt(a));
                    posY = Math.min(100, Integer.parseInt(b));
                    try { Files.writeString(posFile, posX + " " + posY); } catch (Exception ignored) {}
                    say("Panel moved");
                    return 1;
                }))))
            .then(literal("addtime").then(argument("seconds", StringArgumentType.word()).executes(c -> {
                String t = StringArgumentType.getString(c, "seconds");
                if (!open) say("No giveaway is counting down");
                else if (!t.matches("\\d{1,4}")) say("Like this: /tg addtime 30");
                else {
                    long extra = Integer.parseInt(t) * 1000L;
                    endsAt += extra;
                    total += extra;
                    say("Added " + t + " seconds");
                }
                return 1;
            })))
            .then(literal("size").then(argument("percent", StringArgumentType.word()).executes(c -> {
                String t = StringArgumentType.getString(c, "percent");
                if (!t.matches("\\d{2,3}") || Integer.parseInt(t) < 50 || Integer.parseInt(t) > 300) say("Use 50 to 300, like /tg size 200");
                else {
                    size = Integer.parseInt(t);
                    try { Files.writeString(sizeFile, t); } catch (Exception ignored) {}
                    say("Panel size " + size + "%");
                }
                return 1;
            })))
            .then(literal("money").then(argument("amount", StringArgumentType.word()).executes(c -> {
                long value = parseMoney(StringArgumentType.getString(c, "amount"));
                if (value < 0) say("Use an amount from 1m to 10b, like 25m or 2.5b");
                else start(value, "$" + String.format("%,d", value));
                return 1;
            })))
            .then(literal("item").then(argument("item", StringArgumentType.greedyString()).executes(c -> {
                startItem(StringArgumentType.getString(c, "item"));
                return 1;
            })))
            .then(literal("draw").executes(c -> { draw(); return 1; }))
            .then(literal("reroll").executes(c -> {
                if (paid) say("Already paid, can't reroll");
                else if (winner == null) say("Draw a winner first");
                else { entries.values().remove(winner); draw(); }
                return 1;
            }))
            .then(literal("pay").executes(c -> { pay(); return 1; }))
            .then(literal("list").executes(c -> {
                say(entries.size() + " entered: " + String.join(", ", entries.values()));
                return 1;
            }))
            .then(literal("test").then(argument("name", StringArgumentType.word()).executes(c -> {
                String name = StringArgumentType.getString(c, "name");
                chat("test:" + name, keyword + " " + name);
                return 1;
            })))
            .then(literal("cancel").executes(c -> {
                open = false; prize = null; winner = null; entries.clear();
                say("Giveaway cancelled");
                return 1;
            }))
            .then(literal("connect").executes(c -> { connect(); return 1; }))));
    }

    private static long parseMoney(String text) {
        try {
            String s = text.toLowerCase(Locale.ROOT).replace("$", "").replace(",", "");
            long mult = 1;
            if (s.endsWith("k")) mult = 1_000L;
            else if (s.endsWith("m")) mult = 1_000_000L;
            else if (s.endsWith("b")) mult = 1_000_000_000L;
            if (mult > 1) s = s.substring(0, s.length() - 1);
            long v = new BigDecimal(s).multiply(BigDecimal.valueOf(mult)).longValueExact();
            return v >= 1_000_000L && v <= 10_000_000_000L ? v : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private void startItem(String input) {
        String[] parts = input.trim().toLowerCase(Locale.ROOT).split("\\s+");
        int count = 1, end = parts.length;
        if (end > 1 && parts[end - 1].matches("\\d{1,5}")) count = Integer.parseInt(parts[--end]);
        Identifier id = Identifier.tryParse(String.join("_", Arrays.copyOf(parts, end)));
        if (id == null || !Registries.ITEM.containsId(id)) {
            say("Unknown item. Try: /tg item netherite_sword 1");
            return;
        }
        start(0, count + "x " + id.getPath().replace('_', ' '));
    }

    private void start(long amount, String label) {
        entries.clear();
        money = amount; prize = label; winner = null; paid = false; open = true;
        total = seconds * 1000L;
        endsAt = System.currentTimeMillis() + total;
        connect();
        say("Giveaway open for " + prize + ". Viewers type: " + keyword + " TheirMinecraftName");
    }

    private void chat(String user, String comment) {
        if (!open) return;
        String[] parts = comment.trim().split("\\s+");
        if (parts.length != 2 || !parts[0].equalsIgnoreCase(keyword)) return;
        String name = parts[1];
        // Strict check so chat text can never sneak extra words into a command
        if (!name.matches("\\.?[A-Za-z0-9_]{1,16}")) return;
        if (entries.containsKey(user) || entries.values().stream().anyMatch(name::equalsIgnoreCase)) return;
        entries.put(user, name);
        lastJoin = System.currentTimeMillis();
        say(name + " joined (" + entries.size() + ")");
    }

    private void render(DrawContext context) {
        if (prize == null) return;
        TextRenderer font = MinecraftClient.getInstance().textRenderer;
        long now = System.currentTimeMillis();
        List<String> names = new ArrayList<>(entries.values());
        int shown = Math.min(8, names.size());
        int w = 160, h = 72 + Math.max(1, shown) * 12;
        // Shrink if needed so the panel always fits on screen
        float scale = Math.min(size / 100f, Math.min(context.getScaledWindowWidth() / (w + 12f), context.getScaledWindowHeight() / (h + 12f)));
        int x = 6 + Math.max(0, (int) (context.getScaledWindowWidth() / scale) - w - 12) * posX / 100;
        int y = 6 + Math.max(0, (int) (context.getScaledWindowHeight() / scale) - h - 12) * posY / 100;
        context.getMatrices().pushMatrix();
        context.getMatrices().scale(scale, scale);
        int accent = 0xFF000000 | java.awt.Color.HSBtoRGB((now % 4000) / 4000f, 0.6f, 1f);

        context.fill(x - 2, y - 2, x + w + 2, y + h + 2, accent);
        context.fill(x, y, x + w, y + h, 0xF0140F24);
        context.drawTextWithShadow(font, "§lTARZ GIVEAWAY", x + 8, y + 7, accent);
        context.drawTextWithShadow(font, font.trimToWidth(prize, w - 16), x + 8, y + 20, 0xFFFFD75E);

        if (open) {
            long left = Math.max(0, endsAt - now);
            long secs = (left + 999) / 1000;
            int bar = (int) ((w - 16) * Math.min(1.0, left / (double) total));
            int color = secs <= 10 ? 0xFFFF5555 : 0xFF55FF88;
            context.drawTextWithShadow(font, String.format("%d:%02d left", secs / 60, secs % 60), x + 8, y + 33, color);
            context.fill(x + 8, y + 45, x + w - 8, y + 50, 0xFF332B4A);
            context.fill(x + 8, y + 45, x + 8 + bar, y + 50, color);
        } else {
            String result = winner == null ? "Nobody joined" : "★ " + winner + " WINS ★";
            context.drawTextWithShadow(font, result, x + 8, y + 37, accent);
        }

        context.drawTextWithShadow(font, names.size() + " joined  •  " + keyword + " name", x + 8, y + 56, 0xFFB8B0D0);
        if (shown == 0) context.drawTextWithShadow(font, "Waiting for players...", x + 8, y + 70, 0xFF777090);
        for (int i = 0; i < shown; i++) {
            String name = names.get(names.size() - 1 - i);
            // Newest name slides in from the right
            int slide = i == 0 ? (int) Math.max(0, 40 - (now - lastJoin) / 8) : 0;
            int color = name.equals(winner) ? 0xFFFFD75E : (i == 0 ? 0xFF55FF88 : 0xFFFFFFFF);
            context.drawTextWithShadow(font, "+ " + name, x + 8 + slide, y + 70 + i * 12, color);
        }
        context.getMatrices().popMatrix();
    }

    private void draw() {
        if (prize == null) { say("No giveaway running"); return; }
        if (entries.isEmpty()) { say("Nobody is entered"); return; }
        open = false;
        List<String> names = new ArrayList<>(entries.values());
        winner = names.get(random.nextInt(names.size()));
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.inGameHud.setTitleTicks(10, 100, 20);
        mc.inGameHud.setSubtitle(Text.literal("wins " + prize));
        mc.inGameHud.setTitle(Text.literal("§6" + winner));
        say(winner + " wins " + prize + (money > 0 ? ". Type /tg pay to send it" : ". Trade it to them in game"));
    }

    private void pay() {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (winner == null || money == 0) { say("No money winner to pay"); return; }
        if (paid) { say("Already sent"); return; }
        paid = true;
        mc.player.networkHandler.sendChatCommand("pay " + winner + " " + money);
        say("Sent /pay. Check chat to confirm it went through");
    }

    private void connect() {
        if (socket != null || connecting) return;
        connecting = true;
        MinecraftClient mc = MinecraftClient.getInstance();
        HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI.create(TIKFINITY), new WebSocket.Listener() {
                private final StringBuilder buffer = new StringBuilder();

                @Override
                public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                    buffer.append(data);
                    if (last) {
                        String message = buffer.toString();
                        buffer.setLength(0);
                        mc.execute(() -> receive(message));
                    }
                    ws.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                    mc.execute(() -> { socket = null; say("TikFinity disconnected. /tg connect to retry"); });
                    return null;
                }

                @Override
                public void onError(WebSocket ws, Throwable error) {
                    mc.execute(() -> { socket = null; say("TikFinity error. /tg connect to retry"); });
                }
            })
            .whenComplete((ws, error) -> mc.execute(() -> {
                connecting = false;
                socket = ws;
                say(error == null ? "Connected to TikFinity" : "Can't reach TikFinity. Open it, then /tg connect");
            }));
    }

    private void receive(String message) {
        try {
            JsonObject json = JsonParser.parseString(message).getAsJsonObject();
            if (!"chat".equals(json.get("event").getAsString())) return;
            JsonObject data = json.getAsJsonObject("data");
            chat(data.get("uniqueId").getAsString(), data.get("comment").getAsString());
        } catch (Exception ignored) {}
    }

    private void say(String text) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player != null) mc.player.sendMessage(Text.literal("§d[Giveaway] §f" + text), false);
    }
}
