package org.catalogueoflife.editor.name;

import java.text.Normalizer;
import java.util.Map;

// Turns the LaTeX found in BibTeX fields into plain Unicode text: accents (M{\"u}ller, \v{C}ern\'y),
// special letters ({\ss}, \o), escaped characters (\&), dashes and quotes. Grouping braces are dropped,
// and of an unknown command only its argument is kept (\emph{Aus bus} -> Aus bus). jbibtex has a LaTeX
// printer, but it loses most accented letters (\c{c}, \'{\i}) and rejects "~".
final class LatexText {

  // accent command -> combining character
  private static final Map<String, String> ACCENTS = Map.ofEntries(Map.entry("`", "\u0300"),
      Map.entry("'", "\u0301"), Map.entry("^", "\u0302"), Map.entry("~", "\u0303"), Map.entry("=", "\u0304"),
      Map.entry("u", "\u0306"), Map.entry(".", "\u0307"), Map.entry("\"", "\u0308"), Map.entry("r", "\u030A"),
      Map.entry("H", "\u030B"), Map.entry("v", "\u030C"), Map.entry("d", "\u0323"), Map.entry("c", "\u0327"),
      Map.entry("k", "\u0328"), Map.entry("b", "\u0331"));

  private static final Map<String, String> SYMBOLS = Map.ofEntries(Map.entry("ss", "ß"), Map.entry("o", "ø"),
      Map.entry("O", "Ø"), Map.entry("l", "ł"), Map.entry("L", "Ł"), Map.entry("ae", "æ"), Map.entry("AE", "Æ"),
      Map.entry("oe", "œ"), Map.entry("OE", "Œ"), Map.entry("aa", "å"), Map.entry("AA", "Å"),
      Map.entry("i", "ı"), Map.entry("j", "ȷ"), Map.entry("dh", "ð"), Map.entry("DH", "Ð"), Map.entry("dj", "đ"),
      Map.entry("DJ", "Đ"), Map.entry("th", "þ"), Map.entry("TH", "Þ"), Map.entry("ng", "ŋ"), Map.entry("NG", "Ŋ"),
      Map.entry("S", "§"), Map.entry("times", "×"), Map.entry("copyright", "©"), Map.entry("ldots", "…"),
      Map.entry("dots", "…"), Map.entry("textendash", "–"), Map.entry("textemdash", "—"),
      Map.entry("textquoteright", "’"), Map.entry("textquoteleft", "‘"), Map.entry("textquotedblleft", "“"),
      Map.entry("textquotedblright", "”"), Map.entry("textasciitilde", "~"), Map.entry("textunderscore", "_"),
      Map.entry("textbackslash", "\\"));

  private final String in;
  private int pos;

  private LatexText(String in) {
    this.in = in;
  }

  static String decode(String latex) {
    String text = new LatexText(latex).text(false);
    return Normalizer.normalize(text, Normalizer.Form.NFC).replaceAll("\\s+", " ").trim();
  }

  // Up to the end, or in a group up to its closing brace.
  private String text(boolean group) {
    StringBuilder out = new StringBuilder();
    while (pos < in.length()) {
      if (group && in.charAt(pos) == '}') {
        pos++;
        break;
      }
      out.append(next());
    }
    return out.toString();
  }

  // The next character, command or whole group.
  private String next() {
    char c = in.charAt(pos++);
    return switch (c) {
      case '{' -> text(true);
      case '}' -> "";
      case '~' -> " ";
      case '\\' -> command();
      case '-' -> follows("--") ? "—" : follows("-") ? "–" : "-";
      case '`' -> follows("`") ? "“" : "`";
      case '\'' -> follows("'") ? "”" : "'";
      default -> String.valueOf(c);
    };
  }

  private boolean follows(String s) {
    if (!in.startsWith(s, pos)) {
      return false;
    }
    pos += s.length();
    return true;
  }

  private String command() {
    if (pos >= in.length()) {
      return "";
    }
    int start = pos;
    while (pos < in.length() && isLetter(in.charAt(pos))) {
      pos++;
    }
    boolean word = pos > start;
    if (word) {
      skipSpace(); // a space only ends the command's name
    } else {
      pos++;
    }
    String name = word ? in.substring(start, pos).trim() : in.substring(start, pos);
    if (ACCENTS.containsKey(name)) {
      skipSpace();
      return accented(ACCENTS.get(name));
    }
    if (word) {
      return SYMBOLS.getOrDefault(name, "");
    }
    return switch (name) {
      case "\\" -> " "; // line break
      case "-", "/", "," -> "";
      default -> name; // \& \% \_ \{ ...
    };
  }

  private String accented(String mark) {
    String base = pos < in.length() ? next() : "";
    if (base.isEmpty()) {
      return "";
    }
    // an accent replaces the dot of an i or j, so LaTeX writes them without one
    base = switch (base.charAt(0)) {
      case 'ı' -> "i" + base.substring(1);
      case 'ȷ' -> "j" + base.substring(1);
      default -> base;
    };
    return base.charAt(0) + mark + base.substring(1);
  }

  private void skipSpace() {
    while (pos < in.length() && Character.isWhitespace(in.charAt(pos))) {
      pos++;
    }
  }

  private static boolean isLetter(char c) {
    return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
  }
}
