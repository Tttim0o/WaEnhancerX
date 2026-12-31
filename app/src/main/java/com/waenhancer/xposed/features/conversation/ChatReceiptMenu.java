package com.waenhancer.xposed.features.conversation;

import android.view.Menu;

/** Selection and chat-wide receipts can share a host Menu during action mode transitions. */
public final class ChatReceiptMenu {
    public static final int CHAT = 0x7EAE0012;
    public static final int SELECTED = 0x7EAE0013;

    private ChatReceiptMenu() {}

    public static boolean needsChatAction(Menu menu, boolean enabled) {
        if (!enabled || menu.findItem(SELECTED) != null) {
            if (menu.findItem(CHAT) != null) menu.removeItem(CHAT);
            return false;
        }
        return menu.findItem(CHAT) == null;
    }

    public static boolean needsSelectionAction(Menu menu, boolean selected) {
        if (menu.findItem(CHAT) != null) menu.removeItem(CHAT);
        if (!selected) {
            if (menu.findItem(SELECTED) != null) menu.removeItem(SELECTED);
            return false;
        }
        return menu.findItem(SELECTED) == null;
    }
}
