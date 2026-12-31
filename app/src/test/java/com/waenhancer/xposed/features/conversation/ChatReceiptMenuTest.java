package com.waenhancer.xposed.features.conversation;

import android.view.Menu;
import android.view.MenuItem;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class ChatReceiptMenuTest {
    private final Set<Integer> items = new HashSet<>();
    private final MenuItem item = (MenuItem) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{MenuItem.class}, (p, method, args) -> null);
    private final Menu menu = (Menu) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{Menu.class}, (p, method, args) -> {
                if ("findItem".equals(method.getName())) return items.contains(args[0]) ? item : null;
                if ("removeItem".equals(method.getName())) items.remove(args[0]);
                return null;
            });

    private void chat() {
        if (ChatReceiptMenu.needsChatAction(menu, true)) assertTrue(items.add(ChatReceiptMenu.CHAT));
    }

    private void select() {
        if (ChatReceiptMenu.needsSelectionAction(menu, true)) assertTrue(items.add(ChatReceiptMenu.SELECTED));
    }

    @Test public void selectionWinsInEitherOrderAndRebindsAreIdempotent() {
        chat();
        chat();
        assertEquals(Set.of(ChatReceiptMenu.CHAT), items);
        select();
        select();
        chat();
        assertEquals(Set.of(ChatReceiptMenu.SELECTED), items);
        assertFalse(ChatReceiptMenu.needsSelectionAction(menu, false));
        assertTrue(items.isEmpty());
        chat();
        assertEquals(Set.of(ChatReceiptMenu.CHAT), items);
    }

    @Test public void disabledManualButtonDoesNotRemoveSelectionOrHostItems() {
        items.add(42);
        select();
        assertFalse(ChatReceiptMenu.needsChatAction(menu, false));
        assertEquals(Set.of(42, ChatReceiptMenu.SELECTED), items);
    }
}
