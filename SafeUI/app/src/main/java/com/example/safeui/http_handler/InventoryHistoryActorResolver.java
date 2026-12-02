package com.example.safeui.http_handler;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Associates existing JSON responses without writing to the server. */
public final class InventoryHistoryActorResolver {
    private InventoryHistoryActorResolver() {}

    public static List<Models.InventoryHistoryItem> resolve(
            List<Models.InventoryHistoryItem> history, JsonElement accesses, JsonElement users,
            List<Models.InventoryHistoryItem> cached) {
        Map<Integer, String> names = userNames(users);
        Map<Integer, List<Models.InventoryHistoryItem>> ids = new HashMap<>();
        Map<List<Object>, List<Models.InventoryHistoryItem>> snapshots = new HashMap<>();
        for (Models.InventoryHistoryItem row : history) {
            if (row.history_id != null) ids.computeIfAbsent(row.history_id, unused -> new ArrayList<>()).add(row);
            if (key(row) != null) snapshots.computeIfAbsent(key(row), unused -> new ArrayList<>()).add(row);
        }
        Map<Integer, Evidence> exact = new HashMap<>();
        Map<List<Object>, Evidence> legacy = new HashMap<>();
        boolean accessAvailable = accesses != null && accesses.isJsonArray();
        if (accessAvailable) {
            for (JsonElement value : accesses.getAsJsonArray()) {
                if (!value.isJsonObject()) continue;
                JsonObject access = value.getAsJsonObject();
                Integer actor = positive(access.get("user_id"));
                JsonElement changes = access.get("changes_made");
                if (changes == null || !changes.isJsonArray()) continue;
                for (JsonElement change : changes.getAsJsonArray()) {
                    if (!change.isJsonObject()) continue;
                    JsonObject object = change.getAsJsonObject();
                    Models.InventoryHistoryItem snapshot = snapshot(object);
                    if (snapshot == null || key(snapshot) == null) continue;
                    Integer candidate = actor;
                    if (present(object, "user_id") && !Objects.equals(positive(object.get("user_id")), actor))
                        candidate = null;
                    String name = text(object.get("username"));
                    if (present(object, "history_id")) {
                        Integer historyId = positive(object.get("history_id"));
                        List<Models.InventoryHistoryItem> rows = ids.get(historyId);
                        if (rows == null || rows.size() != 1) continue;
                        Evidence evidence = exact.computeIfAbsent(historyId, unused -> new Evidence());
                        if (!Objects.equals(key(rows.get(0)), key(snapshot))) candidate = null;
                        evidence.add(candidate, name);
                    } else {
                        legacy.computeIfAbsent(key(snapshot), unused -> new Evidence()).add(candidate, name);
                    }
                }
            }
        }
        List<Models.InventoryHistoryItem> result = new ArrayList<>();
        for (Models.InventoryHistoryItem original : history) {
            Models.InventoryHistoryItem row = copy(original);
            if (row.user_id == null && blank(row.username)) {
                Evidence evidence = row.history_id == null ? null : exact.get(row.history_id);
                String source = "access_event";
                if (evidence == null && key(row) != null && snapshots.get(key(row)).size() == 1) {
                    evidence = legacy.get(key(row));
                    source = "access_snapshot";
                }
                if (evidence != null && evidence.usable()) {
                    row.user_id = evidence.actor;
                    row.username = evidence.name();
                    row.actor_source = source;
                } else if (!accessAvailable) {
                    Models.InventoryHistoryItem previous = cachedMatch(row, cached);
                    if (previous != null) {
                        row.user_id = previous.user_id;
                        row.username = previous.username;
                        row.actor_source = previous.actor_source;
                    }
                }
            }
            if (blank(row.username) && row.user_id != null) row.username = names.get(row.user_id);
            result.add(row);
        }
        return result;
    }

    private static Models.InventoryHistoryItem cachedMatch(Models.InventoryHistoryItem row,
                                                            List<Models.InventoryHistoryItem> cached) {
        if (cached == null || key(row) == null) return null;
        Models.InventoryHistoryItem match = null;
        for (Models.InventoryHistoryItem previous : cached) {
            if (previous == null || !key(row).equals(key(previous))) continue;
            if (row.history_id != null && previous.history_id != null && !row.history_id.equals(previous.history_id))
                continue;
            if (match != null) return null;
            match = previous;
        }
        return match;
    }

    private static List<Object> key(Models.InventoryHistoryItem row) {
        if (row == null || row.item_barcode == null) return null;
        return Arrays.asList(row.item_id, row.item_barcode, row.item_name, row.quantity,
                row.action, row.getTimestampMicros());
    }

    private static Models.InventoryHistoryItem snapshot(JsonObject source) {
        try {
            JsonObject value = source.deepCopy();
            value.remove("history_id"); value.remove("user_id"); value.remove("username");
            JsonArray array = new JsonArray(); array.add(value);
            Models.Reply reply = new Models.Reply(); reply.history = array;
            return reply.asInventoryHistoryItems().get(0);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Map<Integer, String> userNames(JsonElement payload) {
        if (payload == null || !payload.isJsonArray()) return Collections.emptyMap();
        Map<Integer, String> result = new HashMap<>();
        Set<Integer> conflicting = new HashSet<>();
        for (JsonElement value : payload.getAsJsonArray()) {
            if (!value.isJsonObject()) continue;
            JsonObject user = value.getAsJsonObject();
            Integer id = positive(user.get("user_id"));
            String name = text(user.get("username"));
            if (id == null || name == null || conflicting.contains(id)) continue;
            if (result.containsKey(id) && !name.equals(result.get(id))) {
                result.remove(id); conflicting.add(id);
            } else result.put(id, name);
        }
        return result;
    }

    private static boolean present(JsonObject object, String field) {
        return object.has(field) && !object.get(field).isJsonNull();
    }

    private static Integer positive(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        try {
            int id = value.getAsBigDecimal().intValueExact();
            return id > 0 ? id : null;
        } catch (ArithmeticException | NumberFormatException ignored) { return null; }
    }

    private static String text(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        String text = value.getAsString().trim();
        return text.isEmpty() ? null : text;
    }

    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }

    private static Models.InventoryHistoryItem copy(Models.InventoryHistoryItem value) {
        Models.InventoryHistoryItem row = new Models.InventoryHistoryItem();
        row.history_id = value.history_id; row.user_id = value.user_id; row.username = value.username;
        row.item_id = value.item_id; row.item_barcode = value.item_barcode; row.item_name = value.item_name;
        row.quantity = value.quantity; row.action = value.action; row.timestamp = value.timestamp;
        row.quantity_change = value.quantity_change; row.actor_source = value.actor_source;
        return row;
    }

    private static final class Evidence {
        boolean seen, conflict;
        Integer actor;
        final Set<String> names = new HashSet<>();
        void add(Integer value, String name) {
            if (seen && !Objects.equals(actor, value)) conflict = true;
            if (!seen) actor = value;
            seen = true;
            if (value == null) conflict = true;
            if (name != null) names.add(name);
        }
        boolean usable() { return seen && !conflict && actor != null; }
        String name() { return names.size() == 1 ? names.iterator().next() : null; }
    }
}
