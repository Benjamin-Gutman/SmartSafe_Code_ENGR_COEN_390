package com.example.safeui;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Arrays;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class DatabaseHelper extends SQLiteOpenHelper {
    private static final String DATABASE_NAME = "SafeInventory.db";
    private static final int DATABASE_VERSION = 15;

    public static final String INVENTORY_HISTORY_CACHE = "inventory_history_cache";

    private static final String USERS_TABLE = "users";

    public DatabaseHelper(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        String createUsersTable =
                "CREATE TABLE " + USERS_TABLE + " (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "username TEXT NOT NULL COLLATE NOCASE UNIQUE, " +
                        "password_hash TEXT NOT NULL, " +
                        "password_salt TEXT NOT NULL, " +
                        "role TEXT NOT NULL DEFAULT 'user', " +
                        "can_open_safe INTEGER NOT NULL DEFAULT 0) ";

        db.execSQL(createUsersTable);

        db.execSQL(
                "CREATE TABLE inventory (" +
                        "item_id INTEGER PRIMARY KEY, " +
                        "item_name TEXT NOT NULL COLLATE NOCASE, " +
                        "description TEXT NOT NULL DEFAULT '', " +
                        "quantity INTEGER NOT NULL DEFAULT 0 CHECK(quantity >= 0) ," +
                        "item_barcode TEXT NOT NULL DEFAULT '')"
        );

        db.execSQL(
                "CREATE TABLE inventory_history (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "item_id INTEGER, " +
                        "item_name TEXT NOT NULL, " +
                        "username TEXT NOT NULL, " +
                        "action TEXT NOT NULL, " +
                        "quantity_change INTEGER NOT NULL, " +
                        "item_barcode TEXT NOT NULL, " +
                        "event_time TEXT NOT NULL)"
        );

        createInventoryHistoryCache(db);
    }

    // A separate server cache preserves the older local-history table and its data.
    // There is no foreign key to inventory: history must survive item deletion.
    private void createInventoryHistoryCache(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS " + INVENTORY_HISTORY_CACHE + " (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "item_id INTEGER NOT NULL, " +
                "item_name TEXT NOT NULL, " +
                "username TEXT, " +
                "user_id INTEGER, " +
                "server_history_id INTEGER, " +
                "actor_source TEXT, " +
                "quantity INTEGER NOT NULL, " +
                "action TEXT NOT NULL, " +
                "timestamp TEXT NOT NULL, " +
                "timestamp_micros INTEGER NOT NULL, " +
                "source_order INTEGER NOT NULL, " +
                "quantity_change INTEGER ," +
                "item_barcode TEXT)");
        db.execSQL("CREATE INDEX IF NOT EXISTS inventory_history_cache_item_time ON " +
                INVENTORY_HISTORY_CACHE + " (item_id, timestamp_micros)");
    }

    //added a default user on version 2
    //added histories on version 3

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {

        if (oldVersion < 2) {
            db.execSQL(
                    "ALTER TABLE users ADD COLUMN " +
                            "can_open_safe INTEGER NOT NULL DEFAULT 0"
            );
        }

        if (oldVersion < 3) {
            db.execSQL(
                    "CREATE TABLE inventory (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "name TEXT NOT NULL COLLATE NOCASE UNIQUE, " +
                            "description TEXT NOT NULL DEFAULT '', " +
                            "quantity INTEGER NOT NULL DEFAULT 0 CHECK(quantity >= 0))"
            );

            db.execSQL(
                    "CREATE TABLE inventory_history (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "item_id INTEGER, " +
                            "item_name TEXT NOT NULL, " +
                            "username TEXT NOT NULL, " +
                            "action TEXT NOT NULL, " +
                            "quantity_change INTEGER NOT NULL, " +
                            "event_time TEXT NOT NULL)"
            );
        }

        if (oldVersion < 4) {
            db.execSQL("DROP TABLE IF EXISTS inventory");
            db.execSQL(
                    "CREATE TABLE inventory (" +
                            "item_id INTEGER PRIMARY KEY, " +
                            "item_name TEXT NOT NULL COLLATE NOCASE UNIQUE, " +
                            "description TEXT NOT NULL DEFAULT '', " +
                            "quantity INTEGER NOT NULL DEFAULT 0 CHECK(quantity >= 0))"
            );
        }
        if (oldVersion < 5) {
            createInventoryHistoryCache(db);
        } else if (oldVersion < 6) {
            // Version 5 already has the cache. Add the optional actor without
            // deleting its events, the accounts, or the original local history.
            db.execSQL("ALTER TABLE " + INVENTORY_HISTORY_CACHE +
                    " ADD COLUMN username TEXT");
        }
        if (oldVersion < 7) { //barcode related stuff update
            db.execSQL(
                    "ALTER TABLE inventory " +
                            "ADD COLUMN item_barcode TEXT NOT NULL DEFAULT ''"
            );
        }
        if (oldVersion < 9) {

            db.execSQL(
                    "CREATE TABLE inventory_new (" +
                            "item_id INTEGER PRIMARY KEY, " +
                            "item_name TEXT NOT NULL COLLATE NOCASE, " +
                            "description TEXT NOT NULL DEFAULT '', " +
                            "quantity INTEGER NOT NULL DEFAULT 0 CHECK(quantity >= 0), " +
                            "item_barcode TEXT NOT NULL DEFAULT '')"
            );

            db.execSQL(
                    "INSERT INTO inventory_new " +
                            "(item_id, item_name, description, quantity, item_barcode) " +
                            "SELECT item_id, item_name, description, quantity, item_barcode " +
                            "FROM inventory"
            );

            db.execSQL("DROP TABLE inventory");

            db.execSQL(
                    "ALTER TABLE inventory_new RENAME TO inventory"
            );

        }
        if (oldVersion < 13) {
            boolean hasBarcodeColumn = false;
            try (Cursor cursor = db.rawQuery(
                    "PRAGMA table_info(" + INVENTORY_HISTORY_CACHE + ")", null)) {
                int nameColumn = cursor.getColumnIndexOrThrow("name");
                while (cursor.moveToNext()) {
                    if ("item_barcode".equals(cursor.getString(nameColumn))) {
                        hasBarcodeColumn = true;
                        break;
                    }
                }
            }
            if (!hasBarcodeColumn) {
                db.execSQL("ALTER TABLE " + INVENTORY_HISTORY_CACHE +
                        " ADD COLUMN item_barcode TEXT");
            }
        }

        if (oldVersion < 14) {
            addHistoryColumnIfMissing(db, "user_id", "INTEGER");
            addHistoryColumnIfMissing(db, "server_history_id", "INTEGER");
        }
        if (oldVersion < 15) {
            addHistoryColumnIfMissing(db, "actor_source", "TEXT");
        }




    }


    private void addHistoryColumnIfMissing(SQLiteDatabase db, String column, String type) {
        try (Cursor cursor = db.rawQuery("PRAGMA table_info(" + INVENTORY_HISTORY_CACHE + ")", null)) {
            int name = cursor.getColumnIndexOrThrow("name");
            while (cursor.moveToNext()) {
                if (column.equals(cursor.getString(name))) return;
            }
        }
        db.execSQL("ALTER TABLE " + INVENTORY_HISTORY_CACHE + " ADD COLUMN " + column + " " + type);
    }

    public boolean hasUsers() {
        SQLiteDatabase db = getReadableDatabase();

        try (Cursor cursor = db.rawQuery(
                "SELECT id FROM " + USERS_TABLE + " LIMIT 1",
                null)) {
            return cursor.moveToFirst();
        }
    }

    public boolean createUser(String username, String password) {
        username = username.trim();

        if (username.isEmpty() || password.isEmpty()) {
            return false;
        }

        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);

        String saltString = bytesToHex(salt);
        String passwordHash = hashPassword(password, salt);

        if (passwordHash == null) {
            return false;
        }

        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();

        values.put("username", username);
        values.put("password_hash", passwordHash);
        values.put("password_salt", saltString);

        // The first account becomes the administrator.
        values.put("role", hasUsers() ? "user" : "admin");

        long result = db.insert(USERS_TABLE, null, values);

        return result != -1;
    }

    public boolean validateUser(String username, String password) {
        SQLiteDatabase db = getReadableDatabase();

        try (Cursor cursor = db.query(
                USERS_TABLE,
                new String[]{"password_hash", "password_salt"},
                "username = ?",
                new String[]{username.trim()},
                null, null, null)) {

            if (!cursor.moveToFirst()) {
                return false;
            }

            String storedHash = cursor.getString(0);
            String storedSalt = cursor.getString(1);

            byte[] salt = hexToBytes(storedSalt);
            String enteredHash = hashPassword(password, salt);

            return enteredHash != null &&
                    storedHash.equals(enteredHash);
        }
    }

    private String hashPassword(String password, byte[] salt) {
        try {
            KeySpec spec = new PBEKeySpec(
                    password.toCharArray(),
                    salt,
                    120000,
                    256
            );

            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");

            byte[] hash = factory.generateSecret(spec).getEncoded();

            return bytesToHex(hash);

        } catch (Exception e) {
            return null;
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder result = new StringBuilder();

        for (byte b : bytes) {
            result.append(String.format("%02x", b & 0xff));
        }

        return result.toString();
    }

    private byte[] hexToBytes(String hex) {
        byte[] result = new byte[hex.length() / 2];

        for (int i = 0; i < result.length; i++) {
            int index = i * 2;
            result[i] = (byte) Integer.parseInt(
                    hex.substring(index, index + 2), 16);
        }

        return result;
    }


    public boolean isAdmin(String username) {
        SQLiteDatabase db = getReadableDatabase();

        try (Cursor cursor = db.query(
                "users",
                new String[]{"role"},
                "username = ?",
                new String[]{username},
                null, null, null)) {

            return cursor.moveToFirst()
                    && "admin".equals(cursor.getString(0));
        }
    }

    public boolean hasSafeAccess(String username) {
        SQLiteDatabase db = getReadableDatabase();

        try (Cursor cursor = db.query(
                "users",
                new String[]{"can_open_safe"},
                "username = ?",
                new String[]{username},
                null, null, null)) {

            return cursor.moveToFirst() && cursor.getInt(0) == 1;
        }
    }

    public boolean setSafeAccess(int userId, boolean allowed) {
        SQLiteDatabase db = getWritableDatabase();

        ContentValues values = new ContentValues();
        values.put("can_open_safe", allowed ? 1 : 0);

        int rowsUpdated = db.update(
                "users",
                values,
                "id = ? AND role != ?",
                new String[]{
                        String.valueOf(userId),
                        "admin"
                }
        );

        return rowsUpdated == 1;
    }

    public Cursor getAllUsers() {
        SQLiteDatabase db = getReadableDatabase();

        return db.query(
                "users",
                new String[]{"id", "username",
                        "role", "can_open_safe"},
                null,
                null,
                null,
                null,
                "username COLLATE NOCASE ASC"
        );
    }


    private String getCurrentTimestamp() {
        return new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                Locale.getDefault()
        ).format(new Date());
    }

    public Cursor getInventory() {
        SQLiteDatabase db = getReadableDatabase();

        return db.query(
                "inventory",
                new String[]{"item_id", "item_name", "description", "quantity", "item_barcode"},
                null, null, null, null,
                "item_name COLLATE NOCASE ASC"
        );
    }
}
