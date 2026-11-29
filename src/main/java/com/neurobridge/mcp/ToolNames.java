package com.neurobridge.mcp;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class ToolNames {
    private ToolNames() {}

    static List<String> closest(String query, List<String> names) {
        String key = query.toLowerCase(Locale.ROOT);
        return names.stream()
                .sorted(Comparator.comparingInt(name -> score(key, name.toLowerCase(Locale.ROOT))))
                .limit(3)
                .toList();
    }

    private static int score(String query, String name) {
        if (name.equals(query)) return 0;
        if (name.startsWith(query + "/")) return 1;
        if (name.startsWith(query)) return 2;
        if (name.contains(query)) return 3;
        return 4 + editDistance(query, name);
    }

    private static int editDistance(String query, String name) {
        int[] row = new int[name.length() + 1];
        for (int j = 0; j < row.length; j++) row[j] = j;
        for (int i = 1; i <= query.length(); i++) {
            int diagonal = row[0];
            row[0] = i;
            for (int j = 1; j < row.length; j++) {
                int above = row[j];
                int change = query.charAt(i - 1) == name.charAt(j - 1) ? 0 : 1;
                row[j] = Math.min(diagonal + change, Math.min(above, row[j - 1]) + 1);
                diagonal = above;
            }
        }
        return row[name.length()];
    }
}
