package org.catalogueoflife.editor.coldp.imprt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.parser.SafeParser;
import life.catalogue.parser.TaxonomicStatusParser;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata.ColdpMetadataDto;
import org.catalogueoflife.editor.coldp.io.ColdpTsv.RowWriter;
import org.gbif.dwc.Archive;
import org.gbif.dwc.DwcFiles;
import org.gbif.dwc.record.Record;
import org.gbif.dwc.terms.DcTerm;
import org.gbif.dwc.terms.DwcTerm;
import org.gbif.dwc.terms.GbifTerm;
import org.gbif.dwc.terms.IucnTerm;
import org.gbif.dwc.terms.Term;
import org.gbif.utils.file.ClosableIterator;
import org.springframework.stereotype.Component;

// Converts an extracted Darwin Core Archive (Taxon core) into a ColDP staging archive the existing
// import pipeline reads: a combined NameUsage.tsv (accepted taxa with parentID = classification
// parent; synonyms with parentID = their accepted taxon's ID, which the importer turns into a
// synonym_accepted link) plus VernacularName.tsv / Distribution.tsv for the mapped extensions, and a
// minimal metadata.yaml. The importer re-parses scientificName, so no atomized name parts are
// written. See docs/superpowers/specs/2026-07-24-dwca-import-design.md.
@Component
public class DwcaToColdp {

  // The columns of a flat classification, coarsest first. A row without a link to its parent is placed by
  // them, see HigherTaxa.
  private record RankCol(String rank, Term term) {}

  private static final List<RankCol> RANK_COLS = List.of(
      new RankCol("kingdom", DwcTerm.kingdom),
      new RankCol("phylum", DwcTerm.phylum),
      new RankCol("class", DwcTerm.class_),
      new RankCol("order", DwcTerm.order),
      new RankCol("family", DwcTerm.family),
      new RankCol("subfamily", DwcTerm.subfamily),
      new RankCol("genus", DwcTerm.genus),
      new RankCol("subgenus", DwcTerm.subgenus));

  public int convert(Path archiveDir, Path outDir, String title) throws IOException {
    Archive archive = DwcFiles.fromLocation(archiveDir);
    Term coreType = archive.getCore().getRowType();
    if (!DwcTerm.Taxon.equals(coreType)) {
      throw new IllegalArgumentException(
          "DwC-A core must be a Taxon core, but was " + (coreType == null ? "unknown" : coreType.simpleName()));
    }
    boolean hasVernacular = archive.getExtension(GbifTerm.VernacularName) != null;
    boolean hasDistribution = archive.getExtension(GbifTerm.Distribution) != null;
    boolean hasProfile = archive.getExtension(GbifTerm.SpeciesProfile) != null;

    HigherTaxa higherTaxa = new HigherTaxa();
    each(archive.getCore().iterator(), core -> higherTaxa.register(core, id(core)));

    Files.createDirectories(outDir);
    int[] count = {0};
    try (RowWriter usages = new RowWriter(outDir, ColdpTerm.NameUsage);
        RowWriter vernaculars = hasVernacular ? new RowWriter(outDir, ColdpTerm.VernacularName) : null;
        RowWriter distributions = hasDistribution ? new RowWriter(outDir, ColdpTerm.Distribution) : null) {
      higherTaxa.writer = row -> {
        usages.write(row);
        count[0]++;
      };
      each(archive.iterator(), star -> {
        Map<ColdpTerm, String> row = coreRow(star.core(), higherTaxa);
        String taxonId = row.get(ColdpTerm.ID);
        if (taxonId == null) {
          return; // can't be referenced or linked
        }
        if (hasProfile) {
          applySpeciesProfile(row, star.extension(GbifTerm.SpeciesProfile));
        }
        higherTaxa.writer.write(row);
        if (hasVernacular) {
          for (Record r : star.extension(GbifTerm.VernacularName)) {
            vernaculars.write(vernacularRow(taxonId, r));
          }
        }
        if (hasDistribution) {
          for (Record r : star.extension(GbifTerm.Distribution)) {
            distributions.write(distributionRow(taxonId, r));
          }
        }
      });
    }
    String metaTitle = title == null || title.isBlank() ? null : title;
    ColdpMetadata.write(outDir, new ColdpMetadataDto(metaTitle, null, null, null, null, null));
    return count[0];
  }

  @FunctionalInterface
  private interface IOConsumer<T> {
    void write(T value) throws IOException;
  }

  private static <T> void each(ClosableIterator<T> records, IOConsumer<T> consumer) throws IOException {
    try (records) {
      while (records.hasNext()) {
        consumer.write(records.next());
      }
    } catch (IOException | RuntimeException e) {
      throw e;
    } catch (Exception e) { // which only close() can throw
      throw new IOException(e);
    }
  }

  private static String id(Record core) {
    String id = core.id() != null ? core.id() : core.value(DwcTerm.taxonID);
    return isBlank(id) ? null : id.trim();
  }

  private static Map<ColdpTerm, String> coreRow(Record core, HigherTaxa higherTaxa) throws IOException {
    Map<ColdpTerm, String> row = new EnumMap<>(ColdpTerm.class);
    String id = id(core);
    put(row, ColdpTerm.ID, id);
    put(row, ColdpTerm.scientificName, core.value(DwcTerm.scientificName));
    put(row, ColdpTerm.authorship, core.value(DwcTerm.scientificNameAuthorship));
    put(row, ColdpTerm.rank, core.value(DwcTerm.taxonRank));
    put(row, ColdpTerm.nameStatus, core.value(DwcTerm.nomenclaturalStatus));
    put(row, ColdpTerm.namePublishedInYear, core.value(DwcTerm.namePublishedInYear));
    put(row, ColdpTerm.remarks, core.value(DwcTerm.taxonRemarks));

    // An unmapped status goes through as it is: the importer makes it UNASSESSED and reports it.
    String status = status(core);
    put(row, ColdpTerm.status, status == null ? core.value(DwcTerm.taxonomicStatus) : status);
    boolean accepted = isTaxon(status);

    // parentID: an accepted row hangs off parentNameUsageID; a synonym/misapplied off its
    // acceptedNameUsageID (the importer turns a non-accepted row's parentID into a synonym link).
    String parentLink = accepted
        ? core.value(DwcTerm.parentNameUsageID)
        : firstNonBlank(acceptedId(core), core.value(DwcTerm.parentNameUsageID));
    if (isBlank(parentLink) && accepted && id != null) {
      parentLink = higherTaxa.parentOf(core, id);
    }
    put(row, ColdpTerm.parentID, parentLink);
    return row;
  }

  // A name that is accepted itself often points at its own id here; only another one means anything.
  private static String acceptedId(Record core) {
    String acceptedId = core.value(DwcTerm.acceptedNameUsageID);
    return isBlank(acceptedId) || acceptedId.trim().equals(id(core)) ? null : acceptedId;
  }

  // The ColDP status, or null if what the source says can't be mapped.
  private static String status(Record core) {
    String sourceStatus = core.value(DwcTerm.taxonomicStatus);
    String status = normalizeStatus(sourceStatus);
    if (status == null && acceptedId(core) != null) {
      // The source has a different accepted name for this one, whatever it calls the status.
      return "synonym";
    }
    if ("synonym".equals(status) && acceptedId(core) == null && !saysSynonym(sourceStatus)) {
      // Merely "unaccepted", "invalid" etc. (WoRMS, ITIS) without saying in favour of what: not a
      // synonym of anything, least of all of its parent. Stays in the tree as an unmapped status.
      return null;
    }
    return status;
  }

  private static boolean isTaxon(String status) {
    return status == null || status.equals("accepted") || status.equals("provisionally accepted");
  }

  // DwC taxonomicStatus is free-ish; fold it into the ColDP vocab ColdpParse.parseStatus accepts.
  // Compound values are recognised by the word they contain, everything else by CLB's own
  // dictionary, which knows what the big sources write ("unaccepted" and "superseded combination"
  // in WoRMS, "invalid" and "not accepted" in ITIS). A blank or unknown value returns null.
  static String normalizeStatus(String dwc) {
    if (isBlank(dwc)) {
      return null;
    }
    String s = dwc.trim().toLowerCase(Locale.ROOT).replace('_', ' ');
    if (s.contains("misapplied")) {
      return "misapplied";
    }
    if (saysSynonym(s)) {
      return "synonym";
    }
    if (s.contains("provisional") || s.contains("doubtful") || s.contains("unassessed")
        || s.contains("interim")) {
      return "provisionally accepted";
    }
    var parsed = SafeParser.parse(TaxonomicStatusParser.PARSER, s).orNull();
    return parsed == null ? null : switch (parsed.val) {
      case ACCEPTED -> "accepted";
      case PROVISIONALLY_ACCEPTED -> "provisionally accepted";
      case SYNONYM, AMBIGUOUS_SYNONYM -> "synonym";
      case MISAPPLIED -> "misapplied";
      case BARE_NAME -> null;
    };
  }

  private static boolean saysSynonym(String status) {
    return status.toLowerCase(Locale.ROOT).contains("synonym");
  }

  private Map<ColdpTerm, String> vernacularRow(String taxonId, Record r) {
    Map<ColdpTerm, String> row = new EnumMap<>(ColdpTerm.class);
    put(row, ColdpTerm.taxonID, taxonId);
    put(row, ColdpTerm.name, r.value(DwcTerm.vernacularName));
    put(row, ColdpTerm.language, r.value(DcTerm.language));
    put(row, ColdpTerm.country, r.value(DwcTerm.countryCode));
    put(row, ColdpTerm.sex, r.value(DwcTerm.sex));
    put(row, ColdpTerm.preferred, r.value(GbifTerm.isPreferredName));
    return row;
  }

  private Map<ColdpTerm, String> distributionRow(String taxonId, Record r) {
    Map<ColdpTerm, String> row = new EnumMap<>(ColdpTerm.class);
    put(row, ColdpTerm.taxonID, taxonId);
    put(row, ColdpTerm.area, firstNonBlank(r.value(DwcTerm.locality), r.value(DwcTerm.countryCode)));
    put(row, ColdpTerm.areaID, r.value(DwcTerm.locationID));
    put(row, ColdpTerm.establishmentMeans, r.value(DwcTerm.establishmentMeans));
    put(row, ColdpTerm.threatStatus, r.value(IucnTerm.threatStatus));
    put(row, ColdpTerm.remarks, r.value(DwcTerm.occurrenceStatus));
    return row;
  }

  // The Species Profile folds onto the core NameUsage row (taxon_info fields): isExtinct -> extinct,
  // the is<Environment> booleans -> the comma-separated environment column the importer CSV-splits.
  private void applySpeciesProfile(Map<ColdpTerm, String> row, List<Record> profiles) {
    if (profiles == null || profiles.isEmpty()) {
      return;
    }
    Record p = profiles.get(0);
    if (isTrue(p.value(GbifTerm.isExtinct))) {
      put(row, ColdpTerm.extinct, "true");
    }
    List<String> envs = new ArrayList<>();
    if (isTrue(p.value(GbifTerm.isMarine))) {
      envs.add("marine");
    }
    if (isTrue(p.value(GbifTerm.isFreshwater))) {
      envs.add("freshwater");
    }
    if (isTrue(p.value(GbifTerm.isTerrestrial))) {
      envs.add("terrestrial");
    }
    if (!envs.isEmpty()) {
      put(row, ColdpTerm.environment, String.join(",", envs));
    }
  }

  // Places rows of a flat classification, which say "family: Felidae" instead of linking to their parent.
  // That is the archive's own Felidae if it has one, else one that is added.
  private static final class HigherTaxa {

    private record Taxon(String id, String[] columns) {}

    private final Map<String, List<Taxon>> own = new HashMap<>(); // by rank and name
    private final Map<String, String> added = new HashMap<>(); // whole path -> id
    private IOConsumer<Map<ColdpTerm, String>> writer;

    void register(Record core, String id) {
      int rank = rankColIndex(core.value(DwcTerm.taxonRank));
      String name = core.value(DwcTerm.scientificName);
      if (rank < 0 || id == null || isBlank(name) || !isTaxon(status(core))) {
        return;
      }
      String[] columns = columns(core);
      if (rank == RANK_COLS.size() - 1) { // subgenus, which can be written in many ways
        name = firstNonBlank(columns[rank], name);
      } else {
        name = name.trim().replaceFirst("^[×x] ?(?=\\p{Lu})", "").split("\\s", 2)[0]; // may have an author
      }
      own.computeIfAbsent(key(rank, name), k -> new ArrayList<>(1)).add(new Taxon(id, columns));
    }

    // Null if the row has nothing in the columns above its own rank.
    String parentOf(Record core, String id) throws IOException {
      int rank = rankColIndex(core.value(DwcTerm.taxonRank));
      return parentOf(columns(core), rank < 0 ? RANK_COLS.size() : rank, id);
    }

    private String parentOf(String[] columns, int below, String childId) throws IOException {
      int rank = below - 1;
      while (rank >= 0 && columns[rank] == null) {
        rank--;
      }
      if (rank < 0) {
        return null;
      }
      Taxon known = find(columns, rank, childId);
      if (known != null) {
        return known.id();
      }
      // By the whole path, so that homonymous genera of different families stay apart.
      String path = String.join("|", Arrays.stream(columns, 0, rank + 1).map(c -> c == null ? "" : c).toList());
      String id = added.get(path);
      if (id == null) {
        id = "__dwca_synth_" + (added.size() + 1);
        added.put(path, id);
        Map<ColdpTerm, String> row = new EnumMap<>(ColdpTerm.class);
        row.put(ColdpTerm.ID, id);
        row.put(ColdpTerm.status, "accepted");
        row.put(ColdpTerm.rank, RANK_COLS.get(rank).rank());
        row.put(ColdpTerm.scientificName, columns[rank]);
        put(row, ColdpTerm.parentID, parentOf(columns, rank, id));
        writer.write(row);
      }
      return id;
    }

    // The archive's own taxon with that rank and name whose classification fits best, if any fits: where
    // both have a column, it must say the same.
    private Taxon find(String[] columns, int rank, String childId) {
      Taxon best = null;
      int bestScore = -1;
      for (Taxon t : own.getOrDefault(key(rank, columns[rank]), List.of())) {
        int score = t.id().equals(childId) ? -1 : 0;
        for (int i = 0; i < rank && score >= 0; i++) {
          if (columns[i] != null && t.columns()[i] != null) {
            score = columns[i].equalsIgnoreCase(t.columns()[i]) ? score + 1 : -1;
          }
        }
        if (score > bestScore) {
          best = t;
          bestScore = score;
        }
      }
      return best;
    }

    private static String key(int rank, String name) {
      return rank + name.toLowerCase(Locale.ROOT);
    }

    private static String[] columns(Record core) {
      return RANK_COLS.stream().map(c -> core.value(c.term()))
          .map(v -> isBlank(v) ? null : v.trim()).toArray(String[]::new);
    }
  }

  private static int rankColIndex(String rank) {
    if (isBlank(rank)) {
      return -1;
    }
    String r = rank.trim().toLowerCase(Locale.ROOT);
    for (int i = 0; i < RANK_COLS.size(); i++) {
      if (RANK_COLS.get(i).rank().equals(r)) {
        return i;
      }
    }
    return -1;
  }

  private static void put(Map<ColdpTerm, String> row, ColdpTerm term, String value) {
    if (!isBlank(value)) {
      row.put(term, value.trim());
    }
  }

  private static String firstNonBlank(String a, String b) {
    return !isBlank(a) ? a : (!isBlank(b) ? b : null);
  }

  private static boolean isBlank(String s) {
    return s == null || s.isBlank();
  }

  private static boolean isTrue(String s) {
    return Boolean.TRUE.equals(ColdpParse.boolOrNull(s));
  }
}
