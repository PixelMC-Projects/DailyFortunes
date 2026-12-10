package cn.pixelmc.dailyfortunes;

import static cn.pixelmc.dailyfortunes.ServiceChecks.*;
import static cn.pixelmc.dailyfortunes.service.FortuneBackend.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;

import com.google.gson.*;

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** Season paper contract checks: settings, audit/undo, draw persistence, projections and backup. */
public final class SeasonPaperChecks {
    private static final class TestClock extends Clock {
        Instant now = Instant.parse("2026-12-10T04:00:00Z");
        final ZoneId zone;

        TestClock() {
            this(ZoneOffset.UTC);
        }

        TestClock(ZoneId zone) {
            this.zone = zone;
        }

        public ZoneId getZone() {
            return zone;
        }

        public Clock withZone(ZoneId next) {
            return Clock.fixed(now, next);
        }

        public Instant instant() {
            return now;
        }
    }

    private static String url(Path root) {
        return "jdbc:h2:file:"
                + root.resolve("fortunes").toAbsolutePath().toString().replace('\\', '/')
                + ";MODE=MySQL;NON_KEYWORDS=DAY;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE";
    }

    private static JsonObject settings(FortuneBackend backend) {
        return web(backend, "GET", "/state", obj(), Map.of()).getAsJsonObject("settings");
    }

    private static JsonObject saveSeasonPaper(FortuneBackend backend, Object value) {
        JsonObject current = settings(backend);
        JsonObject next = current.deepCopy();
        next.add("seasonPaper", JSON.toJsonTree(value));
        return web(
                        backend,
                        "POST",
                        "/settings",
                        obj("settings", next, "expectedRevision", l(current, "revision")),
                        Map.of())
                .getAsJsonObject("settings");
    }

    private static JsonObject hub(
            FortuneBackend backend, UUID player, String action, JsonObject body) {
        return rpc(backend, player, "playerHub", action, body);
    }

    private static void writeBackup(Path path, JsonObject data) throws Exception {
        String text = JSON.toJson(data);
        Files.writeString(path, text);
        Files.writeString(path.resolveSibling(path.getFileName() + ".sha256"), hash(text));
    }

    public static void main(String[] args) throws Exception {
        int before = checks;
        check(
                s(defaultSettings(), "seasonPaper").equals("none"),
                "defaultSettings includes seasonPaper=none");
        check(
                SEASON_PAPERS.equals(List.of("none", "winter_frost")),
                "seasonPaper allowlist matches contract");

        Path root = Path.of("build/checks/season-paper-" + UUID.randomUUID()).toAbsolutePath();
        TestClock clock = new TestClock();
        UUID player = UUID.randomUUID();
        String frostDay;
        String normalDay;
        JsonObject frostRecord;
        JsonObject normalRecord;
        Path backupPath;

        try (FortuneBackend backend = new FortuneBackend(url(root), "sa", "", root, clock)) {
            JsonObject initial = settings(backend);
            check(s(initial, "seasonPaper").equals("none"), "fresh state defaults seasonPaper");
            JsonObject login = rpc(backend, player, "login", "WinterPlayer");
            check(
                    s(login.getAsJsonObject("settings"), "seasonPaper").equals("none"),
                    "login exposes default seasonPaper");

            // Legacy DB compatibility: strip seasonPaper from df_settings directly.
            try (Connection c = DriverManager.getConnection(url(root), "sa", "")) {
                JsonObject legacy = initial.deepCopy();
                legacy.remove("seasonPaper");
                try (PreparedStatement ps =
                        c.prepareStatement("UPDATE df_settings SET payload=? WHERE id=1")) {
                    ps.setString(1, JSON.toJson(legacy));
                    ps.executeUpdate();
                }
            }
            JsonObject loadedLegacy = settings(backend);
            check(
                    s(loadedLegacy, "seasonPaper").equals("none"),
                    "legacy settings row auto-fills seasonPaper=none on read");
            JsonObject submitWithoutField = loadedLegacy.deepCopy();
            submitWithoutField.remove("seasonPaper");
            JsonObject savedLegacy =
                    web(
                                    backend,
                                    "POST",
                                    "/settings",
                                    obj(
                                            "settings",
                                            submitWithoutField,
                                            "expectedRevision",
                                            l(loadedLegacy, "revision")),
                                    Map.of())
                            .getAsJsonObject("settings");
            check(
                    s(savedLegacy, "seasonPaper").equals("none"),
                    "validateSettings auto-fills missing seasonPaper");
            JsonArray legacyAuditChanges =
                    web(backend, "GET", "/history", obj(), Map.of("type", "settings"))
                            .getAsJsonArray("rows")
                            .get(0)
                            .getAsJsonObject()
                            .getAsJsonArray("changes");
            check(
                    legacyAuditChanges.isEmpty(),
                    "saving legacy none setting does not emit spurious seasonPaper diff");

            // Reject invalid seasonPaper values.
            rejected(
                    () -> saveSeasonPaper(backend, "spring_bloom"),
                    "unknown seasonPaper value rejected");
            rejected(() -> saveSeasonPaper(backend, ""), "empty seasonPaper rejected");
            rejected(() -> saveSeasonPaper(backend, 123), "numeric seasonPaper rejected");
            rejected(() -> saveSeasonPaper(backend, true), "boolean seasonPaper rejected");
            check(
                    s(settings(backend), "seasonPaper").equals("none"),
                    "rejected writes preserve seasonPaper");

            // Save winter_frost, verify audit & selective undo.
            JsonObject enabledFrost = saveSeasonPaper(backend, "winter_frost");
            check(
                    s(enabledFrost, "seasonPaper").equals("winter_frost"),
                    "saveSettings persists winter_frost");
            JsonObject auditRow =
                    web(backend, "GET", "/history", obj(), Map.of("type", "settings"))
                            .getAsJsonArray("rows")
                            .get(0)
                            .getAsJsonObject();
            JsonArray auditChanges = auditRow.getAsJsonArray("changes");
            check(auditChanges.size() == 1, "settings audit records single seasonPaper diff");
            JsonObject diff = auditChanges.get(0).getAsJsonObject();
            check(
                    s(diff, "field").equals("seasonPaper")
                            && s(diff, "before").equals("none")
                            && s(diff, "after").equals("winter_frost")
                            && !s(diff, "afterStamp").isEmpty(),
                    "seasonPaper audit contains before, after and field stamp");

            // Change an unrelated setting (hover), then selectively undo seasonPaper.
            JsonObject beforeHover = settings(backend);
            JsonObject withHoverOff = beforeHover.deepCopy();
            withHoverOff.addProperty("hover", false);
            web(
                    backend,
                    "POST",
                    "/settings",
                    obj("settings", withHoverOff, "expectedRevision", l(beforeHover, "revision")),
                    Map.of());
            web(backend, "POST", "/undo", obj("id", s(auditRow, "id")), Map.of());
            JsonObject afterUndo = settings(backend);
            check(
                    s(afterUndo, "seasonPaper").equals("none") && !b(afterUndo, "hover"),
                    "selective undo restores seasonPaper without disturbing hover");

            // ABA conflict on seasonPaper must reject undo of earlier edit.
            saveSeasonPaper(backend, "winter_frost");
            String firstFrostAuditId =
                    s(
                            web(backend, "GET", "/history", obj(), Map.of("type", "settings"))
                                    .getAsJsonArray("rows")
                                    .get(0)
                                    .getAsJsonObject(),
                            "id");
            saveSeasonPaper(backend, "none");
            saveSeasonPaper(backend, "winter_frost");
            rejected(
                    () -> web(backend, "POST", "/undo", obj("id", firstFrostAuditId), Map.of()),
                    "ABA seasonPaper edit rejects undo of superseded audit");
            check(
                    s(settings(backend), "seasonPaper").equals("winter_frost"),
                    "seasonPaper stays winter_frost after rejected ABA undo");

            // Day 1 draw while winter_frost is active.
            frostRecord = rpc(backend, player, "draw").getAsJsonObject("record");
            frostDay = s(frostRecord, "date");
            check(
                    s(frostRecord, "paperStyle").equals("winter_frost"),
                    "draw writes paperStyle when seasonPaper is active");

            // Unread frost record must still not leak via Hub.
            JsonObject unreadSnap = hub(backend, player, "snapshot", obj());
            check(
                    s(unreadSnap, "todayState").equals("unread")
                            && unreadSnap.get("todayRecord").isJsonNull(),
                    "unread seasonal draw remains hidden in Hub");

            // Recover, resolve, ack, archive preserve paperStyle permanently.
            JsonObject recovered =
                    rpc(backend, player, "recover", frostDay, UUID.randomUUID().toString())
                            .getAsJsonObject("record");
            check(
                    s(recovered, "paperStyle").equals("winter_frost"),
                    "recover preserves paperStyle");
            JsonObject resolved =
                    rpc(backend, player, "resolve", frostDay, s(recovered, "token"))
                            .getAsJsonObject("record");
            check(s(resolved, "paperStyle").equals("winter_frost"), "resolve preserves paperStyle");
            JsonObject readTodaySnap = hub(backend, player, "snapshot", obj());
            check(
                    s(readTodaySnap.getAsJsonObject("todayRecord"), "paperStyle")
                            .equals("winter_frost"),
                    "hub snapshot todayRecord forwards paperStyle after resolve");
            rpc(backend, player, "ack", frostDay, s(resolved, "token"));
            JsonObject archived =
                    rpc(backend, player, "archive", frostDay, s(resolved, "token"))
                            .getAsJsonObject("record");
            check(s(archived, "paperStyle").equals("winter_frost"), "archive preserves paperStyle");

            // Feature frost record in Hub.
            String rev = s(hub(backend, player, "snapshot", obj()), "revision");
            JsonObject featuredSnap =
                    hub(backend, player, "feature", obj("date", frostDay, "expectedRevision", rev));
            check(
                    s(featuredSnap.getAsJsonObject("featuredRecord"), "paperStyle")
                            .equals("winter_frost"),
                    "hub featuredRecord forwards paperStyle");

            // Turn off seasonPaper and draw on Day 2.
            saveSeasonPaper(backend, "none");
            clock.now = clock.now.plus(Duration.ofDays(1));
            normalRecord = rpc(backend, player, "draw").getAsJsonObject("record");
            normalDay = s(normalRecord, "date");
            check(
                    !normalRecord.has("paperStyle"),
                    "draw omits paperStyle when seasonPaper is none");
            rpc(backend, player, "resolve", normalDay, s(normalRecord, "token"));
            rpc(backend, player, "archive", normalDay, s(normalRecord, "token"));

            // Verify Hub projections for both frost (retained) and normal (absent) records.
            JsonObject hubSnap = hub(backend, player, "snapshot", obj());
            check(
                    !hubSnap.getAsJsonObject("todayRecord").has("paperStyle"),
                    "normal hub todayRecord omits paperStyle");
            check(
                    s(hubSnap.getAsJsonObject("featuredRecord"), "paperStyle")
                            .equals("winter_frost"),
                    "turning off seasonPaper keeps featured historical paperStyle");
            JsonArray hubRecent = hubSnap.getAsJsonArray("recent");
            check(hubRecent.size() == 2, "hub recent contains both days");
            check(
                    !hubRecent.get(0).getAsJsonObject().has("paperStyle")
                            && s(hubRecent.get(1).getAsJsonObject(), "paperStyle")
                                    .equals("winter_frost"),
                    "hub recent differentiates normal and seasonal records");
            JsonArray hubCal =
                    hub(backend, player, "calendar", obj("month", frostDay.substring(0, 7)))
                            .getAsJsonArray("records");
            check(
                    s(hubCal.get(0).getAsJsonObject(), "paperStyle").equals("winter_frost")
                            && !hubCal.get(1).getAsJsonObject().has("paperStyle"),
                    "hub calendar forwards paperStyle only for seasonal records");
            check(
                    s(hub(backend, player, "read", obj("date", frostDay)), "paperStyle")
                                    .equals("winter_frost")
                            && !hub(backend, player, "read", obj("date", normalDay))
                                    .has("paperStyle"),
                    "hub read forwards paperStyle accurately");

            // Verify publicRecord projections: admin /calendar, /fortune recentDraws, rpc display.
            JsonObject adminCal =
                    web(
                            backend,
                            "GET",
                            "/calendar",
                            obj(),
                            Map.of("player", player.toString(), "month", frostDay.substring(0, 7)));
            JsonArray adminRecords = adminCal.getAsJsonArray("records");
            check(
                    adminRecords.size() == 2
                            && s(adminRecords.get(0).getAsJsonObject(), "paperStyle")
                                    .equals("winter_frost")
                            && !adminRecords.get(0).getAsJsonObject().has("token")
                            && !adminRecords.get(1).getAsJsonObject().has("paperStyle"),
                    "publicRecord preserves paperStyle and strips token in admin calendar");
            JsonObject displayFrost =
                    rpc(backend, player, "display", frostDay).getAsJsonObject("record");
            check(
                    s(displayFrost, "paperStyle").equals("winter_frost")
                            && !displayFrost.has("token"),
                    "rpc display preserves paperStyle without token");
            JsonObject fortuneDetail =
                    web(
                            backend,
                            "GET",
                            "/fortune",
                            obj(),
                            Map.of("id", s(frostRecord, "fortuneId")));
            boolean foundFrostInRecent = false;
            for (JsonElement element : fortuneDetail.getAsJsonArray("recentDraws")) {
                JsonObject draw = element.getAsJsonObject();
                if (s(draw, "date").equals(frostDay)) {
                    foundFrostInRecent =
                            s(draw, "paperStyle").equals("winter_frost") && !draw.has("token");
                }
            }
            check(foundFrostInRecent, "fortune recentDraws preserves paperStyle");

            // Verify communityRecord projections (featured fortune on profile cards).
            try (Connection c = DriverManager.getConnection(url(root), "sa", "")) {
                backend.attachPlatform(
                        req -> {
                            throw new IllegalStateException("read uses supplied connection");
                        });
                JsonObject choices = backend.communityChoices(c, player, 0, Long.MAX_VALUE, 0, 10);
                JsonArray rows = choices.getAsJsonArray("rows");
                check(rows.size() == 2, "communityChoices returns both archived records");
                JsonObject normalChoice = rows.get(0).getAsJsonObject();
                JsonObject frostChoice = rows.get(1).getAsJsonObject();
                check(
                        !normalChoice.has("paperStyle")
                                && normalChoice
                                        .keySet()
                                        .equals(
                                                Set.of(
                                                        "id",
                                                        "recordId",
                                                        "date",
                                                        "obtainedAt",
                                                        "status",
                                                        "title",
                                                        "grade",
                                                        "poem")),
                        "normal communityRecord keeps original 8-field allowlist");
                check(
                        s(frostChoice, "paperStyle").equals("winter_frost")
                                && frostChoice
                                        .keySet()
                                        .equals(
                                                Set.of(
                                                        "id",
                                                        "recordId",
                                                        "date",
                                                        "obtainedAt",
                                                        "status",
                                                        "title",
                                                        "grade",
                                                        "poem",
                                                        "paperStyle")),
                        "seasonal communityRecord appends paperStyle");
                JsonObject directFrost = backend.communityChoice(c, player, frostDay, false);
                check(
                        directFrost != null && directFrost.equals(frostChoice),
                        "communityChoice forwards paperStyle");
                JsonObject byIdFrost =
                        backend.communityChoiceById(c, player, s(frostChoice, "recordId"), false);
                check(
                        byIdFrost != null && byIdFrost.equals(frostChoice),
                        "communityChoiceById forwards paperStyle");
                backend.attachPlatform(null);
            }

            // Backup verification: valid seasonal backup, legacy backup, and invalid tampering.
            String backupFile = s(web(backend, "POST", "/backup", obj(), Map.of()), "file");
            backupPath = root.resolve("backups").resolve(backupFile);
            check(
                    b(
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", backupFile)),
                            "verified"),
                    "backup with seasonPaper audit and paperStyle records passes verification");

            JsonObject originalBackup =
                    JsonParser.parseString(Files.readString(backupPath)).getAsJsonObject();

            // Tampered record paperStyle rejected.
            JsonObject badRecordPaper = originalBackup.deepCopy();
            badRecordPaper
                    .getAsJsonArray("records")
                    .get(0)
                    .getAsJsonObject()
                    .addProperty("paperStyle", "evil_paper");
            Path badRecordPath = root.resolve("backups").resolve("dailyfortunes-999-aaaaaaaa.json");
            writeBackup(badRecordPath, badRecordPaper);
            rejected(
                    () ->
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", badRecordPath.getFileName().toString())),
                    "backup with unknown record paperStyle rejected");

            // Non-string record paperStyle rejected.
            JsonObject badRecordType = originalBackup.deepCopy();
            badRecordType
                    .getAsJsonArray("records")
                    .get(0)
                    .getAsJsonObject()
                    .addProperty("paperStyle", 42);
            Path badTypePath = root.resolve("backups").resolve("dailyfortunes-999-bbbbbbbb.json");
            writeBackup(badTypePath, badRecordType);
            rejected(
                    () ->
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", badTypePath.getFileName().toString())),
                    "backup with non-string record paperStyle rejected");

            // Empty string and none paperStyle in backup records accepted.
            JsonObject emptyPaperBackup = originalBackup.deepCopy();
            emptyPaperBackup
                    .getAsJsonArray("records")
                    .get(1)
                    .getAsJsonObject()
                    .addProperty("paperStyle", "");
            Path emptyPaperPath =
                    root.resolve("backups").resolve("dailyfortunes-999-cccccccc.json");
            writeBackup(emptyPaperPath, emptyPaperBackup);
            check(
                    b(
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", emptyPaperPath.getFileName().toString())),
                            "verified"),
                    "backup with empty record paperStyle accepted");

            // Invalid settings.seasonPaper in backup rejected.
            JsonObject badSettingsPaper = originalBackup.deepCopy();
            badSettingsPaper.getAsJsonObject("settings").addProperty("seasonPaper", "autumn_gold");
            Path badSettingsPath =
                    root.resolve("backups").resolve("dailyfortunes-999-dddddddd.json");
            writeBackup(badSettingsPath, badSettingsPaper);
            rejected(
                    () ->
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", badSettingsPath.getFileName().toString())),
                    "backup with unknown settings.seasonPaper rejected");

            // Legacy backup missing settings.seasonPaper accepted.
            JsonObject legacyBackup = originalBackup.deepCopy();
            legacyBackup.getAsJsonObject("settings").remove("seasonPaper");
            Path legacyBackupPath =
                    root.resolve("backups").resolve("dailyfortunes-999-eeeeeeee.json");
            writeBackup(legacyBackupPath, legacyBackup);
            check(
                    b(
                            web(
                                    backend,
                                    "GET",
                                    "/backup/verify",
                                    obj(),
                                    Map.of("file", legacyBackupPath.getFileName().toString())),
                            "verified"),
                    "legacy backup without settings.seasonPaper accepted");
        }

        // Restore into an empty database preserves paperStyle and seasonPaper.
        Path restoredRoot = root.resolve("restored");
        try (FortuneBackend restored =
                new FortuneBackend(url(restoredRoot), "sa", "", restoredRoot, clock)) {
            check(
                    b(restored.restoreEmpty(backupPath, "RESTORE-EMPTY-DAILYFORTUNES"), "restored"),
                    "seasonal backup restores into empty DB");
            check(
                    s(settings(restored), "seasonPaper").equals("none"),
                    "restored settings preserve seasonPaper");
            check(
                    s(hub(restored, player, "read", obj("date", frostDay)), "paperStyle")
                            .equals("winter_frost"),
                    "restored seasonal record retains paperStyle");
            check(
                    !hub(restored, player, "read", obj("date", normalDay)).has("paperStyle"),
                    "restored normal record keeps paperStyle absent");
        }

        System.out.println("Season paper checks passed: " + (checks - before));
    }
}
