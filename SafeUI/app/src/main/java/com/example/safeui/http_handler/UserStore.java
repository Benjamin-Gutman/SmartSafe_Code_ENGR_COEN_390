package com.example.safeui.http_handler;

import android.content.ContentValues;
import android.database.sqlite.SQLiteDatabase;
import com.example.safeui.DatabaseHelper;
import java.util.List;


public class UserStore implements DataSync.UserLocalStore {

    private static final String TABLE = "users";

    private final DatabaseHelper helper;

    public UserStore(DatabaseHelper helper)
    {
        this.helper = helper;
    }

    // upload/insert user into table
    @Override 
    public void upsert(Models.User user)
    {
        if (user == null){
            return;
        }
        writeUser(helper.getWritableDatabase(), user);
    }

    @Override
    public void remove(String username) {
        if (username == null || username.trim().isEmpty()) {
            return;
        }

        helper.getWritableDatabase().delete(
                TABLE,
                "username = ? COLLATE NOCASE",
                new String[]{username}
        );
    }

    //Sync local users with server list
    @Override
    public void replaceAll(List<Models.User> users) {
        if (users == null) {
            return;
        }

        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();

        try {
            // Update or insert all users received from the server.
            for (Models.User user : users) {
                if (user != null) {
                    writeUser(db, user);
                }
            }

            // Build a list of usernames that still exist on the server.
            List<String> validUsernames = new java.util.ArrayList<>();

            for (Models.User user : users) {
                if (user != null && user.username != null) {
                    validUsernames.add(user.username);
                }
            }

            // Delete local users that no longer exist on the server.
            if (validUsernames.isEmpty()) {
                db.delete(TABLE, null, null);
            } else {
                StringBuilder selection = new StringBuilder("username COLLATE NOCASE NOT IN (" );

                String[] args = new String[validUsernames.size()];

                for (int i = 0; i < validUsernames.size(); i++) {
                    if (i > 0) {
                        selection.append(",");
                    }
                    selection.append("?");
                    args[i] = validUsernames.get(i);
                }
                selection.append(")");

                db.delete(TABLE, selection.toString(), args);
            }

            db.setTransactionSuccessful();

        } finally {
            db.endTransaction();
        }
    }

    private void writeUser(SQLiteDatabase db, Models.User user) {
        if (user == null || user.username == null) return;

        ContentValues cv = new ContentValues();

        cv.put("username", user.username);
        cv.put("role", user.isAdmin ? "admin" : "user");
        cv.put("can_open_safe", user.hasOpenDoorPrivilege ? 1 : 0);

        // First, update the user using their username.
        // Username is unique in the local database.
        int rows = db.update(
                TABLE,
                cv,
                "username = ? COLLATE NOCASE",
                new String[]{user.username}
        );

        // The user already exists locally, so we are finished.
        if (rows > 0) {
            return;
        }

        // Otherwise, insert the user as a new local record.
        // Keep the server ID so existing server-ID-based operations
        // continue to work for newly synchronized users.
        //cv.put("id", user.user_id);
        cv.put("password_hash", "");
        cv.put("password_salt", "");

        db.insertOrThrow(TABLE, null, cv);
    }


}
