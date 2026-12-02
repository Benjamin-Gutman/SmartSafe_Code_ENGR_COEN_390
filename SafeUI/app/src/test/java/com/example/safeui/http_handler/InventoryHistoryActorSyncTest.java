package com.example.safeui.http_handler;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static com.example.safeui.http_handler.HistoryTestData.*;
import static org.junit.Assert.*;
import static org.robolectric.shadows.ShadowLooper.idleMainLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
public class InventoryHistoryActorSyncTest {
    private Sender sender;
    private Store store;
    private Listener listener;
    private DataSync sync;
    @Before public void setUp() {
        sender = new Sender(); store = new Store(); listener = new Listener();
        sync = new DataSync(listener, null, store, null, sender);
        sync.setHistoryActorLookupEnabled(true);
    }
    private Models.InventoryHistoryItem event() {
        Models.InventoryHistoryItem row = entry(1, 3, "remove", "2026-12-01T02:00:00.123456Z");
        row.history_id = 42; row.item_barcode = "CODE"; return row;
    }
    private Models.Reply access() {
        JsonObject child = reply(Collections.singletonList(event())).history.getAsJsonArray().get(0).getAsJsonObject();
        child.remove("history_id");
        JsonArray changes = new JsonArray(); changes.add(child);
        JsonObject access = new JsonObject(); access.addProperty("user_id", 7); access.add("changes_made", changes);
        JsonArray accesses = new JsonArray(); accesses.add(access);
        Models.Reply result = json("{\"status\":\"ok\",\"command\":\"getAccessList\"}");
        result.access_history = accesses; return result;
    }
    private Models.Reply users() {
        return json("{\"status\":\"ok\",\"command\":\"listUsers\",\"users\":[{\"user_id\":7,\"username\":\"Alice\"}]}");
    }
    private void history() { sender.callback.onReply(reply(Collections.singletonList(event()))); }

    @Test public void performsOnlyExistingReadCommandsAndWritesTheResolvedCacheBeforeNotifyingTheUi() {
        sync.refreshHistory(); history();
        assertEquals(0, store.writes);
        sender.callback.onReply(access());
        sender.callback.onReply(users());
        assertEquals(Arrays.asList("history", "getAccessList", "listUsers"), sender.commands);
        assertEquals("Access user: Alice (ID 7)", store.items.get(0).getActorDetail());
        assertEquals(1, store.writes); assertEquals(0, listener.replies);
        idleMainLooper(); assertEquals(1, listener.replies); assertTrue(listener.errors.isEmpty());
    }
    @Test public void filteredHistoryRetainsTheOriginalItemScopeAfterExtraRequests() {
        sync.refreshHistoryForItem(1); history(); sender.callback.onReply(access()); sender.callback.onReply(users());
        assertEquals(Integer.valueOf(1), store.scope);
        assertEquals("history --item-id 1", sender.commands.get(0));
    }
    @Test public void emptyHistoryNeedsNoExtraRequests() {
        sync.refreshHistoryForItem(1);
        sender.callback.onReply(reply(Collections.emptyList())); idleMainLooper();
        assertEquals(Collections.singletonList("history --item-id 1"), sender.commands);
        assertEquals(Integer.valueOf(1), store.scope); assertTrue(store.items.isEmpty());
    }
    @Test public void aRecordedUsernameNeedsNoExtraRequests() {
        Models.InventoryHistoryItem row = event(); row.user_id = 7; row.username = "Alice";
        sync.refreshHistory(); sender.callback.onReply(reply(Collections.singletonList(row))); idleMainLooper();
        assertEquals(Collections.singletonList("history"), sender.commands);
        assertEquals("User: Alice (ID 7)", store.items.get(0).getActorDetail());
    }
    @Test public void failedOptionalLookupsPreserveACachedMatchAndStillLoadInventoryHistory() {
        Models.InventoryHistoryItem cached = event(); cached.user_id = 7; cached.username = "Alice";
        cached.actor_source = "access_snapshot"; store.cached = Collections.singletonList(cached);
        sync.refreshHistory(); history();
        sender.callback.onFailure(new IOException("unavailable"));
        sender.callback.onFailure(new IOException("unavailable")); idleMainLooper();
        assertEquals("Access user: Alice (ID 7)", store.items.get(0).getActorDetail());
        assertEquals(1, listener.replies); assertTrue(listener.errors.isEmpty());
    }
    @Test public void aFailedNameLookupStillPreservesTheAccessUserId() {
        sync.refreshHistory(); history(); sender.callback.onReply(access());
        sender.callback.onFailure(new IOException("unavailable")); idleMainLooper();
        assertEquals(Integer.valueOf(7), store.items.get(0).user_id);
        assertEquals("Access user: User #7 (name unavailable)", store.items.get(0).getActorDetail());
    }
    @Test public void optionalSendFailuresDoNotTurnAValidHistoryReplyIntoAnError() {
        sync.refreshHistory(); sender.throwExtras = true; history(); idleMainLooper();
        assertEquals(1, store.writes); assertEquals(1, listener.replies); assertTrue(listener.errors.isEmpty());
        assertEquals("Unknown", store.items.get(0).getActorLabel());
    }
    @Test public void duplicateExtraCallbacksCannotDuplicateRequestsOrWrites() {
        sync.refreshHistory(); history(); ClientSocket.ReplyCallback accessCallback = sender.callback;
        accessCallback.onReply(access()); ClientSocket.ReplyCallback usersCallback = sender.callback;
        accessCallback.onReply(access()); usersCallback.onReply(users()); usersCallback.onReply(users()); idleMainLooper();
        assertEquals(3, sender.commands.size()); assertEquals(1, store.writes); assertEquals(1, listener.replies);
    }
    @Test public void malformedBaseHistoryIsRejectedBeforeFetchingActors() {
        sync.refreshHistory(); sender.callback.onReply(json("{\"status\":\"ok\",\"command\":\"history\",\"history\":[{}]}"));
        idleMainLooper(); assertEquals(1, sender.commands.size()); assertEquals(0, store.writes);
        assertEquals(1, listener.errors.size());
    }
    @Test public void wrongOptionalReplyCannotInventAUser() {
        sync.refreshHistory(); history(); sender.callback.onReply(users()); sender.callback.onReply(users()); idleMainLooper();
        assertNull(store.items.get(0).user_id); assertNull(store.items.get(0).username);
        assertEquals(1, listener.replies); assertTrue(listener.errors.isEmpty());
    }
    private static final class Sender implements DataSync.CommandSender {
        final List<String> commands = new ArrayList<>(); ClientSocket.ReplyCallback callback; boolean throwExtras;
        @Override public void send(String command, ClientSocket.ReplyCallback callback) {
            commands.add(command);
            if (throwExtras && !command.startsWith("history")) throw new IllegalStateException("offline");
            this.callback = callback;
        }
    }
    private static final class Store implements DataSync.HistoryLocalStore {
        List<Models.InventoryHistoryItem> items, cached = Collections.emptyList(); Integer scope; int writes;
        @Override public void replaceAllHistory(List<Models.InventoryHistoryItem> value) { items = value; writes++; }
        @Override public void replaceHistoryForItem(int id, List<Models.InventoryHistoryItem> value) { scope = id; items = value; writes++; }
        @Override public List<Models.InventoryHistoryItem> getCachedHistory() { return cached; }
    }
    private static final class Listener implements DataSync.Listener {
        int replies; final List<String> errors = new ArrayList<>();
        @Override public void onReply(Models.Reply reply) { replies++; }
        @Override public void onError(String error) { errors.add(error); }
    }
}
