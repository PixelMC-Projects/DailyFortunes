package cn.pixelmc.dailyfortunes;

import static cn.pixelmc.dailyfortunes.ServiceChecks.*;
import static cn.pixelmc.dailyfortunes.service.FortuneBackend.*;

import cn.pixelmc.dailyfortunes.service.FortuneBackend;
import com.google.gson.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;

/** Normal business entry points plus isolated source-deletion and trusted read projections. */
public final class PortReadModelChecks {
  private static final class TestClock extends Clock {
    Instant now = Instant.parse("2026-11-07T00:00:00Z");
    public ZoneId getZone() { return ZoneOffset.UTC; }
    public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    public Instant instant() { return now; }
  }

  @FunctionalInterface
  private interface CheckedAction { void run() throws Exception; }

  private static void refused(CheckedAction action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError(label);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      check(true, label);
    }
  }

  private static void only(FortuneBackend backend, int selected) {
    JsonObject file = web(backend, "GET", "/config/export", obj(), Map.of());
    for (JsonElement element : file.getAsJsonArray("fortunes")) {
      JsonObject fortune = element.getAsJsonObject();
      fortune.addProperty("enabled", i(fortune, "id") == selected);
    }
    JsonObject preview = web(backend, "POST", "/config/preview", obj("file", file), Map.of());
    web(backend, "POST", "/config/import", obj("file", file, "checksum", s(preview, "checksum")), Map.of());
  }

  private static JsonObject archive(FortuneBackend backend, UUID player) {
    JsonObject receipt = rpc(backend, player, "draw").getAsJsonObject("record");
    rpc(backend, player, "resolve", s(receipt, "date"), s(receipt, "token"));
    return rpc(backend, player, "archive", s(receipt, "date"), s(receipt, "token")).getAsJsonObject("record");
  }

  public static void main(String[] args) throws Exception {
    int before = checks;
    Path folder = Path.of("build/checks/port-read-model-" + UUID.randomUUID()).toAbsolutePath();
    String url = "jdbc:h2:file:" + folder.resolve("fortunes").toString().replace('\\', '/')
        + ";MODE=MySQL;NON_KEYWORDS=DAY;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE";
    UUID player = UUID.randomUUID(), other = UUID.randomUUID();
    TestClock clock = new TestClock();
    try (FortuneBackend backend = new FortuneBackend(url, "sa", "", folder, clock)) {
      rpc(backend, player, "login", "PortPlayer");
      rpc(backend, other, "login", "OtherPlayer");
      check(backend.archivedKindCount(player) == 0 && backend.archivedKindCounts().isEmpty(), "Known empty distinct aggregate");
      only(backend, 1);
      JsonObject first = archive(backend, player);
      clock.now = clock.now.plus(Duration.ofDays(1));
      archive(backend, player);
      check(backend.archivedKindCount(player) == 1, "Repeated archived fortune counts one kind");
      only(backend, 2);
      clock.now = clock.now.plus(Duration.ofDays(1));
      JsonObject latest = archive(backend, player);
      only(backend, 3);
      clock.now = clock.now.plus(Duration.ofDays(1));
      JsonObject unread = rpc(backend, player, "draw").getAsJsonObject("record");
      rpc(backend, other, "draw");
      Map<UUID, Long> counts = backend.archivedKindCounts();
      check(counts.equals(Map.of(player, 2L)) && backend.archivedKindCount(player) == 2, "Aggregate matches archived-only distinct kinds");
      check(backend.archivedKindCount(other) == 0, "Unread other player does not enter aggregate");
      JsonObject snapshot = rpc(backend, player, "playerHub", "snapshot", obj());
      check(l(snapshot, "archiveCount") == 3, "Legacy archiveCount keeps record-count meaning");

      try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
        refused(() -> backend.communityChoices(connection, player, 0, Long.MAX_VALUE, 0, 2), "Community read requires managed attachment");
        backend.attachPlatform(request -> { throw new IllegalStateException("Read projection must use supplied transaction"); });
        JsonObject page = backend.communityChoices(connection, player, 0, Long.MAX_VALUE, 0, 2);
        check(l(page, "total") == 3 && page.getAsJsonArray("rows").size() == 2 && b(page, "hasMore"), "Community reads full total then bounded page");
        JsonObject latestPublic = page.getAsJsonArray("rows").get(0).getAsJsonObject();
        check(s(latestPublic, "date").equals(s(latest, "date")), "Community order uses original obtained timestamp descending");
        check(latestPublic.keySet().equals(Set.of("id", "recordId", "date", "obtainedAt", "status", "title", "grade", "poem")), "Community exact public allowlist");
        check(l(latestPublic, "obtainedAt") == l(latest, "at"), "Community retains real draw milliseconds");
        check(!page.toString().contains(s(unread, "token")) && !page.toString().contains(s(latest, "token")), "Community excludes physical validity tokens");
        JsonObject second = backend.communityChoices(connection, player, 0, Long.MAX_VALUE, 1, 2);
        check(l(second, "total") == 3 && second.getAsJsonArray("rows").size() == 1 && !b(second, "hasMore"), "Community subsequent page stays complete");
        check(s(second.getAsJsonArray("rows").get(0).getAsJsonObject(), "date").equals(s(first, "date")), "Stable page contains oldest owned record");
        JsonObject range = backend.communityChoices(connection, player, l(latest, "at"), l(latest, "at"), 0, 2);
        check(l(range, "total") == 1, "Inclusive authoritative archive time range");
        check(l(backend.communityChoices(connection, other, 0, Long.MAX_VALUE, 0, 2), "total") == 0, "Community query isolates player UUID");
        check(backend.communityChoice(connection, other, s(latest, "date"), false) == null, "Foreign archived date cannot be selected");
        check(backend.communityChoice(connection, player, s(unread, "date"), false) == null, "Unread result absent from public detail");
        check(backend.communityChoiceById(connection, player, s(latestPublic, "recordId"), false).equals(latestPublic), "Exact source event identity resolves");
        check(backend.communityChoiceById(connection, player, s(latest, "date") + ":0", false) == null, "Mismatched obtained timestamp cannot resolve");
        check(backend.communityChoiceById(connection, player, "invalid", false) == null, "Malformed event is unavailable");
        refused(() -> backend.communityChoices(connection, player, 0, Long.MAX_VALUE, -1, 2), "Negative page rejected");
        refused(() -> backend.communityChoices(connection, player, 0, Long.MAX_VALUE, 0, 101), "Unbounded page rejected");
        refused(() -> backend.communityChoices(connection, player, 10, 9, 0, 2), "Inverted time range rejected");
        connection.setAutoCommit(false);
        check(backend.communityChoice(connection, player, s(latest, "date"), true).equals(latestPublic), "Detail supports caller transaction lock");
        connection.rollback();
        backend.attachPlatform(null);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM df_records WHERE player=? AND day=?")) {
          delete.setString(1, player.toString());
          delete.setString(2, s(latest, "date"));
          delete.executeUpdate();
          connection.commit();
        }
      }
      check(backend.archivedKindCount(player) == 1 && backend.archivedKindCounts().equals(Map.of(player, 1L)), "Source deletion lowers distinct aggregate");
      JsonObject physical = rpc(backend, player, "read", s(first, "date"), s(first, "token")).getAsJsonObject("record");
      check(s(physical, "token").equals(s(first, "token")), "Read projections preserve original receipt validity");
      check(FortuneBackend.VERSION.equals("0.4.0-hub.3"), "Embedded backend version matches gameplay candidate");
    }
    System.out.println("Port read-model checks passed: " + (checks - before));
  }
}
