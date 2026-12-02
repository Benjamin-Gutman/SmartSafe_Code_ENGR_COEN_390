package com.example.safeui.http_handler;

import android.content.Intent;
import android.os.Looper;

import com.example.safeui.R;
import com.example.safeui.activities.MainActivity;
import com.example.safeui.activities.SafeActivity;
import com.google.gson.Gson;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
public class AccessHistoryNavigationTest {
    private ActivityController<TestMainActivity> lifecycle;
    private TestMainActivity activity;

    @Before public void setUp() {
        Intent intent = new Intent().putExtra("username", "JJ");
        lifecycle = Robolectric.buildActivity(TestMainActivity.class, intent).setup();
        activity = lifecycle.get();
    }

    @After public void tearDown() {
        lifecycle.pause().stop().destroy();
    }

    private void account(boolean admin, boolean canOpen) {
        activity.replyCallback.onReply(new Gson().fromJson(
                "{\"status\":\"ok\",\"command\":\"getUserByUsername\",\"user\":{"
                        + "\"user_id\":9,\"username\":\"JJ\",\"isAdmin\":" + admin
                        + ",\"hasOpenDoorPrivilege\":" + canOpen + "}}", Models.Reply.class));
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void anAdministratorWithoutDoorPrivilegeCanNavigateToManageSafe() {
        account(true, false);
        activity.findViewById(R.id.buttonOpenSafe).performClick();
        Intent next = shadowOf(activity).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(SafeActivity.class.getName(), next.getComponent().getClassName());
        assertEquals("JJ", next.getStringExtra("username"));
        assertEquals(9, next.getIntExtra("user_id", -1));
    }

    @Test public void aRegularUserWithDoorPrivilegeStillNavigatesToManageSafe() {
        account(false, true);
        activity.findViewById(R.id.buttonOpenSafe).performClick();
        Intent next = shadowOf(activity).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(SafeActivity.class.getName(), next.getComponent().getClassName());
    }

    @Test public void aRegularUserWithoutDoorPrivilegeCannotNavigateToManageSafe() {
        account(false, false);
        activity.findViewById(R.id.buttonOpenSafe).performClick();
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void navigationWaitsUntilAccountPermissionsAreKnown() {
        activity.findViewById(R.id.buttonOpenSafe).performClick();
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void inventoryNavigationWaitsForTheServerAccountId() {
        activity.findViewById(R.id.buttonInventory).performClick();
        assertNull(shadowOf(activity).getNextStartedActivity());
        account(false, true);
        activity.findViewById(R.id.buttonInventory).performClick();
        Intent next = shadowOf(activity).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(9, next.getIntExtra("user_id", -1));
    }

    public static class TestMainActivity extends MainActivity {
        ClientSocket.ReplyCallback replyCallback;

        @Override protected DataSync createDataSync(InventoryStore inventoryStore, UserStore userStore) {
            return new DataSync(this, inventoryStore, null, userStore,
                    (command, callback) -> replyCallback = callback);
        }
    }
}
