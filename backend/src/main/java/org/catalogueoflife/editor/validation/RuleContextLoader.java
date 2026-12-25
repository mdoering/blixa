package org.catalogueoflife.editor.validation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.validation.RuleContextMapper.Ancestor;
import org.catalogueoflife.editor.validation.RuleContextMapper.Targets;
import org.gbif.nameparser.api.NomCode;
import org.springframework.stereotype.Component;

// Collects what the rules look at besides the name itself, for many names with a handful of queries.
@Component
public class RuleContextLoader {

  private static final String GENUS = "genus";
  private static final String SPECIES = "species";
  private static final Targets NO_TARGETS = new Targets(null, 0L, 0L, false);

  private final RuleContextMapper mapper;
  private final ReferenceMapper references;

  public RuleContextLoader(RuleContextMapper mapper, ReferenceMapper references) {
    this.mapper = mapper;
    this.references = references;
  }

  /** One context for each of the given names, in the same order. */
  public List<RuleContext> load(int projectId, List<NameUsage> usages) {
    if (usages.isEmpty()) {
      return List.of();
    }
    List<Integer> ids = usages.stream().map(NameUsage::getId).toList();
    NomCode nomCode = mapper.findNomCode(projectId);

    Map<Integer, Ancestor> tree = new HashMap<>();
    List<Integer> parents = distinct(usages.stream().map(NameUsage::getParentId));
    if (!parents.isEmpty()) {
      mapper.findWithAncestors(projectId, parents).forEach(a -> tree.put(a.id(), a));
    }

    Map<Integer, Targets> targets = new HashMap<>();
    mapper.findSynonymTargets(projectId, ids).forEach(t -> targets.put(t.id(), t));

    Map<List<String>, Long> uses = new HashMap<>();
    mapper.findRepeatedNames(projectId, distinct(usages.stream().map(NameUsage::getScientificName)))
        .forEach(r -> uses.put(nameKey(r.scientificName(), r.authorship()), r.uses()));

    Map<Integer, Set<String>> repeatedRecords = new HashMap<>();
    mapper.findRepeatedRecords(projectId, ids)
        .forEach(r -> repeatedRecords.computeIfAbsent(r.id(), i -> new HashSet<>()).add(r.type()));

    Map<Integer, String> genera = new HashMap<>();
    List<Integer> genusIds = distinct(usages.stream().map(NameUsage::getGenusId));
    if (!genusIds.isEmpty()) {
      mapper.findGenera(projectId, genusIds).forEach(g -> genera.put(g.id(), g.name()));
    }

    Map<Integer, Reference> publishedIn = new HashMap<>();
    List<Integer> publishedInIds = distinct(usages.stream().map(NameUsage::getPublishedInReferenceId));
    if (!publishedInIds.isEmpty()) {
      references.findByIds(projectId, publishedInIds).forEach(r -> publishedIn.put(r.getId(), r));
    }
    List<Integer> cited = distinct(usages.stream().map(NameUsage::getReferenceId)
        .filter(Objects::nonNull).flatMap(Collection::stream));
    Set<Integer> existing = cited.isEmpty() ? Set.of()
        : new HashSet<>(references.existingIds(projectId, cited));

    List<RuleContext> contexts = new ArrayList<>(usages.size());
    for (NameUsage u : usages) {
      Ancestor parent = tree.get(u.getParentId());
      Ancestor genus = nearest(tree, u, GENUS);
      Ancestor species = nearest(tree, u, SPECIES);
      Targets accepted = targets.getOrDefault(u.getId(), NO_TARGETS);
      long same = uses.getOrDefault(nameKey(u.getScientificName(), u.getAuthorship()), 1L);
      int dangling = u.getReferenceId() == null ? 0
          : (int) u.getReferenceId().stream().filter(Objects::nonNull).distinct()
              .filter(r -> !existing.contains(r)).count();
      contexts.add(new RuleContext(u, accepted.targets().intValue(),
          publishedIn.get(u.getPublishedInReferenceId()), (int) same - 1,
          genus == null ? null : genus.scientificName(), parent == null ? null : parent.rank(),
          genus == null ? null : genus.publishedInYear(),
          species == null ? null : species.specificEpithet(), accepted.notAccepted().intValue(),
          species != null, dangling, repeatedRecords.getOrDefault(u.getId(), Set.of()),
          accepted.rankDiffers(), genera.get(u.getGenusId()), genus == null ? null : genus.id(),
          nomCode));
    }
    return contexts;
  }

  // The nearest name of a rank above u, which itself doesn't count.
  private static Ancestor nearest(Map<Integer, Ancestor> tree, NameUsage u, String rank) {
    Ancestor a = tree.get(u.getParentId());
    for (int steps = 0; a != null && steps <= tree.size(); steps++) { // ends in a ring, too
      if (rank.equals(a.rank())) {
        return a;
      }
      a = tree.get(a.parentId());
    }
    return null;
  }

  // Two names without an authorship are the same, too.
  private static List<String> nameKey(String scientificName, String authorship) {
    List<String> key = new ArrayList<>(2); // List.of takes no null
    key.add(scientificName);
    key.add(authorship);
    return key;
  }

  private static <T> List<T> distinct(Stream<T> values) {
    return values.filter(Objects::nonNull).distinct().toList();
  }
}
