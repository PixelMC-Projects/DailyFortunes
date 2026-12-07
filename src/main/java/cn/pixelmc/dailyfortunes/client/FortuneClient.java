package cn.pixelmc.dailyfortunes.client;

import static cn.pixelmc.dailyfortunes.service.FortuneBackend.*;

import cn.pixelmc.dailyfortunes.DailyFortunes;
import cn.pixelmc.dailyfortunes.forge.FortuneItem;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Slim client listener: keeps 3D barrel art profile reload and routes reveal / calendar actions
 * directly to PixelMC-Hub's Skija UI with graceful chat fallback when Hub is absent.
 */
@Mod.EventBusSubscriber(
        modid = DailyFortunes.ID,
        value = Dist.CLIENT,
        bus = Mod.EventBusSubscriber.Bus.MOD)
public final class FortuneClient {
    public static ResourceLocation texture(String path) {
        return new ResourceLocation(DailyFortunes.ID, "textures/" + path + ".png");
    }

    @SubscribeEvent
    public static void reload(RegisterClientReloadListenersEvent e) {
        e.registerReloadListener(
                (net.minecraft.server.packs.resources.ResourceManagerReloadListener)
                        ClientArtProfile::reload);
    }

    public static void receive(String type, String json) {
        try {
            JsonObject data = JsonParser.parseString(json).getAsJsonObject();
            HubInvalidation.received(type, data);
            if ("changed".equals(type)) return;
            if ("reveal".equals(type) || "read".equals(type)) {
                if (!HubInvalidation.openReveal(json)) fallbackRevealInChat(data);
            } else if ("open_hub".equals(type) || "calendar".equals(type)) {
                if (!HubInvalidation.openFortunesPage()) {
                    var player = Minecraft.getInstance().player;
                    if (player != null)
                        player.displayClientMessage(
                                Component.literal("请安装 PixelMC-Hub 并按 [H] 打开旅人手册查看签历。")
                                        .withStyle(ChatFormatting.GRAY),
                                false);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void fallbackRevealInChat(JsonObject data) {
        var player = Minecraft.getInstance().player;
        if (player == null) return;
        JsonObject f = data.has("snapshot") ? data.getAsJsonObject("snapshot") : data;
        if (f == null || !f.has("title")) return;
        String grade = s(f, "grade");
        player.displayClientMessage(
                Component.literal("【今日解签】" + s(f, "title") + " · " + grade)
                        .withStyle(st -> st.withColor(FortuneItem.gradeColor(grade))),
                false);
        if (f.has("poem") && f.get("poem").isJsonArray()) {
            StringBuilder poem = new StringBuilder();
            for (JsonElement line : f.getAsJsonArray("poem")) {
                if (!poem.isEmpty()) poem.append("  ");
                poem.append(line.getAsString());
            }
            player.displayClientMessage(
                    Component.literal(poem.toString()).withStyle(ChatFormatting.WHITE), false);
        }
        String interpretation = s(f, "interpretation");
        if (!interpretation.isEmpty())
            player.displayClientMessage(
                    Component.literal(interpretation).withStyle(ChatFormatting.GRAY), false);
    }

    private FortuneClient() {}
}
