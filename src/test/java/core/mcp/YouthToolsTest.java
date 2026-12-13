package core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import core.HOModelBuilder;
import core.gui.theme.ThemeManager;
import core.model.HOModel;
import core.model.HOVerwaltung;
import core.model.enums.MatchType;
import core.model.player.IMatchRoleID;
import core.net.ChppWriteService;
import module.youth.YouthPlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class YouthToolsTest {

    private HOModel model;

    @BeforeEach
    void academy() {
        model = new HOModelBuilder().hrfId(42).build();
        model.getBasics().setTeamId(1000);
        model.getBasics().setYouthTeamId(2000);
        for (var id = 1; id <= 13; id++) {
            model.addYouthPlayer(youthPlayer(id, -1, 0));
        }
        model.addYouthPlayer(youthPlayer(20, 2, 0));  // injured two weeks
        model.addYouthPlayer(youthPlayer(21, -1, 3)); // suspended
        HOVerwaltung.instance().setModel(model);
    }

    @AfterEach
    void forgetStoredYouthPlayers() {
        // reading the squad files the players' development in the test database
        // the players are born with hrf id 0, the model's HRF is 42
        core.db.DBManager.instance().storeYouthPlayers(0, java.util.List.of());
        core.db.DBManager.instance().storeYouthPlayers(42, java.util.List.of());
    }

    private static YouthPlayer youthPlayer(int id, int injuryLevel, int cards) {
        final var p = new YouthPlayer();
        p.setId(id);
        p.setFirstName("Youth");
        p.setNickName("");
        p.setLastName("No" + id);
        p.setInjuryLevel(injuryLevel);
        p.setCards(cards);
        for (final var skillId : YouthPlayer.skillIds) {
            p.setSkillInfo(new module.youth.YouthSkillInfo(skillId));
        }
        return p;
    }

    private static JsonObject spec(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void sendMatchOrder_refusesAYouthMatchType() {
        final var sendTool = LineupTools.tools().stream()
                .filter(t -> t.name().equals("send_match_order")).findFirst().orElseThrow();
        final var a = spec("{\"matchId\": 1, \"matchType\": 100}");
        final var handler = sendTool.handler();
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> handler.call(a))
                .withMessageContaining("send_youth_match_order");
    }

    @Test
    void youthLineup_serialisesTheOrderByYouthIds() throws McpToolException {
        final var lineup = YouthTools.youthLineup(spec("""
                {"positions": [{"roleId": 100, "playerId": 1}, {"roleId": 101, "playerId": 2, "behaviour": 1},
                               {"roleId": 111, "playerId": 3}],
                 "bench": [{"roleId": 200, "playerId": 4}],
                 "tactic": 0, "attitude": 1, "captainId": 2, "setPiecesTakerId": 3,
                 "penaltyTakers": [3, 2]}"""), model);

        final var order = LineupTools.orderOf(lineup);

        assertThat(order.getAsJsonArray("positions")).hasSize(3);
        final var rightBack = slot(order.getAsJsonArray("positions"), IMatchRoleID.rightBack);
        assertThat(rightBack.get("playerId").getAsInt()).isEqualTo(2);
        assertThat(rightBack.get("behaviour").getAsInt()).isEqualTo(IMatchRoleID.OFFENSIVE);
        assertThat(slot(order.getAsJsonArray("bench"), IMatchRoleID.substGK1).get("playerId").getAsInt())
                .isEqualTo(4);
        assertThat(order.get("captainId").getAsInt()).isEqualTo(2);
        assertThat(order.get("setPiecesTakerId").getAsInt()).isEqualTo(3);
        assertThat(order.get("attitude").getAsInt()).isEqualTo(1);
        // CHPP wants all 11 kicker slots, padded with id 0.
        assertThat(JsonParser.parseString(lineup.toJson()).getAsJsonObject().getAsJsonArray("kickers"))
                .hasSize(11);
    }

    private static JsonObject slot(JsonArray slots, int roleId) {
        for (final var e : slots) {
            if (e.getAsJsonObject().get("roleId").getAsInt() == roleId) {
                return e.getAsJsonObject();
            }
        }
        throw new AssertionError("no slot " + roleId + " in " + slots);
    }

    @Test
    void youthLineup_refusesWhatHattrickWouldNotTake() {
        assertRefused(McpToolException.class, "no youth player with id 999",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 999}]}");
        assertRefused(IllegalArgumentException.class, "twice",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 1}, {\"roleId\": 101, \"playerId\": 1}]}");
        assertRefused(IllegalArgumentException.class, "roleId is 100-113",
                "{\"positions\": [{\"roleId\": 200, \"playerId\": 1}]}");
        assertRefused(IllegalArgumentException.class, "not in positions",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 1}], \"captainId\": 2}");
        assertRefused(IllegalArgumentException.class, "already on the pitch",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 1}], \"bench\": [{\"roleId\": 200, \"playerId\": 1}]}");
        final var twelve = new StringBuilder("{\"positions\": [");
        for (var i = 0; i < 12; i++) {
            twelve.append(i > 0 ? "," : "").append("{\"roleId\": ").append(100 + i)
                    .append(", \"playerId\": ").append(i + 1).append('}');
        }
        assertRefused(IllegalArgumentException.class, "1 to 11", twelve.append("]}").toString());
    }

    private void assertRefused(Class<? extends Exception> type, String message, String json) {
        final var order = spec(json);
        assertThatExceptionOfType(type)
                .isThrownBy(() -> YouthTools.youthLineup(order, model))
                .withMessageContaining(message);
    }

    @Test
    void youthLineup_refusesInjuredAndSuspendedUnlessAllowed() throws McpToolException {
        assertRefused(McpToolException.class, "injured",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 20}]}");
        assertRefused(McpToolException.class, "suspended",
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 21}]}");
        final var lineup = YouthTools.youthLineup(spec(
                "{\"positions\": [{\"roleId\": 100, \"playerId\": 20}], \"allowUnavailable\": true}"), model);
        assertThat(java.util.Objects.requireNonNull(lineup.getPositionById(IMatchRoleID.keeper))
                .getPlayerId()).isEqualTo(20);
    }

    @Test
    void youthAvatars_reportsWhichPlayersHaveAStoredAvatar() throws Exception {
        final var avatar = ThemeManager.youthPlayerAvatarFile(1);
        Files.createDirectories(avatar.getParent());
        Files.write(avatar, new byte[]{1, 2, 3});
        try {
            final var tool = YouthTools.tools().stream()
                    .filter(t -> t.name().equals("get_youth_avatars")).findFirst().orElseThrow();

            final var out = tool.handler().call(new JsonObject());

            assertThat(out.get("count").getAsInt()).isEqualTo(15);
            assertThat(out.get("stored").getAsInt()).isEqualTo(1);
            final var rows = out.getAsJsonArray("players");
            final var first = rows.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(r -> r.get("id").getAsInt() == 1).findFirst().orElseThrow();
            assertThat(first.get("stored").getAsBoolean()).isTrue();
            assertThat(first.get("bytes").getAsLong()).isEqualTo(3);
            final var second = rows.asList().stream().map(JsonElement::getAsJsonObject)
                    .filter(r -> r.get("id").getAsInt() == 2).findFirst().orElseThrow();
            assertThat(second.get("stored").getAsBoolean()).isFalse();
            assertThat(second.has("bytes")).isFalse();
        } finally {
            Files.deleteIfExists(avatar);
        }
    }

    private static com.google.gson.JsonObject squad(String args) throws Exception {
        final var tool = YouthTools.tools().stream()
                .filter(t -> t.name().equals("get_youth_squad")).findFirst().orElseThrow();
        return tool.handler().call(com.google.gson.JsonParser.parseString(args).getAsJsonObject());
    }

    @Test
    void youthSquad_withoutIncludeReportsHasNoComments() throws Exception {
        final var first = squad("{}").getAsJsonArray("players").get(0).getAsJsonObject();

        assertThat(first.has("trainerReports")).isFalse();
        assertThat(first.has("scoutComments")).isFalse();
        assertThat(first.has("potential")).isFalse();
    }

    @Test
    void youthSquad_includeReportsAddsTheCommentsOfEveryPlayer() throws Exception {
        final var out = squad("{\"includeReports\": true}");

        assertThat(out.get("count").getAsInt()).isEqualTo(15);
        for (final var row : out.getAsJsonArray("players")) {
            final var player = row.getAsJsonObject();
            assertThat(player.has("potential")).isTrue();
            assertThat(player.has("minimumOverallSkillsLevel")).isTrue();
            assertThat(player.get("scoutComments").isJsonArray()).isTrue();
            assertThat(player.get("trainerReports").isJsonArray()).isTrue();
        }
    }

    @Test
    void youthSquad_sinceDateInTheFutureLeavesNoTrainerReports() throws Exception {
        final var out = squad("{\"includeReports\": true, \"sinceDate\": \"2999-01-01\"}");

        for (final var row : out.getAsJsonArray("players")) {
            assertThat(row.getAsJsonObject().getAsJsonArray("trainerReports")).isEmpty();
        }
    }

    private static final int REPORTED_PLAYER = 910_000_100;

    /** One more youth player with two stored coach reports, 2026-11-01 and 2026-11-10 12:00. */
    private void aPlayerWithTwoReports() {
        final var id = REPORTED_PLAYER;
        final var early = new module.youth.YouthTrainerComment();
        early.setYouthPlayerId(id);
        early.setReportDate(core.util.HODateTime.fromHT("2026-11-01 10:00:00"));
        early.setReportType(1);
        early.setText("early");
        final var late = new module.youth.YouthTrainerComment();
        late.setYouthPlayerId(id);
        late.setReportDate(core.util.HODateTime.fromHT("2026-11-10 12:00:00"));
        late.setReportType(1);
        late.setText("late");
        core.db.DBManager.instance().storeYouthTrainerComments(java.util.List.of(early, late));
        model.addYouthPlayer(youthPlayer(id, -1, 0));
    }

    private static int reportsSince(String sinceDate) throws Exception {
        final var out = squad("{\"includeReports\": true, \"sinceDate\": \"" + sinceDate + "\"}");

        return out.getAsJsonArray("players").asList().stream().map(JsonElement::getAsJsonObject)
                .filter(p -> p.get("id").getAsInt() == REPORTED_PLAYER).findFirst().orElseThrow()
                .getAsJsonArray("trainerReports").size();
    }

    @Test
    void youthSquad_sinceDateKeepsTheReportsFromThatMomentOn() throws Exception {
        aPlayerWithTwoReports();

        assertThat(reportsSince("2026-10-01")).isEqualTo(2);
        assertThat(reportsSince("2026-11-10")).isEqualTo(1);
        assertThat(reportsSince("2026-11-10 12:00:00")).isEqualTo(1); // the boundary is inclusive
        assertThat(reportsSince("2026-11-10 12:00:01")).isZero();
    }

    @Test
    void youthSquad_aBadSinceDateIsRefusedWithOrWithoutIncludeReports() {
        assertThatExceptionOfType(McpToolException.class)
                .isThrownBy(() -> squad("{\"includeReports\": true, \"sinceDate\": \"yesterday\"}"))
                .withMessageContaining("sinceDate");
        assertThatExceptionOfType(McpToolException.class)
                .isThrownBy(() -> squad("{\"sinceDate\": \"yesterday\"}"))
                .withMessageContaining("sinceDate");
    }

    @Test
    void youthSquad_bulkPutsThePlayersInTheDownload() throws Exception {
        final var out = squad("{\"includeReports\": true, \"bulk\": true}");

        assertThat(out.get("count").getAsInt()).isEqualTo(15);
        assertThat(out.has("players")).isFalse();
        assertThat(out.getAsJsonArray("preview")).hasSize(3);
        assertThat(out.get("download").getAsString()).isNotBlank();
    }

    @Test
    void matchOrdersGoToTheYouthTeamForYouthMatches() {
        assertThat(ChppWriteService.teamIdFor(MatchType.YOUTHLEAGUE)).isEqualTo(2000);
        assertThat(ChppWriteService.teamIdFor(MatchType.YOUTHFRIENDLY)).isEqualTo(2000);
        assertThat(ChppWriteService.teamIdFor(MatchType.LEAGUE)).isEqualTo(1000);
    }
}
