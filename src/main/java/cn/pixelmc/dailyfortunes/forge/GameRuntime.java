package cn.pixelmc.dailyfortunes.forge;

import static cn.pixelmc.dailyfortunes.service.FortuneBackend.*;

import cn.pixelmc.dailyfortunes.DailyFortunes;
import cn.pixelmc.dailyfortunes.service.FortuneRpcResponse;

import com.google.gson.*;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.*;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Slim multiplayer-only runtime backed by PixelMC Manager unified storage and PixelMC-Hub UI.
 * Singleplayer worlds have no embedded database and receive a gentle notice instead.
 */
@Mod.EventBusSubscriber(modid = DailyFortunes.ID)
public final class GameRuntime {
    private static volatile GameRuntime current;
    private final MinecraftServer server;
    private final Set<UUID> registered = new HashSet<>(), busy = new HashSet<>();
    private final Map<UUID, Long> next = new HashMap<>(), hubRates = new HashMap<>();
    private boolean bridgeReady, stopped;
    private long tickAt;

    private GameRuntime(MinecraftServer server) {
        this.server = server;
    }

    @SubscribeEvent
    public static void start(ServerStartedEvent e) {
        current = new GameRuntime(e.getServer());
        current.initialize();
    }

    private void initialize() {
        if (!server.isDedicatedServer()) return;
        try {
            Class<?> api = Class.forName("com.pixelmc.pixelmcmanager.api.ManagerBridgeApi");
            var storage = api.getMethod("registerStorage", String.class, String.class);
            api.getMethod("register", String.class, String.class, String.class, String.class)
                    .invoke(null, "dailyfortunes", "DailyFortunes", "1.0.0", "每日抽签,玩家签历,永久收藏,解签龛");
            storage.invoke(null, "dailyfortunes", JSON.toJson(storageManifest()));
            bridgeReady = true;
        } catch (NoSuchMethodException e) {
            System.err.println("[DailyFortunes] 当前 Manager 不支持统一存储注册，请升级到兼容版本。");
        } catch (Exception e) {
            System.err.println("[DailyFortunes] Manager 统一存储桥接未就绪，抽签暂不可用。");
        }
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent e) {
        if (current == null) return;
        current.stopped = true;
        current = null;
    }

    private static boolean real(ServerPlayer p) {
        if (p instanceof FakePlayer) return false;
        for (Class<?> type = p.getClass(); type != null; type = type.getSuperclass()) {
            String name = type.getName().toLowerCase(Locale.ROOT);
            if (name.contains("fakeplayer")
                    || name.contains("playerfake")
                    || name.contains("entityplayerfake")) return false;
        }
        return true;
    }

    @SubscribeEvent
    public static void login(PlayerEvent.PlayerLoggedInEvent e) {
        if (current != null
                && current.bridgeReady
                && e.getEntity() instanceof ServerPlayer p
                && real(p)) current.next.put(p.getUUID(), System.currentTimeMillis() + 10000);
    }

    @SubscribeEvent
    public static void logout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (current != null) {
            UUID id = e.getEntity().getUUID();
            current.registered.remove(id);
            current.busy.remove(id);
            current.next.remove(id);
            current.hubRates.remove(id);
        }
    }

    @SubscribeEvent
    public static void tick(TickEvent.ServerTickEvent e) {
        GameRuntime r = current;
        if (r == null || !r.bridgeReady || e.phase != TickEvent.Phase.END) return;
        long now = System.currentTimeMillis();
        if (now < r.tickAt) return;
        r.tickAt = now + 1000;
        for (ServerPlayer p : r.server.getPlayerList().getPlayers()) {
            if (!real(p)
                    || r.busy.contains(p.getUUID())
                    || now < r.next.getOrDefault(p.getUUID(), now + 10000)) continue;
            r.next.put(p.getUUID(), now + 5000);
            if (!r.registered.contains(p.getUUID()))
                r.run(
                        p,
                        () -> r.call(p, "login", p.getGameProfile().getName()),
                        v -> r.registered.add(p.getUUID()),
                        false);
            else
                r.run(
                        p,
                        () -> r.call(p, "pending"),
                        v -> {
                            for (JsonElement entry : v.getAsJsonArray("records")) {
                                JsonObject record = entry.getAsJsonObject();
                                if (s(record, "state").equals("unread")) {
                                    r.deliverUnread(p, record);
                                } else {
                                    // Legacy resolved record: archive directly into Hub instead of
                                    // dropping a physical paper slip into inventory.
                                    r.archiveDirect(p, record);
                                }
                            }
                        },
                        false);
        }
    }

    /** Hub calls arrive off-thread. All Minecraft identity/admission reads are marshalled here. */
    public static CompletableFuture<String> playerHub(UUID id, String action, JsonObject payload) {
        GameRuntime runtime = current;
        if (runtime == null || !runtime.bridgeReady)
            return CompletableFuture.failedFuture(new IllegalStateException("签历服务仅在联机服务器可用"));
        CompletableFuture<String> response = new CompletableFuture<>();
        try {
            runtime.server.execute(
                    () -> {
                        try {
                            ServerPlayer player = runtime.server.getPlayerList().getPlayer(id);
                            if (current != runtime
                                    || runtime.stopped
                                    || player == null
                                    || !real(player))
                                throw new IllegalStateException("玩家会话已失效，请重新打开");
                            try {
                                Class<?> manager =
                                        Class.forName(
                                                "com.pixelmc.pixelmcmanager.api.ManagerBridgeApi");
                                if (!Boolean.TRUE.equals(
                                        manager.getMethod("admitted", UUID.class).invoke(null, id)))
                                    throw new IllegalStateException("玩家尚未通过入服验证");
                            } catch (ClassNotFoundException standalone) {
                                /* Server connection supplies standalone identity. */
                            }
                            if (!runtime.registered.contains(id))
                                throw new IllegalStateException("签历正在加载，请稍后重试");
                            long now = System.nanoTime();
                            if (now < runtime.hubRates.getOrDefault(id, 0L))
                                throw new IllegalStateException("签历刷新过于频繁，请稍后重试");
                            runtime.hubRates.put(id, now + 250_000_000L);
                            runtime.call(player, "playerHub", action, payload)
                                    .orTimeout(20, TimeUnit.SECONDS)
                                    .whenComplete(
                                            (value, error) ->
                                                    runtime.server.execute(
                                                            () -> {
                                                                if (current != runtime
                                                                        || runtime.stopped
                                                                        || runtime.server
                                                                                        .getPlayerList()
                                                                                        .getPlayer(
                                                                                                id)
                                                                                != player)
                                                                    response.completeExceptionally(
                                                                            new IllegalStateException(
                                                                                    "玩家会话已失效，请重新打开"));
                                                                else if (error != null)
                                                                    response.completeExceptionally(
                                                                            new IllegalStateException(
                                                                                    safeError(
                                                                                            error)));
                                                                else
                                                                    response.complete(
                                                                            JSON.toJson(value));
                                                            }));
                        } catch (Exception invalid) {
                            response.completeExceptionally(
                                    new IllegalStateException(safeError(invalid)));
                        }
                    });
        } catch (RuntimeException stopped) {
            response.completeExceptionally(new IllegalStateException("签历服务尚未就绪"));
        }
        return response.orTimeout(25, TimeUnit.SECONDS)
                .exceptionallyCompose(
                        error ->
                                CompletableFuture.failedFuture(
                                        new IllegalStateException(safeError(error))));
    }

    private CompletableFuture<JsonObject> call(ServerPlayer p, String op, Object... args) {
        if (!bridgeReady)
            return CompletableFuture.failedFuture(new IllegalStateException("每日抽签仅在联机服务器可用。"));
        JsonArray a = new JsonArray();
        a.add(p.getUUID().toString());
        for (Object v : args) a.add(JSON.toJsonTree(v));
        JsonObject data = obj("args", a);
        try {
            Class<?> api = Class.forName("com.pixelmc.pixelmcmanager.api.ManagerBridgeApi");
            @SuppressWarnings("unchecked")
            CompletableFuture<String> f =
                    (CompletableFuture<String>)
                            api.getMethod("call", String.class, String.class, String.class)
                                    .invoke(null, "dailyfortunes", op, JSON.toJson(data));
            return f.thenApply(FortuneRpcResponse::decode);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(new IllegalStateException("Manager 未连接，稍后再试"));
        }
    }

    @FunctionalInterface
    private interface Operation {
        CompletableFuture<JsonObject> get();
    }

    private void run(ServerPlayer p, Operation job, Consumer<JsonObject> done, boolean report) {
        UUID id = p.getUUID();
        if (stopped || !real(p) || busy.contains(id)) {
            if (report) message(p, "操作处理中，请稍后再试");
            return;
        }
        busy.add(id);
        try {
            job.get()
                    .orTimeout(20, TimeUnit.SECONDS)
                    .whenComplete(
                            (value, error) ->
                                    server.execute(
                                            () -> {
                                                busy.remove(id);
                                                if (stopped
                                                        || server.getPlayerList().getPlayer(id)
                                                                != p) return;
                                                if (error != null) {
                                                    if (report) message(p, safeError(error));
                                                    return;
                                                }
                                                try {
                                                    done.accept(value);
                                                } catch (Exception ex) {
                                                    if (report) message(p, "数据暂不可用，请稍后重试");
                                                }
                                            }));
        } catch (Exception e) {
            busy.remove(id);
            if (report) message(p, "抽签服务暂不可用");
        }
    }

    private static String safeError(Throwable e) {
        while (e instanceof CompletionException && e.getCause() != null) e = e.getCause();
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) {
            String m = e.getMessage();
            if (m != null && !m.contains("jdbc:") && m.length() < 160) return m;
        }
        return "抽签服务暂不可用；资格和原签会保留，请稍后重试。";
    }

    private static void message(ServerPlayer p, String text) {
        p.sendSystemMessage(Component.literal(text).withStyle(ChatFormatting.GRAY));
    }

    private static GameRuntime ready(ServerPlayer p) {
        GameRuntime r = current;
        if (r == null || !r.bridgeReady) {
            message(p, "每日抽签仅在联机服务器可用。");
            return null;
        }
        if (!r.registered.contains(p.getUUID())) {
            message(p, "签历正在加载，请稍后再试。");
            return null;
        }
        return r;
    }

    public static void draw(ServerPlayer p) {
        GameRuntime r = ready(p);
        if (r == null) return;
        if (p.getInventory().getFreeSlot() < 0) {
            message(p, "请先留出一个背包空位。");
            return;
        }
        r.run(
                p,
                () -> r.call(p, "draw"),
                v -> {
                    r.deliverUnread(p, v.getAsJsonObject("record"));
                    message(p, "已得一签，持签前往解签龛解签。");
                },
                true);
    }

    private void deliverUnread(ServerPlayer p, JsonObject record) {
        String token = s(record, "token");
        for (int n = 0; n < p.getInventory().getContainerSize(); n++) {
            JsonObject old = FortuneItem.receipt(p.getInventory().getItem(n));
            if (old != null && s(old, "token").equals(token)) {
                p.getInventory().setItem(n, FortuneItem.stack(record));
                p.inventoryMenu.broadcastChanges();
                ack(p, record);
                return;
            }
        }
        if (p.getInventory().add(FortuneItem.stack(record))) {
            p.inventoryMenu.broadcastChanges();
            ack(p, record);
        }
    }

    private void archiveDirect(ServerPlayer p, JsonObject record) {
        call(p, "archive", s(record, "date"), s(record, "token"))
                .whenComplete(
                        (ignored, err) -> {
                            ack(p, record);
                            if (err == null) {
                                server.execute(
                                        () -> {
                                            if (!stopped
                                                    && server.getPlayerList().getPlayer(p.getUUID())
                                                            == p) {
                                                consume(p, record);
                                                FortuneNetwork.changed(p);
                                            }
                                        });
                            }
                        });
    }

    private void ack(ServerPlayer p, JsonObject record) {
        call(p, "ack", s(record, "date"), s(record, "token")).exceptionally(e -> null);
    }

    /**
     * Resolves an unread slip at the interpretation shrine, archives it straight into Hub without
     * spawning a paper slip item in inventory, and opens the interactive Skija reveal.
     */
    public static void resolve(ServerPlayer p, ItemStack item) {
        GameRuntime r = ready(p);
        if (r == null) return;
        JsonObject receipt = FortuneItem.receipt(item);
        if (receipt == null || !item.is(DailyFortunes.UNREAD.get())) {
            message(p, "请手持自己的未解之签。");
            return;
        }
        if (!s(receipt, "player").equals(p.getUUID().toString())) {
            message(p, "这支签不属于你。");
            return;
        }
        r.run(
                p,
                () ->
                        r.call(p, "resolve", s(receipt, "date"), s(receipt, "token"))
                                .thenCompose(
                                        v -> {
                                            JsonObject resolved = v.getAsJsonObject("record");
                                            return r.call(
                                                            p,
                                                            "archive",
                                                            s(resolved, "date"),
                                                            s(resolved, "token"))
                                                    .handle((archived, err) -> resolved);
                                        }),
                resolved -> {
                    r.consume(p, receipt);
                    r.ack(p, resolved);
                    FortuneNetwork.changed(p);
                    FortuneNetwork.send(p, "reveal", JSON.toJson(resolved));
                },
                true);
    }

    /** Legacy resolved fortune slips: archive cleanly and route straight to Hub's calendar. */
    public static void read(ServerPlayer p, ItemStack item) {
        GameRuntime r = ready(p);
        if (r == null) return;
        JsonObject receipt = FortuneItem.receipt(item);
        if (receipt == null) {
            FortuneNetwork.send(p, "open_hub", "{}");
            return;
        }
        if (s(receipt, "player").equals(p.getUUID().toString())) {
            r.run(
                    p,
                    () ->
                            r.call(p, "archive", s(receipt, "date"), s(receipt, "token"))
                                    .handle((v, err) -> obj()),
                    v -> {
                        r.consume(p, receipt);
                        FortuneNetwork.changed(p);
                        message(p, "旧签纸已归入旅人手册签历。");
                        FortuneNetwork.send(p, "open_hub", "{}");
                    },
                    true);
        } else {
            FortuneNetwork.send(p, "reveal", JSON.toJson(receipt));
        }
    }

    /**
     * Collection chest now routes directly to Hub's fortunes calendar (archiving any old slips).
     */
    public static void open(ServerPlayer p, BlockPos pos) {
        GameRuntime r = current;
        if (r == null || !r.bridgeReady) {
            FortuneNetwork.send(p, "open_hub", "{}");
            return;
        }
        if (!r.registered.contains(p.getUUID())) {
            FortuneNetwork.send(p, "open_hub", "{}");
            return;
        }
        List<JsonObject> legacySlips = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int slot = 0; slot < p.getInventory().getContainerSize(); slot++) {
            ItemStack stack = p.getInventory().getItem(slot);
            JsonObject record = FortuneItem.receipt(stack);
            if (stack.is(DailyFortunes.SLIP.get())
                    && record != null
                    && s(record, "player").equals(p.getUUID().toString())
                    && seen.add(s(record, "token"))) legacySlips.add(record);
        }
        if (legacySlips.isEmpty()) {
            FortuneNetwork.send(p, "open_hub", "{}");
            return;
        }
        r.run(
                p,
                () -> {
                    CompletableFuture<JsonObject> f = CompletableFuture.completedFuture(obj());
                    for (JsonObject record : legacySlips) {
                        f =
                                f.thenCompose(
                                        unused ->
                                                r.call(
                                                                p,
                                                                "archive",
                                                                s(record, "date"),
                                                                s(record, "token"))
                                                        .handle(
                                                                (res, err) -> {
                                                                    if (err == null) {
                                                                        r.server.execute(
                                                                                () -> {
                                                                                    if (r.server
                                                                                                    .getPlayerList()
                                                                                                    .getPlayer(
                                                                                                            p
                                                                                                                    .getUUID())
                                                                                            == p) {
                                                                                        r.consume(
                                                                                                p,
                                                                                                record);
                                                                                        FortuneNetwork
                                                                                                .changed(
                                                                                                        p);
                                                                                    }
                                                                                });
                                                                    }
                                                                    return obj();
                                                                }));
                    }
                    return f;
                },
                v -> FortuneNetwork.send(p, "open_hub", "{}"),
                false);
    }

    private void consume(ServerPlayer p, JsonObject receipt) {
        for (int n = 0; n < p.getInventory().getContainerSize(); n++) {
            ItemStack item = p.getInventory().getItem(n);
            JsonObject old = FortuneItem.receipt(item);
            if (old != null
                    && s(old, "token").equals(s(receipt, "token"))
                    && s(old, "player").equals(p.getUUID().toString()))
                p.getInventory().setItem(n, ItemStack.EMPTY);
        }
        p.inventoryMenu.broadcastChanges();
    }

    /** Kept for wire compatibility with older clients; chest calendar/display RPCs are retired. */
    public static void request(ServerPlayer p, String action, String value) {
        if ("calendar".equals(action)) FortuneNetwork.send(p, "open_hub", "{}");
    }

    @SubscribeEvent
    public static void commands(RegisterCommandsEvent e) {
        e.getDispatcher()
                .register(
                        Commands.literal("df")
                                .executes(
                                        c -> {
                                            message(
                                                    c.getSource().getPlayerOrException(),
                                                    "手持签筒右键抽签，持未解之签前往解签龛解签；解签后自动同步至旅人手册（按 H）签历。");
                                            return 1;
                                        }));
    }
}
