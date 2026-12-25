package org.catalogueoflife.editor.coldp.imprt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.csv.ColdpReader;

// The names of a ColDP archive, one at a time, whichever files it has them in. They come in the same
// order each time, so the import can read them twice instead of holding them all.
interface UsageRows {

  // One name with the columns of the combined NameUsage file.
  interface Row {
    String get(ColdpTerm column);

    // A synonym can have several accepted names: the taxon ids beyond the one in parentID.
    default List<String> otherAccepted() {
      return List.of();
    }

    // Further ids the archive has for the same name.
    default List<String> otherIds() {
      return List.of();
    }
  }

  void forEach(Consumer<Row> consumer);

  // What the first reading found wrong with the files.
  void reportProblems(ImportContext ctx);

  static UsageRows of(ColdpReader reader) {
    return reader.hasSchema(ColdpTerm.NameUsage) ? new Combined(reader) : new Separate(reader);
  }

  // NameUsage.tsv. Our own export writes a synonym with several accepted names as a row "12" plus one
  // row "12-<accepted ID>" for each further one, which are read back as one synonym here.
  final class Combined implements UsageRows {

    private static final Pattern FURTHER_ACCEPTED = Pattern.compile("^(\\d+)-(\\d+)$");

    private final ColdpReader reader;
    private final Set<String> furtherIds = new HashSet<>();
    private final Map<String, List<String>> furtherAccepted = new HashMap<>();

    Combined(ColdpReader reader) {
      this.reader = reader;
      record Further(String id, String primary, String accepted, String name) {}
      List<Further> candidates = new ArrayList<>();
      Map<String, String> primaryNames = new HashMap<>();
      reader.stream(ColdpTerm.NameUsage).forEach(rec -> {
        String id = rec.get(ColdpTerm.ID);
        Matcher m = id == null ? null : FURTHER_ACCEPTED.matcher(id);
        if (m != null && m.matches()) {
          candidates.add(new Further(id, m.group(1), m.group(2), rec.get(ColdpTerm.scientificName)));
          primaryNames.put(m.group(1), null);
        }
      });
      if (candidates.isEmpty()) {
        return;
      }
      reader.stream(ColdpTerm.NameUsage).forEach(rec -> {
        if (primaryNames.containsKey(rec.get(ColdpTerm.ID))) {
          primaryNames.putIfAbsent(rec.get(ColdpTerm.ID), rec.get(ColdpTerm.scientificName));
        }
      });
      for (Further f : candidates) {
        // Such an ID can also just be an ID.
        if (f.name() != null && f.name().equals(primaryNames.get(f.primary()))) {
          furtherIds.add(f.id());
          furtherAccepted.computeIfAbsent(f.primary(), p -> new ArrayList<>()).add(f.accepted());
        }
      }
    }

    @Override
    public void forEach(Consumer<Row> consumer) {
      reader.stream(ColdpTerm.NameUsage).forEach(rec -> {
        if (!furtherIds.contains(rec.get(ColdpTerm.ID))) {
          consumer.accept(new Row() {
            @Override
            public String get(ColdpTerm column) {
              return rec.get(column);
            }

            @Override
            public List<String> otherAccepted() {
              return furtherAccepted.getOrDefault(rec.get(ColdpTerm.ID), List.of());
            }
          });
        }
      });
    }

    @Override
    public void reportProblems(ImportContext ctx) {}
  }

  // Name.tsv with Taxon.tsv and Synonym.tsv, which say how each name is used. Several taxa with the same
  // name become several names here. Several synonym rows with the same name are one synonym with several
  // accepted names, unless they differ in status or name phrase. A name that is not used at all is
  // imported as a bare name.
  final class Separate implements UsageRows {

    private static final List<ColdpTerm> TAXON_COLUMNS = List.of(ColdpTerm.namePhrase, ColdpTerm.referenceID,
        ColdpTerm.remarks, ColdpTerm.alternativeID, ColdpTerm.ordinal, ColdpTerm.extinct, ColdpTerm.environment,
        ColdpTerm.temporalRangeStart, ColdpTerm.temporalRangeEnd);
    private static final int NAME_PHRASE = 0;
    private static final int REFERENCE_ID = 1;
    private static final int REMARKS = 2;

    // A Taxon or Synonym row, or several of the same synonym.
    private static final class Use {
      final boolean synonym;
      final String id;
      final String status;
      final String parentId;
      final String[] values = new String[TAXON_COLUMNS.size()];
      List<String> otherIds = List.of();
      List<String> otherAccepted = List.of();

      Use(boolean synonym, String id, String status, String parentId) {
        this.synonym = synonym;
        this.id = id;
        this.status = status;
        this.parentId = parentId;
      }

      void add(Use other) {
        if (other.id != null) {
          otherIds = with(otherIds, other.id);
        }
        if (other.parentId != null) {
          otherAccepted = with(otherAccepted, other.parentId);
        }
        values[REFERENCE_ID] = join(values[REFERENCE_ID], other.values[REFERENCE_ID], ",");
        values[REMARKS] = join(values[REMARKS], other.values[REMARKS], "; ");
      }

      private static List<String> with(List<String> list, String value) {
        List<String> longer = new ArrayList<>(list);
        longer.add(value);
        return longer;
      }
    }

    private static final class Uses {
      final List<Use> list = new ArrayList<>(1);
      int lastReading;
    }

    private static final Use UNUSED = new Use(false, null, "bare name", null);

    private final ColdpReader reader;
    private final Map<String, Uses> usesOfName = new LinkedHashMap<>();
    private final Set<String> repeatedNames = new HashSet<>();
    private int reading;
    private int unused;

    Separate(ColdpReader reader) {
      this.reader = reader;
      reader.stream(ColdpTerm.Taxon).forEach(rec -> {
        boolean provisional = Boolean.TRUE.equals(ColdpParse.boolOrNull(rec.get(ColdpTerm.provisional)));
        read(rec, new Use(false, rec.get(ColdpTerm.ID), provisional ? "provisionally accepted" : "accepted",
            rec.get(ColdpTerm.parentID)));
      });
      if (reader.hasSchema(ColdpTerm.Synonym)) {
        reader.stream(ColdpTerm.Synonym).forEach(rec -> {
          String status = rec.get(ColdpTerm.status);
          read(rec, new Use(true, rec.get(ColdpTerm.ID), status == null ? "synonym" : status,
              rec.get(ColdpTerm.taxonID)));
        });
      }
    }

    private void read(VerbatimRecord rec, Use use) {
      for (int i = 0; i < use.values.length; i++) {
        use.values[i] = rec.get(TAXON_COLUMNS.get(i));
      }
      Uses uses = usesOfName.computeIfAbsent(String.valueOf(rec.get(ColdpTerm.nameID)), n -> new Uses());
      if (use.synonym) {
        for (Use u : uses.list) {
          if (u.synonym && u.status.equalsIgnoreCase(use.status)
              && Objects.equals(u.values[NAME_PHRASE], use.values[NAME_PHRASE])) {
            u.add(use);
            return;
          }
        }
      }
      uses.list.add(use);
    }

    @Override
    public void forEach(Consumer<Row> consumer) {
      reading++;
      unused = 0;
      reader.stream(ColdpTerm.Name).forEach(name -> {
        String id = name.get(ColdpTerm.ID);
        Uses uses = id == null ? null : usesOfName.get(id);
        if (uses == null) {
          unused++;
          consumer.accept(new NamedUse(name, UNUSED));
        } else if (uses.lastReading == reading) {
          repeatedNames.add(id);
        } else {
          uses.lastReading = reading;
          uses.list.forEach(use -> consumer.accept(new NamedUse(name, use)));
        }
      });
    }

    @Override
    public void reportProblems(ImportContext ctx) {
      usesOfName.forEach((nameId, uses) -> {
        if (uses.lastReading == 0) {
          uses.list.forEach(use ->
              ctx.issue("name_usage", use.id, "nameID " + nameId + " not found in Name.tsv"));
        }
      });
      repeatedNames.forEach(id ->
          ctx.issue("name_usage", id, "duplicate ID in Name.tsv — only the first row was imported"));
      if (unused > 0) {
        ctx.issue("name_usage", null, unused + (unused == 1 ? " name is" : " names are")
            + " used by no taxon or synonym — imported as Unassessed");
      }
    }

    // Some columns are called differently in the Name file, and some exist in both.
    private record NamedUse(VerbatimRecord name, Use use) implements Row {

      @Override
      public String get(ColdpTerm column) {
        return switch (column) {
          case ID -> use.id;
          case nameID -> name.get(ColdpTerm.ID);
          case parentID -> use.parentId;
          case status -> use.status;
          case genericName -> name.get(ColdpTerm.genus);
          case nameReferenceID -> name.get(ColdpTerm.referenceID);
          case namePublishedInYear -> name.get(ColdpTerm.publishedInYear);
          case namePublishedInPage -> name.get(ColdpTerm.publishedInPage);
          case namePublishedInPageLink -> name.get(ColdpTerm.publishedInPageLink);
          case nameStatus -> name.get(ColdpTerm.status);
          case remarks -> join(name.get(column), use.values[REMARKS], "; ");
          case alternativeID -> join(name.get(column), use.values[TAXON_COLUMNS.indexOf(column)], ",");
          default -> {
            int i = TAXON_COLUMNS.indexOf(column);
            yield i < 0 ? name.get(column) : use.values[i];
          }
        };
      }

      @Override
      public List<String> otherAccepted() {
        return use.otherAccepted;
      }

      @Override
      public List<String> otherIds() {
        return use.otherIds;
      }
    }
  }

  // Both values, or one if they are the same or one is missing.
  private static String join(String a, String b, String separator) {
    return a == null || a.isBlank() ? b : b == null || b.isBlank() || a.equals(b) ? a : a + separator + b;
  }
}
