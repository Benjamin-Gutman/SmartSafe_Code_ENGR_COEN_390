package com.example.safeui.activities;

import android.app.AlertDialog;
import android.database.Cursor;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.example.safeui.DatabaseHelper;
import com.example.safeui.R;
import com.example.safeui.http_handler.DataSync;
import com.example.safeui.http_handler.InventoryHistoryStore;
import com.example.safeui.http_handler.InventoryStore;
import com.example.safeui.http_handler.Models;

import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.util.ArrayList;

public class InventoryActivity extends AppCompatActivity implements DataSync.Listener {
    private DataSync sync;
    private DatabaseHelper databaseHelper;
    private InventoryHistoryStore historyStore;

    private LinearLayout layoutInventoryItems;
    private Button buttonAddItem;
    private TextView textInventoryTitle;
    private TextView textInventorySubtitle;
    private boolean showingHistory = false;

    private SafeAlertBanner safeAlertBanner;
    private String username;
    private int userId = -1;

    // ClientSocket accepts one command at a time. These flags combine refresh
    // requests while an earlier command is still running.
    private boolean requestInFlight = false;
    private boolean inventoryRefreshPending = false;
    private boolean historyRefreshPending = false;
    private String pendingSuccessMessage;

    // Read history off the UI thread. A generation number prevents an older
    // read from drawing over a newer read or a different screen mode.
    private final ExecutorService historyReader = Executors.newSingleThreadExecutor();
    private int historyReadGeneration = 0;
    private boolean destroyed = false;
    private boolean databaseClosing = false;

    // Will notify the user if there are inventory items that are "empty" aka that
    // barcode was scanned, creating item, but no actual item attached to them
    // will force the user to actually set the items

    private LinearLayout layoutIncompleteNotice;
    private TextView textIncompleteNotice;
    private Button buttonConfigureIncomplete;
    private final List<IncompleteItem> incompleteItems = new ArrayList<>();
    private boolean setupUpdatePending = false;
    private int currentIncompleteIndex = 0;

    private Button buttonRefreshInventory;



    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_inventory);

        Toolbar toolbarInventory = findViewById(R.id.toolbarInventory);
        layoutInventoryItems = findViewById(R.id.layoutInventoryItems);
        buttonAddItem = findViewById(R.id.buttonAddItem);
        Button buttonBackHome = findViewById(R.id.buttonBackHome);
        textInventoryTitle = findViewById(R.id.textInventoryTitle);
        textInventorySubtitle = findViewById(R.id.textInventorySubtitle);


        // Keep the existing screen's login requirement. The logged-in user is
        // not used as the actor of downloaded history.
        username = getIntent().getStringExtra("username");
        userId = getIntent().getIntExtra("user_id", -1);

        if (username == null || username.trim().isEmpty()) {
            Toast.makeText(this, "Unable to identify the logged-in user.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        safeAlertBanner = new SafeAlertBanner(this, username, userId);

        databaseHelper = new DatabaseHelper(getApplicationContext());
        historyStore = new InventoryHistoryStore(databaseHelper);
        sync = new DataSync(this, new InventoryStore(databaseHelper), historyStore);
        sync.setHistoryActorLookupEnabled(true);




        toolbarInventory.inflateMenu(R.menu.inventory_menu);
        toolbarInventory.setOnMenuItemClickListener(item -> {
            if (item.getItemId() != R.id.displayHistory) {
                return false;
            }

            showingHistory = !showingHistory;
            historyReadGeneration++;
            item.setChecked(showingHistory);
            updateInventoryDisplay();

            if (showingHistory) {
                historyRefreshPending = true;
            } else {
                inventoryRefreshPending = true;
            }
            sendNextRefresh();
            return true;
        });
        //stuff relating to if theres an item missing
        layoutIncompleteNotice = findViewById(R.id.layoutIncompleteNotice);
        textIncompleteNotice = findViewById(R.id.textIncompleteNotice);
        buttonConfigureIncomplete = findViewById(R.id.buttonConfigureIncomplete);
        //checks for "empty" items added.
        checkIncompleteItems();

        buttonConfigureIncomplete.setOnClickListener(v -> {
            if (!incompleteItems.isEmpty()) {
                currentIncompleteIndex = 0;
                showNextIncompleteItem();
            }
        });


        buttonRefreshInventory = findViewById(R.id.buttonRefreshInventory);
        buttonRefreshInventory.setOnClickListener(v -> {

            if (requestInFlight) {
                Toast.makeText(this, "Please wait for update.", Toast.LENGTH_SHORT).show();
                return;
            }

            if (showingHistory) {
                Toast.makeText(this, "Please return to inventory to refresh.", Toast.LENGTH_SHORT).show();
                return;
            }

            inventoryRefreshPending = true;
            sendNextRefresh();
        });

        buttonAddItem.setOnClickListener(v -> showAddDialog());
        buttonBackHome.setOnClickListener(v -> finish());

        // Show the saved inventory immediately, then refresh both datasets
        // sequentially so history is also available when the phone goes offline.
        updateInventoryDisplay();
        inventoryRefreshPending = true;
        historyRefreshPending = true;
        sendNextRefresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (safeAlertBanner != null) {
            safeAlertBanner.onResume();
        }

        if (layoutInventoryItems != null && databaseHelper != null) {
            checkIncompleteItems();
            updateInventoryDisplay();
        }
    }

    @Override
    protected void onPause() {
        if (safeAlertBanner != null) {
            safeAlertBanner.onPause();
        }
        super.onPause();
    }

    @Override
    public void onReply(Models.Reply reply) {
        requestInFlight = false;
        String successMessage = pendingSuccessMessage;
        pendingSuccessMessage = null;

        if (destroyed || isFinishing()) {
            closeDatabaseWhenIdle();
            return;
        }

        if (successMessage != null) {
            Toast.makeText(this, successMessage, Toast.LENGTH_SHORT).show();
        }

        // The Pi already recorded this operation. Fetch its complete history;
        // never create a second local event or refresh again for a history reply.
        if (isInventoryChange(reply.command)) {
            historyRefreshPending = true;
        }
        updateInventoryDisplay();
        checkIncompleteItems();

        if (setupUpdatePending) {
            setupUpdatePending = false;

            if (!incompleteItems.isEmpty()) {
                currentIncompleteIndex = 0;
                showNextIncompleteItem();
            } else {
                Toast.makeText(
                        this,
                        "All inventory items have been configured!",
                        Toast.LENGTH_LONG
                ).show();
            }
        }
        sendNextRefresh();
    }

    @Override
    public void onError(String message) {
        requestInFlight = false;
        buttonRefreshInventory.setEnabled(true); // in case refresh fails
        pendingSuccessMessage = null;
        setupUpdatePending = false;

        if (destroyed || isFinishing()) {
            closeDatabaseWhenIdle();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Server Error")
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show();
       // Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        updateInventoryDisplay(); // Keep displaying the last saved data.
        sendNextRefresh();
    }

    private boolean isInventoryChange(String command) {
        return "create".equals(command)
                || "add".equals(command)
                || "remove".equals(command)
                || "update".equals(command)
                || "delete".equals(command);
    }

    private void sendNextRefresh() {
        if (sync == null || requestInFlight || destroyed || isFinishing()) {
            return;
        }

        // Prefer the visible dataset when both refreshes are waiting.
        if (historyRefreshPending && (showingHistory || !inventoryRefreshPending)) {
            historyRefreshPending = false;
            requestInFlight = true;
            buttonAddItem.setEnabled(false);
            buttonRefreshInventory.setEnabled(false);
            sync.refreshHistory();
        } else if (inventoryRefreshPending) {
            inventoryRefreshPending = false;
            requestInFlight = true;
            buttonAddItem.setEnabled(false);
            buttonRefreshInventory.setEnabled(false);
            sync.refreshAll();
        } else {
            buttonAddItem.setEnabled(true);
            buttonRefreshInventory.setEnabled(true);
        }
    }

    private boolean beginInventoryRequest(String successMessage) {
        if (userId <= 0) {
            Toast.makeText(this, "Your account could not be identified. Return home and try again.", Toast.LENGTH_LONG).show();
            return false;
        }
        if (requestInFlight) {
            Toast.makeText(this, "Please wait for the current update.", Toast.LENGTH_SHORT).show();
            return false;
        }

        requestInFlight = true;
        pendingSuccessMessage = successMessage;
        buttonAddItem.setEnabled(false);
        buttonRefreshInventory.setEnabled(false);
        return true;
    }

    private void updateInventoryDisplay() {
        buttonAddItem.setEnabled(!requestInFlight);
        buttonRefreshInventory.setEnabled(!requestInFlight);
        if (showingHistory) {
            textInventoryTitle.setText("Inventory History");
            textInventorySubtitle.setText("Records of inventory changes");
            buttonAddItem.setVisibility(View.GONE);
            buttonRefreshInventory.setVisibility(View.GONE);
            loadInventoryHistory();
        } else {
            textInventoryTitle.setText("Inventory");
            textInventorySubtitle.setText("Manage the items in your safe");
            buttonAddItem.setVisibility(View.VISIBLE);
            buttonRefreshInventory.setVisibility(View.VISIBLE);
            loadInventory();
        }
    }

    //---------Inventory History functions
    private void loadInventoryHistory() {
        layoutInventoryItems.removeAllViews();
        final int generation = ++historyReadGeneration;

        historyReader.execute(() -> {
            try {
                List<Models.InventoryHistoryItem> events = historyStore.getAll();
                List<InventoryHistoryStore.LegacyHistoryItem> legacy =
                        historyStore.getLegacyHistory();
                runOnUiThread(() -> {
                    if (!destroyed && !isFinishing() && showingHistory
                            && generation == historyReadGeneration) {
                        displayInventoryHistory(events, legacy);
                    }
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (!destroyed && !isFinishing() && showingHistory
                            && generation == historyReadGeneration) {
                        TextView message = new TextView(this);
                        message.setText("Unable to load saved history.");
                        message.setPadding(12, 20, 12, 20);
                        layoutInventoryItems.addView(message);
                    }
                });
            }
        });
    }

    private void displayInventoryHistory(List<Models.InventoryHistoryItem> events, List<InventoryHistoryStore.LegacyHistoryItem> legacy) {
        layoutInventoryItems.removeAllViews();

        if (events.isEmpty() && legacy.isEmpty()) {
            TextView message = new TextView(this);
            message.setText("No inventory history yet.");
            message.setTextSize(16);
            message.setPadding(12, 20, 12, 20);
            layoutInventoryItems.addView(message);
            return;
        }

        DateFormat dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM);
        for (Models.InventoryHistoryItem event : events) {
            // A delete event retains the last stock value; it does not prove
            // the physical stock became zero. Other events show remaining stock.
            String quantityLabel = "delete".equals(event.action)
                    ? "Last recorded quantity: " : "Remaining quantity: ";

            addHistoryCard(
                    event.item_name,
                    event.item_barcode,
                    event.getActorDetail(),
                    historyActionLabel(event.action),
                    quantityLabel + event.quantity,
                    "Date: " +dates.format(new Date(event.getTimestampMillis()))
                    );
        }

        if (!legacy.isEmpty()) {

            for (InventoryHistoryStore.LegacyHistoryItem event : legacy) {
                addHistoryCard(
                        event.item_name,
                        "barcode",
                        "User: " + historyUsername(event.username),
                        historyActionLabel(event.action),
                        "Recorded amount: " + event.quantity_change + "\nRemaining quantity: Unknown",
                        "Date: " + event.event_time);
            }
        }
    }

    private void addHistoryCard(
            String itemName,
            String barcode,
            String username,
            String action,
            String quantity,
            String date
    ) {
        //Card layout
        LinearLayout historyCard = new LinearLayout(this);
        historyCard.setOrientation(LinearLayout.VERTICAL);
        historyCard.setPadding(16,12,16,12);
        historyCard.setBackgroundColor(0xFFFFFFFF);

        //Card dimensions and spacing
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);

        cardParams.setMargins(0,0,0,12);
        historyCard.setLayoutParams(cardParams);

        //item name
        TextView textName = new TextView(this);
        textName.setText(itemName == null || itemName.trim().isEmpty() ? "Unnamed item" : itemName);
        textName.setTextSize(18);
        textName.setTextColor(0xFF202124);
        textName.setTypeface(null, android.graphics.Typeface.BOLD);
        historyCard.addView(textName);

        //barcode
        addHistoryDetail(historyCard, "Barcode: " + (barcode == null || barcode.trim().isEmpty() ? "Unknown" : barcode));

        //user
        addHistoryDetail(historyCard, username);
        //Action
        addHistoryDetail(historyCard, "Action: " + action);
        //Quantity
        addHistoryDetail(historyCard, quantity);
        //Date
        addHistoryDetail(historyCard, date);

        layoutInventoryItems.addView(historyCard);
    }

    private void addHistoryDetail(LinearLayout card, String text) {
        TextView detail = new TextView(this);
        detail.setText(text);
        detail.setTextSize(15);
        detail.setTextColor(0xFF333333);
        detail.setPadding(0, 8, 0, 4);

        card.addView(detail);
    }

    private String historyUsername(String username) {
        return username == null || username.trim().isEmpty() ? "Unknown" : username.trim();
    }

    private String historyActionLabel(String action) {
        switch (action.toLowerCase(Locale.ROOT)) {
            case "add":
            case "added":
                return "Added";
            case "remove":
            case "removed":
                return "Removed";
            case "delete":
            case "deleted":
                return "Deleted";
            default:
                return action;
        }
    }


    //--------------------------Inventory Functions--------------------------
    private void loadInventory() {
        layoutInventoryItems.removeAllViews();

        Cursor cursor = databaseHelper.getInventory();

        try {
            if (cursor == null || cursor.getCount() == 0) {
                TextView emptyMessage = new TextView(this);
                emptyMessage.setText("No inventory items yet.\nTap + Add Item to get started.");
                emptyMessage.setTextSize(16);
                emptyMessage.setTextColor(0xFF666666);
                emptyMessage.setGravity(Gravity.CENTER);
                emptyMessage.setPadding(16, 32, 16, 32);

                layoutInventoryItems.addView(emptyMessage);
                return;
            }

            int idColumn = cursor.getColumnIndexOrThrow("item_id");
            int nameColumn = cursor.getColumnIndexOrThrow("item_name");
            int descriptionColumn = cursor.getColumnIndexOrThrow("description");
            int quantityColumn = cursor.getColumnIndexOrThrow("quantity");
            int barcodeColumn = cursor.getColumnIndexOrThrow("item_barcode");

            while (cursor.moveToNext()) {
                int itemId = cursor.getInt(idColumn);
                String name = cursor.getString(nameColumn);
                if (Objects.equals(name, "")){
                    name = "NO NAME SET";
                }
                String description = cursor.getString(descriptionColumn);
                int quantity = cursor.getInt(quantityColumn);
                String barcode = cursor.getString(barcodeColumn);

                addInventoryRow(
                        itemId,
                        name,
                        description,
                        quantity,
                        barcode
                );
            }
            checkIncompleteItems();
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    private void addInventoryRow(
            int itemId,
            String name,
            String description,
            int quantity,
            String barcode
    ) {
        //------------------layout specs----------------
        LinearLayout itemCard = new LinearLayout(this);
        itemCard.setOrientation(LinearLayout.VERTICAL);
        itemCard.setPadding(16, 12, 16, 12);
        itemCard.setBackgroundColor(0xFFFFFFFF);

        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);

        cardParams.setMargins(0, 0, 0, 12);
        itemCard.setLayoutParams(cardParams);

        TextView textName = new TextView(this);
        textName.setText(name);
        textName.setTextSize(18);
        textName.setTextColor(0xFF202124);
        textName.setTypeface(null, android.graphics.Typeface.BOLD);
        itemCard.addView(textName);
//pi doesn't handle description yet so this is useless
//        if (description != null && !description.trim().isEmpty()) {
//            TextView textDescription = new TextView(this);
//            textDescription.setText(description);
//            textDescription.setTextSize(14);
//            textDescription.setTextColor(0xFF666666);
//            textDescription.setPadding(0, 4, 0, 4);
//            itemCard.addView(textDescription);
//        }

        TextView textQuantity = new TextView(this);
        textQuantity.setText("Quantity: " + quantity);
        textQuantity.setTextSize(16);
        textQuantity.setTextColor(0xFF333333);
        textQuantity.setPadding(0, 8, 0, 4);
        itemCard.addView(textQuantity);

        Button buttonAdd = new Button(this);
        buttonAdd.setText("Add Quantity");
        buttonAdd.setAllCaps(false);
        itemCard.addView(buttonAdd);

        Button buttonRemove = new Button(this);
        buttonRemove.setText("Remove Quantity");
        buttonRemove.setAllCaps(false);
        itemCard.addView(buttonRemove);

        Button buttonUpdate = new Button(this);
        buttonUpdate.setText("Update Details");
        buttonUpdate.setAllCaps(false);
        itemCard.addView(buttonUpdate);


        //------------------end of layout specs----------------
        buttonAdd.setOnClickListener(v -> showAddQuantityDialog(itemId, name));
        buttonRemove.setOnClickListener(v -> showRemoveDialog(itemId, name, quantity));
        buttonUpdate.setOnClickListener(v -> showUpdateDialog(itemId, name, quantity, barcode));
        layoutInventoryItems.addView(itemCard);
    }

    private void showAddDialog() {
        //layout specifications
        LinearLayout dialogLayout = new LinearLayout(this);
        dialogLayout.setOrientation(LinearLayout.VERTICAL);
        dialogLayout.setPadding(48, 16, 48, 0);

        //Description boxes for item
        EditText editName = new EditText(this);
        editName.setHint("Item name");
        editName.setSingleLine(true);
        dialogLayout.addView(editName);

        EditText editDescription = new EditText(this);
        editDescription.setHint("Description (optional)");
        dialogLayout.addView(editDescription);

        EditText editQuantity = new EditText(this);
        editQuantity.setHint("Quantity to add");
        editQuantity.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        dialogLayout.addView(editQuantity);

        EditText editBarcode = new EditText(this);
        editBarcode.setHint("Barcode");
        // Prevent spaces
        editBarcode.setFilters(new android.text.InputFilter[] {
            (source, start, end, dest, dstart, dend) -> {
                if (source.toString().contains(" ")) {
                    return "";
                }
                return null;
            }
        });
        dialogLayout.addView(editBarcode);

        //Add item button
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Add Inventory Item")
                .setView(dialogLayout)
                .setNeutralButton("Cancel", null)
                .setPositiveButton("Add", null)
                .create();

        //When add is clicked on above, this portion adds the item to the db
        dialog.setOnShowListener(ignored ->
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                                .setOnClickListener(v -> {
                                    String name = editName.getText().toString().trim();

                                    String description = editDescription.getText().toString().trim();

                                    String quantityText = editQuantity.getText().toString().trim();

                                    String barcode = editBarcode.getText().toString().trim();

                                    if (name.isEmpty()) {
                                        editName.setError("Enter an item name.");
                                        return;
                                    }

                                    int quantity;

                                    try {
                                        quantity = Integer.parseInt(quantityText);
                                    } catch (NumberFormatException e) {
                                        editQuantity.setError("Enter a valid quantity.");
                                        return;
                                    }

                                    if (quantity <= 0) {
                                        editQuantity.setError("Quantity must be greater than zero.");
                                        return;
                                    }

                                    if (barcode.isEmpty()) {
                                        editBarcode.setError("Barcode should be set");
                                        return;
                                    }

                                    if (!beginInventoryRequest("Item added.")) {
                                        return;
                                    }


//----------USES create() from DataSync File-------------------
                                    sync.create(name, quantity, barcode, userId);
                                    dialog.dismiss();

                                })
        );
        dialog.show();
    }

    private void showAddQuantityDialog(int itemId, String itemName){
        EditText editQuantity = new EditText(this);
        editQuantity.setHint("Quantity to add");
        editQuantity.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);

        //dialog that appears when "Add" item is clicked
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle ("Add quantity to " + itemName)
                .setView (editQuantity)
                .setNeutralButton("Cancel", null)
                .setPositiveButton("Add",null)
                .create();

        //Implement add button
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v-> {
                    int quantity;

                    try {
                        quantity = Integer.parseInt(editQuantity.getText().toString().trim()
                        );
                    } catch (NumberFormatException e) {
                        editQuantity.setError("Enter a valid quantity.");
                        return;
                    }

                    if (quantity <= 0) {
                        editQuantity.setError("Enter a quantity greater than zero.");
                        return;
                    }

                    if(!beginInventoryRequest("Quantity added.")){
                        return;
                    }
                    sync.increment(itemId, quantity, userId);
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private void showRemoveDialog(
            int itemId,
            String itemName,
            int currentQuantity
    ) {
        EditText editQuantity = new EditText(this);
        editQuantity.setHint("Quantity to remove");
        editQuantity.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);

        int padding = (int) (24 * getResources().getDisplayMetrics().density);

        editQuantity.setPadding(padding, padding / 2, padding, padding / 2);

        //dialog that appears when "Remove" on an item is clicked
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Remove " + itemName)
                .setMessage("Current quantity: " + currentQuantity)
                .setView(editQuantity)
                .setNeutralButton("Cancel", null)
                .setPositiveButton("Remove", null)
                .setNegativeButton("Delete Item", null)
                .create();

        //Implement remove and delete buttons
        dialog.setOnShowListener(ignored -> {
            //remove button
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    .setOnClickListener(v -> {
                        int quantity;

                        try {
                            quantity = Integer.parseInt(editQuantity.getText().toString().trim());
                        } catch (NumberFormatException e) {
                            editQuantity.setError("Enter a valid quantity.");
                            return;
                        }

                        if (quantity <= 0) {
                            editQuantity.setError("Enter a quantity greater than zero.");
                            return;
                        }

                        if (quantity > currentQuantity) {
                            editQuantity.setError("You cannot remove more than " + currentQuantity + ".");
                            return;
                        }

                        if (!beginInventoryRequest("Quantity removed.")) {
                            return;
                        }

                        //uses DataSync command
                        sync.decrement(itemId, quantity, userId);
                        dialog.dismiss();
                    });

            //delete button
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle("Permanently delete this item")
                        .setMessage("Are you sure you want to permanently delete " + itemName + "?\n\nThis action cannot be undone.")
                        .setNeutralButton("Cancel", null)
                        .setPositiveButton("Delete", (confirmDialog, which) -> {

                            if (!beginInventoryRequest(itemName + " permanently deleted.")) {
                                return;
                            }
                            //uses delete() from DataSync
                            sync.delete(itemId, userId);

                            dialog.dismiss();
                        })
                        .show();
            });
        });
        dialog.show();
    }


    private void showUpdateDialog(
            int itemId,
            String currentName,
            int currentQuantity,
            String currentBarcode
    ) {
        // Layout specifications
        LinearLayout dialogLayout = new LinearLayout(this);
        dialogLayout.setOrientation(LinearLayout.VERTICAL);
        dialogLayout.setPadding(48, 16, 48, 0);

        // Item name
        EditText editName = new EditText(this);
        editName.setHint("Item name");
        editName.setSingleLine(true);
        editName.setText(currentName);
        dialogLayout.addView(editName);

        // Quantity
        EditText editQuantity = new EditText(this);
        editQuantity.setHint("Quantity");
        editQuantity.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        editQuantity.setText(String.valueOf(currentQuantity));
        dialogLayout.addView(editQuantity);

        // Barcode
        EditText editBarcode = new EditText(this);
        editBarcode.setHint("Barcode");
        editBarcode.setSingleLine(true);
        editBarcode.setText(currentBarcode);

        editBarcode.setFilters(new android.text.InputFilter[] {
                (source, start, end, dest, dstart, dend) -> {
                    if (source.toString().contains(" ")) {
                        return "";
                    }
                    return null;
                }
        });

        dialogLayout.addView(editBarcode);

        // Update dialog
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Update Inventory Item")
                .setView(dialogLayout)
                .setNeutralButton("Cancel", null)
                .setPositiveButton("Update", null)
                .create();

        dialog.setOnShowListener(ignored ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(v -> {

                            String name = editName.getText().toString().trim();
                            String quantityText = editQuantity.getText().toString().trim();
                            String barcode = editBarcode.getText().toString().trim();

                            // Validate name
                            if (name.isEmpty()) {
                                editName.setError("Enter an item name.");
                                return;
                            }

                            // Validate quantity
                            int quantity;
                            try {
                                quantity = Integer.parseInt(quantityText);
                            } catch (NumberFormatException e) {
                                editQuantity.setError("Enter a valid quantity.");
                                return;
                            }

                            if (quantity <= 0) {
                                editQuantity.setError(
                                        "Quantity must be greater than zero."
                                );
                                return;
                            }

                            // Validate barcode
                            if (barcode.isEmpty()) {
                                editBarcode.setError(
                                        "Enter barcode"
                                );
                                return;
                            }

                            // Prevent multiple requests
                            if (!beginInventoryRequest("Item updated.")) {
                                return;
                            }

                            // Send update request
                            setupUpdatePending = true;
                            sync.update(itemId, name, quantity, barcode, userId);
                            dialog.dismiss();
                        })
        );
        dialog.show();
    }






    @Override
    protected void onDestroy() {
        destroyed = true;
        historyReadGeneration++;
        closeDatabaseWhenIdle();
        super.onDestroy();
    }

    private void closeDatabaseWhenIdle() {
        if (!destroyed || requestInFlight || databaseClosing) {
            return;
        }
        // Wait for a pending DataSync write and any queued history reads before
        // closing the helper. Network callbacks arrive after their cache write.
        databaseClosing = true;
        historyReader.execute(() -> {
            if (databaseHelper != null) {
                databaseHelper.close();
            }
        });
        historyReader.shutdown();
    }

    //items that only have barcode basically
    // Will need to use a new type of class so that it can actually save them even without names.
    private static class IncompleteItem {
        int itemId;
        String barcode;
        int quantity;

        IncompleteItem(int itemId, String barcode, int quantity) {
            this.itemId = itemId;
            this.barcode = barcode;
            this.quantity = quantity;
        }
    }

    private void checkIncompleteItems() {
        //need to clean incomplete items before checking again.
        incompleteItems.clear();
        Cursor cursor = databaseHelper.getInventory();

        if (cursor != null) {
            try {
                int idColumn = cursor.getColumnIndexOrThrow("item_id");
                int nameColumn = cursor.getColumnIndexOrThrow("item_name");
                int quantityColumn = cursor.getColumnIndexOrThrow("quantity");
                int barcodeColumn = cursor.getColumnIndexOrThrow("item_barcode");
                while (cursor.moveToNext()) {
                    String name = cursor.getString(nameColumn);
                    if (name == null || name.trim().isEmpty()) {
                        incompleteItems.add(new IncompleteItem(
                                cursor.getInt(idColumn),
                                cursor.getString(barcodeColumn),
                                cursor.getInt(quantityColumn)
                        ));
                    }
                }
            } finally {
                cursor.close();
            }
        }

        updateIncompleteNotification();
    }

    private void updateIncompleteNotification() {
        int count = incompleteItems.size();
        if (count == 0) {
            layoutIncompleteNotice.setVisibility(View.GONE);
            return;
        }
        layoutIncompleteNotice.setVisibility(View.VISIBLE);
        String message = "You have " + count + " item(s) not configured";
        textIncompleteNotice.setText(message);
    }

    private void showNextIncompleteItem() {

        if (incompleteItems.isEmpty()) {
            Toast.makeText(this, "All inventory items have been configured!", Toast.LENGTH_LONG).show();
            updateIncompleteNotification();
            updateInventoryDisplay();
            return;
        }

        if (currentIncompleteIndex >= incompleteItems.size()) {
            currentIncompleteIndex = 0;
        }

        IncompleteItem item = incompleteItems.get(currentIncompleteIndex);
        showIncompleteItemDialog(item);
    }
    private void showIncompleteItemDialog(IncompleteItem item) {

        LinearLayout dialogLayout = new LinearLayout(this);
        dialogLayout.setOrientation(LinearLayout.VERTICAL);
        dialogLayout.setPadding(48, 16, 48, 0);

        EditText editName = new EditText(this);
        editName.setHint("Item name");
        editName.setSingleLine(true);
        dialogLayout.addView(editName);

        EditText editQuantity = new EditText(this);
        editQuantity.setHint("Quantity");
        editQuantity.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        editQuantity.setText(String.valueOf(item.quantity));
        dialogLayout.addView(editQuantity);

        EditText editDescription = new EditText(this);
        editDescription.setHint("Description (optional)");
        dialogLayout.addView(editDescription);

        TextView barcodeText = new TextView(this);
        barcodeText.setText("Barcode: " + item.barcode);
        barcodeText.setPadding(0, 16, 0, 16);
        dialogLayout.addView(barcodeText);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Configure Inventory Item")
                .setMessage("Please provide the missing information.")
                .setView(dialogLayout)
                .setPositiveButton("Save", null)
                .create();

        // User cannot skip incomplete items.
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnShowListener(ignored ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(v -> {

                            String name = editName.getText().toString().trim();

                            String quantityText = editQuantity.getText().toString().trim();

                            String description = editDescription.getText().toString().trim();

                            if (name.isEmpty()) {
                                editName.setError("Enter an item name.");
                                return;
                            }

                            int quantity;
                            try {
                                quantity = Integer.parseInt(quantityText);
                            } catch (NumberFormatException e) {
                                editQuantity.setError("Enter a valid quantity.");
                                return;
                            }

                            if (quantity <= 0) {
                                editQuantity.setError("Quantity must be greater than zero.");
                                return;
                            }
                            if (!beginInventoryRequest("Item updated.")) {
                                return;
                            }
                            // Mark this as an incomplete-item setup update.
                            setupUpdatePending = true;
                            sync.update(item.itemId, name, quantity, item.barcode, userId);
                            dialog.dismiss();
                        })
        );
        dialog.show();
    }


}

