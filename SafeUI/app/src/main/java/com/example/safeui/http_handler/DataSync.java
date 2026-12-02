package com.example.safeui.http_handler;

import android.os.Handler;
import android.os.Looper;

import java.util.List;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;
import com.google.gson.JsonElement;

public class DataSync
{
    public interface LocalStore
    {
        void upsert(Models.InventoryItem item);            // create, add, remove, update, get
        void remove(int itemId);                           // delete
        void replaceAll(List<Models.InventoryItem> items); // list
    }

    // Kept separate because inventory items and history events have different models.
    public interface HistoryLocalStore
    {
        void replaceAllHistory(List<Models.InventoryHistoryItem> items);
        void replaceHistoryForItem(int itemId, List<Models.InventoryHistoryItem> items);
        default List<Models.InventoryHistoryItem> getCachedHistory() { return Collections.emptyList(); }
    }

    public interface UserLocalStore {
        void upsert(Models.User user);
        void remove(String username);
        void replaceAll(List<Models.User> users);
    }

    // Allows tests to supply replies without connecting to the team's Pi.
    interface CommandSender
    {
        void send(String command, ClientSocket.ReplyCallback callback);
    }

    public interface Listener
    {
        void onReply(Models.Reply reply);
        void onError(String message);
    }


    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Listener listener;
    private final LocalStore store;
    private final HistoryLocalStore historyStore;
    private final CommandSender sender;
    private final UserLocalStore userStore;
    private volatile boolean historyActorLookupEnabled;

    //will forward these constructors to the main one with all of args. 
    public DataSync(Listener listener)
    {
        this(listener, null, null);
    }

    public DataSync(Listener listener, LocalStore store)
    {
        this(listener, store, null);
    }

    public DataSync(Listener listener, LocalStore store, HistoryLocalStore historyStore)
    {
        this(listener, store, historyStore, null);
    }

    //second constructor for userStore
    public DataSync (Listener listener, LocalStore store, HistoryLocalStore historyStore, UserLocalStore userStore){
        this(listener, store, historyStore, userStore, ClientSocket.get()::send);
    }

    DataSync(Listener listener, LocalStore store, HistoryLocalStore historyStore, UserLocalStore userStore, CommandSender sender)
    {
        if (listener == null || sender == null)
            throw new IllegalArgumentException("A listener and command sender are required");
        this.listener = listener;
        this.store = store;
        this.historyStore = historyStore;
        this.userStore = userStore;
        this.sender = sender;
    }


    // ---- Commands (call from the UI; one at a time) ----
    
    // ----------------------Inventory-------------------

    public void refreshAll()
    {
        run(Commands.listInventory());
    }

    public void setHistoryActorLookupEnabled(boolean enabled)
    {
        historyActorLookupEnabled = enabled;
    }

    public void refreshHistory()
    {
        run(Commands.history(), true, null);
    }

    public void refreshHistoryForItem(int itemId)
    {
        if (itemId <= 0)
        {
            MAIN.post(() -> listener.onError("Item ID must be positive"));
            return;
        }
        run(Commands.historyForItem(itemId), true, itemId);
    }

    public void create(String name, int quantity, String barcode,  int user_id)
    {
        run(Commands.createInventoryItem(name, quantity,barcode ,user_id));
    }

    public void update(int itemId, String name, int quantity, String barcode,  int user_id)
    {
        run(Commands.editInventoryItem(itemId, name, quantity, barcode,  user_id));
    }

    public void increment(int itemId, int count,int user_id)
    {
        run(Commands.incrementInventoryItem(itemId, count, user_id));
    }

    public void decrement(int itemId, int count, int user_id)
    {
        run(Commands.decrementInventoryItem(itemId, count, user_id));
    }

    public void fetch(int itemId)
    {
        run(Commands.getByID(itemId));
    }

     public void fetchByBarcode( String item_barcode)
     {
         run(Commands.getItemByBarcode(item_barcode));
     }

    public void delete(int itemId, int user_id)
    {
        run(Commands.deleteInventoryItem(itemId, user_id));
    }


    //------------User, will always have USER in it.---------------------
    public void createUser(String username, String email, String password)
    {
        run(Commands.createUser(username,email, password));
    }

    public void getUserByID(int user_id)
    {
        run(Commands.getUserByID(user_id));
    }

    public void getUserByUsername(String username)
    {
        run(Commands.getUserByUsername(username));
    }

    public void listUsers()
    {
        run(Commands.listUsers());
    }

    public void updateUserInfo(int user_id, String username, String email, boolean isAdmin, boolean hasOpenDoorPrivilege, String password)
    {
        run(Commands.updateUserInfo(user_id,username,email,isAdmin, hasOpenDoorPrivilege,password));
    }

    public void updatePassword(int user_id, String new_password)
    {
        run(Commands.updatePassword(user_id, new_password));
    }

    public void updateUserPrivileges(int user_id, boolean isAdmin, boolean hasOpenDoorPrivilege)
    {
        run(Commands.updateUserPrivileges(user_id,isAdmin,hasOpenDoorPrivilege));
    }
    public void deleteUser(int user_id)
    {
        run(Commands.deleteUser(user_id));
    }

    public void verifyUser(String username, String password)
    {
        run(Commands.verifyUser(username,password));
    }


    // --------------User Access History related commands--------------
    public void getAccessHistory(int access_id)
    {
        run(Commands.getAccessHistory(access_id));
    }

    public void listAccessHistory()
    {
        run(Commands.listAccessHistory());
    }

    public void getAccessHistoryByUser(int user_id)
    {
        run(Commands.getAccessHistoryByUser(user_id));
    }

    // -------------------Safe commands--------------
    public void unlockDoor(int user_id){
        run(Commands.unlockDoor(user_id));
    }
    public void getStatus() {
        run(Commands.getStatus());
    }

    public void setDoorPin(int pin) {run(Commands.setDoorPin(pin));}

    // ---- Internals ----

    private void run(String commandLine)
    {
        run(commandLine, false, null);
    }

    private void run(String commandLine, boolean historyRequest, Integer historyItemId)
    {
        android.util.Log.d("SafeUI", "Sending: " + commandLine);

        sender.send(commandLine, new ClientSocket.ReplyCallback()
        {
            @Override
            public void onReply(Models.Reply reply)
            {
                if (reply == null || !reply.isOk())
                {
                    String msg = reply != null && reply.message != null ? reply.message : "Server error";
                    MAIN.post(() -> listener.onError(msg));
                    return;
                }
                try
                {
                    if (historyRequest && historyActorLookupEnabled)
                    {
                        if (!"history".equals(reply.command))
                            throw new IllegalArgumentException("Unexpected reply to history request");
                        List<Models.InventoryHistoryItem> items = Models.prepareHistory(
                                reply.asInventoryHistoryItems(), historyItemId);
                        new HistoryActorRequest(reply, historyItemId, items).start();
                        return;
                    }
                    if (historyRequest)
                        applyHistory(reply, historyItemId);
                    else
                        apply(reply);
                }
                catch (RuntimeException error)
                {
                    android.util.Log.e("SafeUI", "Could not save server reply", error);
                    MAIN.post(() -> listener.onError("Could not update local data: " + error.getMessage()));
                    return;
                }
                MAIN.post(() -> listener.onReply(reply));
            }

            @Override
            public void onFailure(Throwable error)
            {
                android.util.Log.e("SafeUI", "Command failed: " + commandLine, error);
                String detail = error.getMessage() != null ? error.getMessage() : "Could not reach server";
                MAIN.post(() -> listener.onError(detail));
            }
        });
    }

    private interface ExtraReply { void accept(Models.Reply reply); }

    private void readActorData(String command, ExtraReply completion)
    {
        AtomicBoolean completed = new AtomicBoolean();
        try {
            sender.send(command, new ClientSocket.ReplyCallback() {
                @Override public void onReply(Models.Reply reply) {
                    if (!completed.compareAndSet(false, true)) return;
                    completion.accept(reply != null && reply.isOk() && command.equals(reply.command) ? reply : null);
                }
                @Override public void onFailure(Throwable error) {
                    if (completed.compareAndSet(false, true)) completion.accept(null);
                }
            });
        } catch (RuntimeException error) {
            if (completed.compareAndSet(false, true)) completion.accept(null);
        }
    }

    private final class HistoryActorRequest {
        final Models.Reply originalReply;
        final Integer itemId;
        final List<Models.InventoryHistoryItem> items;
        final AtomicBoolean finished = new AtomicBoolean();
        JsonElement accesses;
        HistoryActorRequest(Models.Reply reply, Integer itemId, List<Models.InventoryHistoryItem> items) {
            this.originalReply = reply; this.itemId = itemId; this.items = items;
        }
        void start() {
            boolean unknownActor = false;
            boolean missingName = false;
            for (Models.InventoryHistoryItem item : items) {
                if (item.username == null || item.username.trim().isEmpty()) {
                    missingName = true;
                    if (item.user_id == null) unknownActor = true;
                }
            }
            if (!missingName) { finish(null); return; }
            if (!unknownActor) { loadNames(); return; }
            readActorData(Commands.listAccessHistory(), reply -> {
                accesses = reply != null && reply.access_history != null && reply.access_history.isJsonArray()
                        ? reply.access_history : null;
                loadNames();
            });
        }
        void loadNames() {
            readActorData(Commands.listUsers(), reply -> finish(reply == null ? null : reply.users));
        }
        void finish(JsonElement users) {
            if (!finished.compareAndSet(false, true)) return;
            try {
                List<Models.InventoryHistoryItem> cached = Collections.emptyList();
                if (historyStore != null) {
                    try { cached = historyStore.getCachedHistory(); }
                    catch (RuntimeException error) { android.util.Log.w("SafeUI", "Cached actor lookup unavailable", error); }
                }
                List<Models.InventoryHistoryItem> resolved = InventoryHistoryActorResolver.resolve(items, accesses, users, cached);
                if (historyStore != null) {
                    if (itemId == null) historyStore.replaceAllHistory(resolved);
                    else historyStore.replaceHistoryForItem(itemId, resolved);
                }
                MAIN.post(() -> listener.onReply(originalReply));
            } catch (RuntimeException error) {
                MAIN.post(() -> listener.onError("Could not update local history: " + error.getMessage()));
            }
        }
    }

    private void applyHistory(Models.Reply reply, Integer itemId)
    {
        if (!"history".equals(reply.command))
            throw new IllegalArgumentException("Unexpected reply to history request");
        List<Models.InventoryHistoryItem> items = Models.prepareHistory(reply.asInventoryHistoryItems(), itemId);
        if (historyStore == null) return; // A caller may choose to use reply data without caching.

        // Keep the original request's item ID: an empty filtered reply has no entries
        // from which to recover it, and the server does not echo the filter.
        if (itemId == null)
            historyStore.replaceAllHistory(items);
        else
            historyStore.replaceHistoryForItem(itemId, items);
    }

    // Forwards a successful reply to LocalStore, if one is connected.
    private void apply(Models.Reply reply)
    {
        String command = reply.command == null ? "" : reply.command;
        switch (command)
        {
            //inventory related stuff
            case "list":
                if (store != null){
                    store.replaceAll(reply.asInventoryItems());
                }
                break;
            case "create":
            case "add":
            case "remove":
            case "update":
            case "get":
            case "getItemByBarcode":
                if (store != null){
                    Models.InventoryItem item = reply.asInventoryItem();
                    if (item != null) store.upsert(item);
                }
                 break;
            case "delete":
                    if (store !=null && reply.item_id != null) 
                    {
                        {store.remove(reply.item_id);}
                    }
                break;
            //users related stuff  
            case "listUsers":
                    if( userStore !=null){
                        userStore.replaceAll(reply.asUsers());
                    }
                break;
                
            case "createUser":
            case "updateUserInfo":
            case "updateUserPrivileges":
            case "getUserByUsername":
            case "updatePassword":
            case "getUserByID":
                if( userStore !=null){
                    Models.User user = reply.asUser();
                    if (user != null)
                    {
                        userStore.upsert(user);
                    }
                }
                break;

            case "deleteUser":
                if (userStore != null) {
                    Models.User deletedUser = reply.asUser();

                    if (deletedUser != null && deletedUser.username != null) {
                        userStore.remove(deletedUser.username);
                    }
                }

                break;

            default:
                break;
        }
    }

}
