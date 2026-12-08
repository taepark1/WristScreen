package io.github.wristscreen.phone;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

final class FavoriteDecks {
    static final class Entry {
        final long id;
        final String name;

        Entry(long id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private final SharedPreferences prefs;

    FavoriteDecks(Context context) {
        prefs = context.getSharedPreferences("favorite_decks", Context.MODE_PRIVATE);
    }

    List<Entry> entries() {
        List<Entry> decks = new ArrayList<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getKey().startsWith("deck.") && entry.getValue() instanceof String) {
                try {
                    long id = Long.parseLong(entry.getKey().substring(5));
                    if (id > 0) decks.add(new Entry(id, (String) entry.getValue()));
                } catch (NumberFormatException ignored) {
                    // Ignore malformed preference keys left by an interrupted import.
                }
            }
        }
        decks.sort(Comparator.comparing((Entry e) -> e.name, String.CASE_INSENSITIVE_ORDER)
                .thenComparingLong(e -> e.id));
        return decks;
    }

    boolean contains(long id) { return prefs.contains("deck." + id); }
    void put(long id, String name) { prefs.edit().putString("deck." + id, name).apply(); }
    void remove(long id) { prefs.edit().remove("deck." + id).apply(); }
    String watch() { return prefs.getString("watch", ""); }
    void rememberWatch(String address) { prefs.edit().putString("watch", address).apply(); }
}
