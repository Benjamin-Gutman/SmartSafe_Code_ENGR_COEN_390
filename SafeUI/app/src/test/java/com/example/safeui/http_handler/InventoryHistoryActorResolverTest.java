package com.example.safeui.http_handler;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

public class InventoryHistoryActorResolverTest {
    private static final String TIME = "2026-12-01T02:00:00.123456Z";
    private static final String SNAPSHOT = "{\"item_id\":5,\"item_barcode\":\"CODE\",\"item_name\":\"Test\","
            + "\"quantity\":3,\"action\":\"remove\",\"timestamp\":\"" + TIME + "\"}";
    private static final JsonElement USERS = json("[{\"user_id\":7,\"username\":\"Alice\"},{\"user_id\":8,\"username\":\"Bob\"}]");
    private static JsonElement json(String value) { return JsonParser.parseString(value); }
    private Models.InventoryHistoryItem event() {
        Models.Reply reply = new Models.Reply(); reply.history = json("[" + SNAPSHOT + "]");
        Models.InventoryHistoryItem row = reply.asInventoryHistoryItems().get(0); row.history_id = 42; return row;
    }
    private String access(String actor, String snapshot) {
        return "{\"user_id\":" + actor + ",\"changes_made\":[" + snapshot + "]}";
    }
    private Models.InventoryHistoryItem resolve(String accesses) {
        return InventoryHistoryActorResolver.resolve(Collections.singletonList(event()), json(accesses), USERS,
                Collections.emptyList()).get(0);
    }

    @Test public void oldPiSnapshotMatchesTheWholeEventAndLabelsTheAccessUser() {
        Models.InventoryHistoryItem row = resolve("[" + access("7", SNAPSHOT) + "]");
        assertEquals(Integer.valueOf(7), row.user_id);
        assertEquals("Access user: Alice (ID 7)", row.getActorDetail());
    }
    @Test public void explicitEventIdsArePreferredWhenTheSnapshotAgrees() {
        String snapshot = SNAPSHOT.replace("{", "{\"history_id\":42,");
        assertEquals("User: Alice (ID 7)", resolve("[" + access("7", snapshot) + "]").getActorDetail());
    }
    @Test public void itemIdOrBarcodeAloneCannotIdentifyAnEvent() {
        for (String different : Arrays.asList(SNAPSHOT.replace("\"CODE\"", "\"OTHER\""),
                SNAPSHOT.replace("\"Test\"", "\"Renamed\""), SNAPSHOT.replace("\"quantity\":3", "\"quantity\":2"),
                SNAPSHOT.replace("\"remove\"", "\"add\""), SNAPSHOT.replace("123456Z", "123457Z")))
            assertNull(resolve("[" + access("7", different) + "]").user_id);
    }
    @Test public void timestampsAreComparedAsInstantsWithMicrosecondPrecision() {
        String offset = SNAPSHOT.replace(TIME, "2026-11-30T21:00:00.123456-05:00");
        assertEquals("Alice", resolve("[" + access("7", offset) + "]").username);
    }
    @Test public void aStaleSnapshotReusedByADifferentUserRemainsUnknown() {
        assertNull(resolve("[" + access("7", SNAPSHOT) + "," + access("8", SNAPSHOT) + "]").user_id);
    }
    @Test public void anUnknownOriginalActorIsNotReplacedByALaterKnownActor() {
        assertNull(resolve("[" + access("0", SNAPSHOT) + "," + access("7", SNAPSHOT) + "]").user_id);
    }
    @Test public void duplicateConsistentAccessesAreAccepted() {
        assertEquals("Alice", resolve("[" + access("7", SNAPSHOT) + "," + access("7", SNAPSHOT) + "]").username);
    }
    @Test public void malformedOrAbsentActorIdsDoNotBecomeAValidUser() {
        for (String id : Arrays.asList("null", "-1", "1.5", "true", "\"7\"", "2147483648"))
            assertNull(resolve("[" + access(id, SNAPSHOT) + "]").user_id);
    }
    @Test public void disagreeingParentAndChildActorsBlockTheAssociation() {
        assertNull(resolve("[" + access("7", SNAPSHOT.replace("{", "{\"user_id\":8,")) + "]").user_id);
    }
    @Test public void aMismatchingExplicitIdLinkCannotFallBackToAnotherSnapshot() {
        String invalid = SNAPSHOT.replace("{", "{\"history_id\":42,").replace("\"quantity\":3", "\"quantity\":2");
        assertNull(resolve("[" + access("7", invalid) + "," + access("7", SNAPSHOT) + "]").user_id);
    }
    @Test public void twoIndistinguishableInventoryEventsDoNotShareAnInferredActor() {
        Models.InventoryHistoryItem first = event(), second = event(); second.history_id = 43;
        List<Models.InventoryHistoryItem> rows = InventoryHistoryActorResolver.resolve(Arrays.asList(first, second),
                json("[" + access("7", SNAPSHOT) + "]"), USERS, Collections.emptyList());
        assertNull(rows.get(0).user_id); assertNull(rows.get(1).user_id);
    }
    @Test public void aRecordedActorAndNameAreNotOverwrittenByOtherUsersOrAccountRenames() {
        Models.InventoryHistoryItem row = event(); row.user_id = 7; row.username = "Original Alice";
        Models.InventoryHistoryItem resolved = InventoryHistoryActorResolver.resolve(Collections.singletonList(row),
                json("[" + access("8", SNAPSHOT) + "]"), USERS, Collections.emptyList()).get(0);
        assertEquals("Original Alice", resolved.username); assertEquals(Integer.valueOf(7), resolved.user_id);
    }
    @Test public void aKnownActorIdCanResolveANameWithoutAccessHistory() {
        Models.InventoryHistoryItem row = event(); row.user_id = 7;
        assertEquals("Alice", InventoryHistoryActorResolver.resolve(Collections.singletonList(row), null, USERS,
                Collections.emptyList()).get(0).username);
    }
    @Test public void aMissingNameRetainsTheRecordedId() {
        Models.InventoryHistoryItem row = InventoryHistoryActorResolver.resolve(Collections.singletonList(event()),
                json("[" + access("7", SNAPSHOT) + "]"), null, Collections.emptyList()).get(0);
        assertEquals("Access user: User #7 (name unavailable)", row.getActorDetail());
    }
    @Test public void localAutoIncrementIdsAreNotAcceptedAsServerUserIds() {
        JsonElement wrong = json("[{\"id\":7,\"username\":\"Wrong local user\"}]");
        Models.InventoryHistoryItem row = InventoryHistoryActorResolver.resolve(Collections.singletonList(event()),
                json("[" + access("7", SNAPSHOT) + "]"), wrong, Collections.emptyList()).get(0);
        assertNull(row.username); assertEquals(Integer.valueOf(7), row.user_id);
    }
    @Test public void conflictingNamesForTheSameServerIdDoNotGuessAName() {
        JsonElement names = json("[{\"user_id\":7,\"username\":\"Alice\"},{\"user_id\":7,\"username\":\"Bob\"}]");
        assertNull(InventoryHistoryActorResolver.resolve(Collections.singletonList(event()),
                json("[" + access("7", SNAPSHOT) + "]"), names, Collections.emptyList()).get(0).username);
    }
    @Test public void failedAccessLookupCanPreserveTheSameCachedEvent() {
        Models.InventoryHistoryItem cached = event(); cached.user_id = 7; cached.username = "Alice";
        cached.actor_source = "access_snapshot";
        Models.InventoryHistoryItem row = InventoryHistoryActorResolver.resolve(Collections.singletonList(event()), null,
                null, Collections.singletonList(cached)).get(0);
        assertEquals("Access user: Alice (ID 7)", row.getActorDetail());
        assertNull(event().user_id);
    }
    @Test public void freshConflictingEvidenceClearsAnEarlierCachedAssociation() {
        Models.InventoryHistoryItem cached = event(); cached.user_id = 7; cached.username = "Alice";
        assertNull(InventoryHistoryActorResolver.resolve(Collections.singletonList(event()),
                json("[" + access("7", SNAPSHOT) + "," + access("8", SNAPSHOT) + "]"), USERS,
                Collections.singletonList(cached)).get(0).user_id);
    }
    @Test public void theResolverDoesNotMutateServerOrCachedObjects() {
        Models.InventoryHistoryItem row = event();
        InventoryHistoryActorResolver.resolve(Collections.singletonList(row), json("[" + access("7", SNAPSHOT) + "]"),
                USERS, Collections.emptyList());
        assertNull(row.username); assertNull(row.user_id);
    }

    private List<Models.InventoryHistoryItem> captured(String name) throws Exception {
        try (InputStreamReader reader = new InputStreamReader(getClass().getResourceAsStream(
                "/inventory_history/" + name), StandardCharsets.UTF_8)) {
            JsonObject captured = new com.google.gson.Gson().fromJson(reader, JsonObject.class);
            Models.Reply reply = new com.google.gson.Gson().fromJson(captured.get("history_reply"), Models.Reply.class);
            return InventoryHistoryActorResolver.resolve(reply.asInventoryHistoryItems(),
                    captured.getAsJsonObject("access_reply").get("access_history"),
                    captured.getAsJsonObject("users_reply").get("users"), Collections.emptyList());
        }
    }
    @Test public void resolvesActualUnmodifiedPiResponsesFromTwoAccounts() throws Exception {
        List<Models.InventoryHistoryItem> rows = captured("pi_legacy_actor_lookup.json");
        assertEquals(3, rows.size());
        assertEquals("Access user: Alice (ID 7)", rows.get(0).getActorDetail());
        assertEquals("Access user: Bob (ID 8)", rows.get(1).getActorDetail());
        assertEquals("Access user: Bob (ID 8)", rows.get(2).getActorDetail());
    }
    @Test public void detectsTheOldServersActualRenameSnapshotReattribution() throws Exception {
        List<Models.InventoryHistoryItem> rows = captured("pi_legacy_conflicting_access.json");
        assertEquals(1, rows.size());
        assertNull(rows.get(0).user_id); assertEquals("User: Unknown", rows.get(0).getActorDetail());
    }
}
