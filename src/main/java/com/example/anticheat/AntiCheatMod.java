package com.example.anticheat;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class AntiCheatMod implements ClientModInitializer {
    public static final String MOD_ID = "anticheat";
    public static KeyBinding openMenuKey;
    public static MovementAnalyzer analyzer;
    public static Config config;

    @Override
    public void onInitializeClient() {
        config = Config.load();
        analyzer = new MovementAnalyzer();

        openMenuKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.anticheat.menu",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_SHIFT,
                "category.anticheat"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (openMenuKey.wasPressed()) {
                if (client.currentScreen == null) {
                    client.setScreen(new AntiCheatMenu());
                }
            }
            if (client.player != null && client.world != null && config.enabled) {
                analyzer.tick(client);
            }
        });
    }
}

class Config {
    public boolean enabled = true;
    public boolean sendToChat = true;
    public boolean sendToWebhook = false;
    public String webhookUrl = "";
    public double suspicionThreshold = 5.0;
    public double speedZScoreThreshold = 5.0;
    public int airTicksThreshold = 40;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static Config load() {
        File f = new File("config/anticheat.json");
        if (f.exists()) {
            try (FileReader r = new FileReader(f)) {
                Config c = GSON.fromJson(r, Config.class);
                if (c != null) return c;
            } catch (Exception ignored) {}
        }
        Config c = new Config();
        c.save();
        return c;
    }

    public void save() {
        try {
            File f = new File("config/anticheat.json");
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            try (FileWriter w = new FileWriter(f)) {
                GSON.toJson(this, w);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}

class PlayerData {
    public double lastX, lastY, lastZ;
    public double avgSpeed = 0.2;
    public double speedVariance = 0.0;
    public int samples = 0;
    public int airTicks = 0;
    public double suspicion = 0.0;
    public String lastFlag = "-";
    public long lastFlagTime = 0;
}

class MovementAnalyzer {
    private final Map<UUID, PlayerData> data = new ConcurrentHashMap<>();
    private long lastReport = 0;

    public void tick(MinecraftClient client) {
        if (client.player == null || client.world == null) return;
        long now = System.currentTimeMillis();
        double cfgZ = AntiCheatMod.config.speedZScoreThreshold;
        int cfgAir = AntiCheatMod.config.airTicksThreshold;
        double cfgSusp = AntiCheatMod.config.suspicionThreshold;

        for (PlayerEntity p : client.world.getPlayers()) {
            if (p == client.player) continue;

            PlayerData d = data.computeIfAbsent(p.getUuid(), k -> new PlayerData());

            double dx = p.getX() - d.lastX;
            double dz = p.getZ() - d.lastZ;
            double hSpeed = Math.sqrt(dx * dx + dz * dz);

            if (d.samples > 10) {
                double std = Math.sqrt(d.speedVariance);
                double z = (hSpeed - d.avgSpeed) / Math.max(std, 0.01);
                if (z > cfgZ) {
                    d.suspicion += 0.5;
                    d.lastFlag = String.format("SPEED z=%.1f", z);
                    d.lastFlagTime = now;
                }
            }

            boolean flying = !p.isOnGround() && hSpeed > 0.5;
            if (flying) {
                d.airTicks++;
                if (d.airTicks > cfgAir) {
                    d.suspicion += 0.1;
                    d.lastFlag = "FLY airTicks=" + d.airTicks;
                    d.lastFlagTime = now;
                }
            } else {
                d.airTicks = 0;
            }

            d.samples++;
            double alpha = 0.1;
            d.avgSpeed = d.avgSpeed * (1 - alpha) + hSpeed * alpha;
            double diff = hSpeed - d.avgSpeed;
            d.speedVariance = d.speedVariance * (1 - alpha) + diff * diff * alpha;

            d.lastX = p.getX();
            d.lastY = p.getY();
            d.lastZ = p.getZ();

            d.suspicion *= 0.999;

            if (d.suspicion > cfgSusp && now - lastReport > 5000) {
                report(client, p, d);
                lastReport = now;
            }
        }
    }

    private void report(MinecraftClient client, PlayerEntity p, PlayerData d) {
        String msg = String.format("§c[AntiCheat] §f%s подозрителен: susp=%.1f avg=%.2f air=%d (%s)",
                p.getName().getString(), d.suspicion, d.avgSpeed, d.airTicks, d.lastFlag);

        if (AntiCheatMod.config.sendToChat && client.player != null) {
            client.player.sendMessage(Text.literal(msg), false);
        }
        if (AntiCheatMod.config.sendToWebhook && !AntiCheatMod.config.webhookUrl.isEmpty()) {
            WebhookSender.send(AntiCheatMod.config.webhookUrl, msg.replaceAll("§.", ""));
        }
    }

    public Map<UUID, PlayerData> getData() {
        return data;
    }
}

class WebhookSender {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    public static void send(String url, String message) {
        try {
            String safe = message.replace("\\", "\\\\").replace("\"", "\\\"");
            String json = "{\"content\":\"" + safe + "\"}";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            CLIENT.sendAsync(req, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}

class AntiCheatMenu extends Screen {
    public AntiCheatMenu() {
        super(Text.literal("§bAI AntiCheat Monitor"));
    }

    @Override
    protected void init() {
        int cx = width / 2;

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Модуль: " + (AntiCheatMod.config.enabled ? "§aON" : "§cOFF")),
                b -> {
                    AntiCheatMod.config.enabled = !AntiCheatMod.config.enabled;
                    AntiCheatMod.config.save();
                    b.setMessage(Text.literal("Модуль: " + (AntiCheatMod.config.enabled ? "§aON" : "§cOFF")));
                }
        ).dimensions(cx - 210, height - 90, 140, 20).build());

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Чат: " + (AntiCheatMod.config.sendToChat ? "§aON" : "§cOFF")),
                b -> {
                    AntiCheatMod.config.sendToChat = !AntiCheatMod.config.sendToChat;
                    AntiCheatMod.config.save();
                    b.setMessage(Text.literal("Чат: " + (AntiCheatMod.config.sendToChat ? "§aON" : "§cOFF")));
                }
        ).dimensions(cx - 65, height - 90, 140, 20).build());

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Webhook: " + (AntiCheatMod.config.sendToWebhook ? "§aON" : "§cOFF")),
                b -> {
                    AntiCheatMod.config.sendToWebhook = !AntiCheatMod.config.sendToWebhook;
                    AntiCheatMod.config.save();
                    b.setMessage(Text.literal("Webhook: " + (AntiCheatMod.config.sendToWebhook ? "§aON" : "§cOFF")));
                }
        ).dimensions(cx + 80, height - 90, 140, 20).build());

        addDrawableChild(ButtonWidget.builder(
                Text.literal("Закрыть"),
                b -> close()
        ).dimensions(cx - 100, height - 55, 200, 20).build());
    }

    @Override
    public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
        // Свой тёмный фон — работает во всех версиях 1.21.x
        ctx.fill(0, 0, this.width, this.height, 0xC0000000);

        ctx.drawCenteredTextWithShadow(textRenderer, title, width / 2, 15, 0xFFFFFF);
        ctx.drawCenteredTextWithShadow(textRenderer,
                Text.literal("§7Порог: §f" + AntiCheatMod.config.suspicionThreshold
                        + " §7| Z: §f" + AntiCheatMod.config.speedZScoreThreshold
                        + " §7| Air: §f" + AntiCheatMod.config.airTicksThreshold),
                width / 2, 30, 0xAAAAAA);

        int y = 55;
        Map<UUID, PlayerData> data = AntiCheatMod.analyzer.getData();

        if (data.isEmpty()) {
            ctx.drawTextWithShadow(textRenderer, "§7Нет данных...", 20, y, 0xAAAAAA);
        }

        for (Map.Entry<UUID, PlayerData> e : data.entrySet()) {
            if (y > height - 110) break;
            PlayerData d = e.getValue();
            int color = d.suspicion > 5 ? 0xFF5555 : (d.suspicion > 2 ? 0xFFAA00 : 0x55FF55);
            String line = String.format("%s  susp=%.2f  avg=%.2f  air=%d  flag=%s",
                    e.getKey().toString().substring(0, 8), d.suspicion, d.avgSpeed, d.airTicks, d.lastFlag);
            ctx.drawTextWithShadow(textRenderer, line, 20, y, color);
            y += 12;
        }

        super.render(ctx, mouseX, mouseY, delta);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
