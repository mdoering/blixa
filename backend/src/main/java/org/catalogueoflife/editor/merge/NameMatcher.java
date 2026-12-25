package org.catalogueoflife.editor.merge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import life.catalogue.api.model.Name;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.matching.Equality;
import life.catalogue.matching.authorship.AuthorComparator;
import org.catalogueoflife.editor.merge.dto.Candidate;
import org.catalogueoflife.editor.merge.dto.Category;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.nomenclature.ClbNames;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Status;
import org.gbif.nameparser.api.Authorship;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

// Matches every SOURCE-project name-usage against the TARGET project and assigns each one a
// Category (see dto/Category.java), producing the `names` half of a merge run's MergePlan
// (MergeService.computePlan, a later task, calls NameMatcher.match once per merge). Two-stage
// matching, cheapest/most-precise first:
//
//   1. Exact structural match: canonicalKey(u) is an author-stripped, rank-qualified key
//      reconstructed from the atomized name-part fields NameParserService.parseInto populates
//      (falling back to the raw scientificName for names that failed to parse). Target usages are
//      grouped by canonicalKey once per match() call; a source usage's candidates are whatever
//      target usages share its key. Author compatibility (authorCompatible: CLB's AuthorComparator
//      per authorship part, stricter on years) then decides the category among those candidates --
//      see match()'s javadoc for the exact partition.
//   2. Fuzzy fallback: only when NO target usage shares the source's canonicalKey at all -- the most
//      similar name of the same rank (see TrigramIndex), gated by coldp.merge.name-similarity
//      (default 0.7).
//
// Deliberately conservative: a canonical-key match with an incompatible/ambiguous author is never
// silently treated as MATCHED (see POSSIBLE_HOMONYM/POSSIBLE below) -- false merges are far more
// costly to a curator than a few extra records surfaced for manual review.
@Service
public class NameMatcher {

  private static final AuthorComparator AUTHORS = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
  private static final Pattern YEAR = Pattern.compile("(\\d{4})");

  private final NameUsageMapper usages;
  private final double threshold;

  // A fuzzy match is only a hint for the review, never merged by itself, so the threshold is generous.
  // A typo in a binomial scores 0.65-0.80, another species of the same genus at most 0.50.
  public NameMatcher(NameUsageMapper usages,
      @Value("${coldp.merge.name-similarity:0.7}") double threshold) {
    this.usages = usages;
    this.threshold = threshold;
  }

  /**
   * Matches every usage of {@code sourceProjectId} against {@code targetProjectId}, one {@link
   * Candidate} per source usage (so the returned list's size always equals the source project's
   * usage count). Category assignment, per source usage:
   *
   * <ul>
   *   <li>{@link Category#MATCHED} -- exactly one target usage shares the source's {@link
   *       #canonicalKey} AND is {@link #compatible} with it. {@code targetId} is that
   *       usage's id, {@code score} is {@code 1.0}.
   *       Among several compatible ones this is the copy that an earlier merge made of this very
   *       usage, if there is one (see {@link #copyOf}).
   *   <li>{@link Category#POSSIBLE} -- two or more same-key target usages are compatible
   *       (ambiguous -- ANY could be right). {@code targetId} is the first (lowest-id) of them, a
   *       suggestion only; {@code score} is {@code null}.
   *   <li>{@link Category#POSSIBLE_HOMONYM} -- one or more same-key target usages exist but NONE
   *       is compatible (e.g. a genuine homonym, an author string that just doesn't match, or a
   *       misapplied name on one side only). {@code targetId} is the first same-key candidate, a suggestion only; {@code
   *       score} is {@code null}.
   *   <li>{@link Category#POSSIBLE_FUZZY} -- no target usage shares the source's canonicalKey at
   *       all, but the scientificName of a target clears the configured similarity threshold. {@code targetId}/{@code score} come
   *       from that candidate.
   *   <li>{@link Category#NEW} -- neither an exact-key nor a fuzzy candidate exists. {@code
   *       targetId} and {@code score} are both {@code null}.
   * </ul>
   */
  public List<Candidate> match(int sourceProjectId, int targetProjectId) {
    List<NameUsage> targets = usages.findNames(targetProjectId);
    Map<String, List<NameUsage>> byKey =
        targets.stream().collect(Collectors.groupingBy(NameMatcher::canonicalKey));
    TrigramIndex similar = new TrigramIndex();
    for (NameUsage t : targets) {
      similar.add(t.getId(), t.getScientificName(), t.getRank());
    }

    List<Candidate> result = new ArrayList<>();
    for (NameUsage src : usages.findNames(sourceProjectId)) {
      result.add(matchOne(src, byKey, similar));
    }
    return result;
  }

  private Candidate matchOne(NameUsage src, Map<String, List<NameUsage>> byKey, TrigramIndex similar) {
    String sourceId = String.valueOf(src.getId());
    List<NameUsage> candidates = byKey.getOrDefault(canonicalKey(src), List.of());
    if (!candidates.isEmpty()) {
      // Grouping preserves target insertion order (findNames is ORDER BY id), so "first"
      // below is deterministically the lowest-id same-key target.
      List<NameUsage> compatible = candidates.stream()
          .filter(c -> compatible(src, c))
          .collect(Collectors.toList());
      if (compatible.size() > 1) {
        NameUsage copy = compatible.stream().filter(c -> copyOf(src.getId(), c.getAlternativeId())).findFirst()
            .orElse(null);
        if (copy != null) {
          return new Candidate(sourceId, Category.MATCHED, String.valueOf(copy.getId()), 1.0);
        }
      }
      if (compatible.size() == 1) {
        return new Candidate(sourceId, Category.MATCHED, String.valueOf(compatible.get(0).getId()), 1.0);
      } else if (compatible.size() >= 2) {
        return new Candidate(sourceId, Category.POSSIBLE, String.valueOf(compatible.get(0).getId()), null);
      }
      return new Candidate(sourceId, Category.POSSIBLE_HOMONYM, String.valueOf(candidates.get(0).getId()), null);
    }
    TrigramIndex.Hit fuzzy = similar.best(src.getScientificName(), src.getRank(), threshold);
    if (fuzzy != null) {
      return new Candidate(sourceId, Category.POSSIBLE_FUZZY, String.valueOf(fuzzy.id()), fuzzy.score());
    }
    return new Candidate(sourceId, Category.NEW, null, null);
  }

  // Whether a merge has stamped this record as matched to, or added from, the source record. Merging
  // the same project again thus finds what it added before, even next to other names like it.
  static boolean copyOf(int sourceId, List<String> alternativeId) {
    return alternativeId != null && alternativeId.contains(MergeApplyService.PROVENANCE_SCOPE + ":" + sourceId);
  }

  // A misapplied name is the use of a name for another taxon, so it only ever matches another
  // misapplied name. Any other status difference still matches: the same name can be accepted in one
  // project and a synonym in the other (see MergeApplyService for what happens then).
  static boolean compatible(NameUsage src, NameUsage target) {
    return (src.getStatus() == Status.MISAPPLIED) == (target.getStatus() == Status.MISAPPLIED)
        && authorCompatible(src, target);
  }

  // author-stripped structural key: reconstruct from atomized fields (parseInto populated them),
  // fall back to the raw scientificName for unparsed names; rank-qualified so a genus != a species
  // of the same spelling, and notho-qualified so a nothotaxon (hybrid marker, e.g. "Genus xspecies")
  // never collapses onto the same key as the plain (non-hybrid) name of otherwise identical spelling
  // -- they are different names, not merge candidates. A subgenus given within a species name is left
  // out: Aedes (Stegomyia) aegypti and Aedes aegypti are the same name.
  public static String canonicalKey(NameUsage u) {
    String core;
    if (notBlank(u.getUninomial())) core = u.getUninomial();
    else if (notBlank(u.getGenus())) core = String.join(" ",
        s(u.getGenus()), notBlank(u.getSpecificEpithet()) ? "" : s(u.getInfragenericEpithet()), s(u.getSpecificEpithet()),
        s(u.getInfraspecificEpithet()), s(u.getCultivarEpithet()));
    else core = s(u.getScientificName());
    return norm(core) + "|" + norm(u.getRank()) + "|" + (u.getNotho() == null ? "" : u.getNotho().name());
  }

  private static boolean notBlank(String x) { return x != null && !x.isBlank(); }
  private static String s(String x){ return x==null? "" : x.trim(); }
  private static String norm(String x){ return x==null? "" : x.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+"," "); }

  /**
   * Blank raw authorship on either side is compatible. Names without any atomized authorship fall
   * back to comparing the normalized raw strings. Parsed names are compared part by part with CLB's
   * {@link AuthorComparator}, so "L." and "Linnaeus" are the same author:
   *
   * <ul>
   *   <li>the combination authorship when both sides have one, and the basionym authorship when both
   *       sides have one, must each be EQUAL -- "(Smith) Jones" is not "(Brown) Jones";
   *   <li>a part only one side has is not compared: "Mill." and "(L.) Mill." stay compatible, as
   *       incomplete data;
   *   <li>if the sides share no part, e.g. "Smith, 1900" and "(Smith, 1900)", the one part each has
   *       is compared with the other's.
   * </ul>
   *
   * Merging is stricter than CLB: only EQUAL counts, not "not DIFFERENT", and a compared part whose
   * years are both given but differ is incompatible, even within the comparator's year tolerance. A
   * false match merges silently, while a false homonym flag is reviewed by an editor.
   */
  static boolean authorCompatible(NameUsage a, NameUsage b) {
    if (isBlank(a.getAuthorship()) || isBlank(b.getAuthorship())) {
      return true;
    }
    if (!atomized(a) || !atomized(b)) {
      return normAuthor(a.getAuthorship()).equals(normAuthor(b.getAuthorship()));
    }
    Name na = ClbNames.toName(a, null);
    Name nb = ClbNames.toName(b, null);
    Authorship ca = na.getCombinationAuthorship(), cb = nb.getCombinationAuthorship();
    Authorship ba = na.getBasionymAuthorship(), bb = nb.getBasionymAuthorship();
    boolean bothCombination = present(ca) && present(cb);
    boolean bothBasionym = present(ba) && present(bb);
    if (!bothCombination && !bothBasionym) {
      return samePart(present(ca) ? ca : ba, present(cb) ? cb : bb);
    }
    return (!bothCombination || samePart(ca, cb)) && (!bothBasionym || samePart(ba, bb));
  }

  private static boolean samePart(Authorship x, Authorship y) {
    Integer yx = year(x), yy = year(y);
    if (yx != null && yy != null && !yx.equals(yy)) {
      return false;
    }
    return AUTHORS.compare(x, y) == Equality.EQUAL;
  }

  private static boolean present(Authorship a) {
    return a != null && a.exists();
  }

  private static Integer year(Authorship a) {
    Matcher m = a.getYear() == null ? null : YEAR.matcher(a.getYear());
    return m != null && m.find() ? Integer.valueOf(m.group(1)) : null;
  }

  private static boolean atomized(NameUsage u) {
    return !isBlank(u.getCombinationAuthorship()) || !isBlank(u.getBasionymAuthorship());
  }
  private static boolean isBlank(String x) { return x == null || x.isBlank(); }
  private static String normAuthor(String a){ return a==null? "" : a.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]",""); }
}
