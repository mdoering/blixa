package org.catalogueoflife.editor.merge;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

// Finds the text most similar to a given one, scored like pg_trgm's similarity(): the share of
// three-letter sequences both have. It only looks at texts that share a rare word with the given one,
// or for single words the first three or last four letters. That misses a pair with a typo in every
// word, but takes microseconds, while the same search in the database took 150 ms per name in a
// project of one million.
final class TrigramIndex {

  // How many of a text's words, the rarest first, are looked up.
  private static final int MAX_KEYS = 4;

  record Hit(int id, double score) {}

  private static final class Entry {
    final int id;
    final String text;
    long[] trigrams;

    Entry(int id, String text) {
      this.id = id;
      this.text = text;
    }

    long[] trigrams() {
      if (trigrams == null) {
        trigrams = TrigramIndex.trigrams(text);
      }
      return trigrams;
    }
  }

  private final Map<String, List<Entry>> byKey = new HashMap<>();

  // Only texts of the same group are compared, e.g. names of the same rank.
  void add(int id, String text, String group) {
    if (text == null) {
      return;
    }
    Entry e = new Entry(id, text);
    for (String key : keys(text, group)) {
      byKey.computeIfAbsent(key, k -> new ArrayList<>(1)).add(e);
    }
  }

  // The best hit with at least the given score, the lowest id winning a tie; null if there is none.
  Hit best(String text, String group, double threshold) {
    if (text == null) {
      return null;
    }
    long[] trigrams = trigrams(text);
    Set<Entry> seen = new HashSet<>();
    Hit best = null;
    List<List<Entry>> candidates = keys(text, group).stream().map(byKey::get).filter(c -> c != null)
        .sorted(Comparator.comparingInt(List::size)).limit(MAX_KEYS).toList();
    for (List<Entry> entries : candidates) {
      for (Entry e : entries) {
        if (!seen.add(e)) {
          continue;
        }
        double score = similarity(trigrams, e.trigrams());
        if (score >= threshold && (best == null || score > best.score()
            || score == best.score() && e.id < best.id())) {
          best = new Hit(e.id, score);
        }
      }
    }
    return best;
  }

  private static Set<String> keys(String text, String group) {
    List<String> words = words(text);
    Set<String> keys = new HashSet<>();
    if (words.size() == 1) {
      String w = words.get(0);
      keys.add(group + "^" + w.substring(0, Math.min(3, w.length())));
      keys.add(group + "$" + w.substring(Math.max(0, w.length() - 4)));
    } else {
      words.forEach(w -> keys.add(group + "=" + w));
    }
    return keys;
  }

  private static List<String> words(String text) {
    List<String> words = new ArrayList<>();
    String s = text.toLowerCase(Locale.ROOT);
    int start = -1;
    for (int i = 0; i <= s.length(); i++) {
      boolean inWord = i < s.length() && Character.isLetterOrDigit(s.charAt(i));
      if (inWord && start < 0) {
        start = i;
      } else if (!inWord && start >= 0) {
        words.add(s.substring(start, i));
        start = -1;
      }
    }
    return words;
  }

  // The distinct trigrams of all words, each padded with two spaces before and one after, sorted.
  private static long[] trigrams(String text) {
    List<String> words = words(text);
    long[] all = new long[words.stream().mapToInt(w -> w.length() + 1).sum()];
    int n = 0;
    for (String word : words) {
      String w = "  " + word + " ";
      for (int i = 0; i + 3 <= w.length(); i++) {
        all[n++] = (long) w.charAt(i) << 32 | (long) w.charAt(i + 1) << 16 | w.charAt(i + 2);
      }
    }
    Arrays.sort(all);
    return Arrays.stream(all).distinct().toArray();
  }

  private static double similarity(long[] a, long[] b) {
    int shared = 0;
    for (int i = 0, j = 0; i < a.length && j < b.length; ) {
      if (a[i] == b[j]) {
        shared++;
        i++;
        j++;
      } else if (a[i] < b[j]) {
        i++;
      } else {
        j++;
      }
    }
    int union = a.length + b.length - shared;
    return union == 0 ? 0 : (double) shared / union;
  }
}
