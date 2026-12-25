package org.catalogueoflife.editor.validation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectMapper;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

// What the rules get to know about a name's surroundings, and that names checked together get the same
// issues as names checked one by one.
class RuleContextLoaderIT extends AbstractPostgresIT {

  private static final String ENTITY = "name_usage";

  @Autowired ProjectMapper projects;
  @Autowired NameUsageMapper nameUsages;
  @Autowired ReferenceMapper references;
  @Autowired SynonymAcceptedMapper synonymAccepted;
  @Autowired IdSeqMapper idSeq;
  @Autowired RuleContextLoader loader;
  @Autowired ValidationService validation;
  @Autowired IssueMapper issues;
  @Autowired JdbcTemplate jdbc;

  private static NameUsage newMinimalUsage(int projectId) {
    NameUsage u = new NameUsage();
    u.setProjectId(projectId);
    u.setStatus(Status.ACCEPTED);
    u.setScientificName("Abies alba");
    u.setRank("species");
    return u;
  }

  private RuleContext context(int pid, NameUsage usage) {
    return loader.load(pid, List.of(nameUsages.findByIdInProject(pid, usage.getId()))).getFirst();
  }

  private NameUsage add(int pid, String name, String rank, Status status, Integer parentId) {
    NameUsage u = newMinimalUsage(pid);
    u.setScientificName(name);
    u.setRank(rank);
    u.setStatus(status);
    u.setParentId(parentId);
    u.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(u);
    return u;
  }

  private int project(String title) {
    Project p = new Project();
    p.setTitle(title);
    projects.insert(p);
    return p.getId();
  }

  @Test
  void findsNearestAncestorGenusName() {
    Project p = new Project();
    p.setTitle("GenusAnc");
    projects.insert(p);
    int pid = p.getId();

    NameUsage bus = newMinimalUsage(pid);
    bus.setScientificName("Bus");
    bus.setRank("genus");
    bus.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(bus);

    NameUsage sp = newMinimalUsage(pid);
    sp.setScientificName("Bus cus");
    sp.setParentId(bus.getId());
    sp.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(sp);

    // a species under genus "Bus" -> "Bus"; the genus itself has no ancestor genus -> null
    assertThat(context(pid, sp).ancestorGenusName()).isEqualTo("Bus");
    assertThat(context(pid, bus).ancestorGenusName()).isNull();
  }

  @Test
  void ancestorAndParentContextQueries() {
    Project p = new Project();
    p.setTitle("AncCtx");
    projects.insert(p);
    int pid = p.getId();

    NameUsage genus = newMinimalUsage(pid);
    genus.setScientificName("Bus");
    genus.setRank("genus");
    genus.setPublishedInYear(1800);
    genus.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(genus);

    NameUsage species = newMinimalUsage(pid);
    species.setScientificName("Bus cus");
    species.setRank("species");
    species.setSpecificEpithet("cus");
    species.setPublishedInYear(1810);
    species.setParentId(genus.getId());
    species.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(species);

    NameUsage subsp = newMinimalUsage(pid);
    subsp.setScientificName("Bus cus dus");
    subsp.setRank("subspecies");
    subsp.setSpecificEpithet("cus");
    subsp.setParentId(species.getId());
    subsp.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(subsp);

    assertThat(context(pid, subsp).parentRank()).isEqualTo("species");
    assertThat(context(pid, genus).parentRank()).isNull();
    assertThat(context(pid, species).ancestorGenusYear()).isEqualTo(1800);
    assertThat(context(pid, subsp).ancestorSpeciesEpithet()).isEqualTo("cus");
    assertThat(context(pid, subsp).hasSpeciesAncestor()).isTrue();
    assertThat(context(pid, species).hasSpeciesAncestor()).as("not its own ancestor").isFalse();
    assertThat(context(pid, subsp).ancestorGenusId()).isEqualTo(genus.getId());
  }

  @Test
  void countsNonAcceptedSynonymTargets() {
    Project p = new Project();
    p.setTitle("NonAccTargets");
    projects.insert(p);
    int pid = p.getId();

    NameUsage accepted = newMinimalUsage(pid);
    accepted.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(accepted);

    NameUsage notAccepted = newMinimalUsage(pid);
    notAccepted.setStatus(Status.SYNONYM);
    notAccepted.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(notAccepted);

    NameUsage syn = newMinimalUsage(pid);
    syn.setStatus(Status.SYNONYM);
    syn.setId(idSeq.allocate(pid, ENTITY));
    nameUsages.insert(syn);

    synonymAccepted.link(pid, syn.getId(), accepted.getId(), null);
    synonymAccepted.link(pid, syn.getId(), notAccepted.getId(), null);
    assertThat(context(pid, syn).synonymNonAcceptedTargetCount()).isEqualTo(1);
  }

  @Test
  void aRingOfParentsEndsTheSearch() {
    int pid = project("Ring");
    NameUsage a = add(pid, "Aidae", "family", Status.ACCEPTED, null);
    NameUsage b = add(pid, "Aini", "tribe", Status.ACCEPTED, a.getId());
    NameUsage c = add(pid, "Aus bus", "species", Status.ACCEPTED, b.getId());
    jdbc.update("UPDATE name_usage SET parent_id = ? WHERE project_id = ? AND id = ?", b.getId(), pid,
        a.getId());
    RuleContext ctx = context(pid, c);
    assertThat(ctx.parentRank()).isEqualTo("tribe");
    assertThat(ctx.ancestorGenusName()).isNull();
  }

  @Test
  void eachNameGetsItsOwnContext() {
    int pid = project("Mixed");
    Reference ref = new Reference();
    ref.setProjectId(pid);
    ref.setId(idSeq.allocate(pid, "reference"));
    ref.setCitation("A paper");
    ref.setIssued("1900");
    references.insert(ref);

    NameUsage aus = add(pid, "Aus", "genus", Status.ACCEPTED, null);
    NameUsage bus = add(pid, "Bus", "genus", Status.ACCEPTED, null);
    NameUsage first = add(pid, "Aus cus", "species", Status.ACCEPTED, aus.getId());
    NameUsage second = add(pid, "Aus cus", "species", Status.ACCEPTED, bus.getId());
    NameUsage other = add(pid, "Bus dus", "species", Status.ACCEPTED, bus.getId());
    NameUsage synonym = add(pid, "Aus eus", "genus", Status.SYNONYM, null);
    synonymAccepted.link(pid, synonym.getId(), other.getId(), null);
    jdbc.update("UPDATE name_usage SET authorship = 'Smith' WHERE project_id = ? AND id = ?", pid, other.getId());
    jdbc.update("UPDATE name_usage SET published_in_reference_id = ?, reference_id = ARRAY[?, 98, 99] "
        + "WHERE project_id = ? AND id = ?", ref.getId(), ref.getId(), pid, first.getId());
    jdbc.update("UPDATE name_usage SET genus_id = ? WHERE project_id = ? AND id = ?", aus.getId(), pid,
        second.getId());
    for (int i = 1; i <= 2; i++) {
      jdbc.update("INSERT INTO vernacular (project_id, id, usage_id, name) VALUES (?, ?, ?, 'cat')", pid, i,
          other.getId());
    }

    List<Integer> ids = List.of(first.getId(), second.getId(), other.getId(), synonym.getId());
    List<NameUsage> usages = nameUsages.findByIds(pid, ids).stream()
        .sorted((x, y) -> x.getId() - y.getId()).toList();
    List<RuleContext> all = loader.load(pid, usages);

    RuleContext c1 = all.get(0);
    assertThat(c1.duplicateCount()).isEqualTo(1);
    assertThat(c1.ancestorGenusName()).isEqualTo("Aus");
    assertThat(c1.publishedInReference().getIssued()).isEqualTo("1900");
    assertThat(c1.danglingReferenceCount()).isEqualTo(2);
    assertThat(c1.linkedGenusName()).isNull();
    RuleContext c2 = all.get(1);
    assertThat(c2.duplicateCount()).isEqualTo(1);
    assertThat(c2.ancestorGenusName()).isEqualTo("Bus");
    assertThat(c2.linkedGenusName()).isEqualTo("Aus");
    assertThat(c2.danglingReferenceCount()).isZero();
    RuleContext c3 = all.get(2);
    assertThat(c3.duplicateCount()).isZero();
    assertThat(c3.duplicateChildTypes()).containsExactly("vernacular");
    RuleContext c4 = all.get(3);
    assertThat(c4.synonymAcceptedCount()).isEqualTo(1);
    assertThat(c4.synonymNonAcceptedTargetCount()).isZero();
    assertThat(c4.synonymRankDiffers()).isTrue();

    // together, one by one, and repeated: the same issues
    validation.revalidateUsages(pid, ids);
    List<String> together = found(pid);
    assertThat(together).anyMatch(i -> i.contains("dangling_reference"))
        .anyMatch(i -> i.contains("duplicate_name")).anyMatch(i -> i.contains("synonym_rank_differs"))
        .anyMatch(i -> i.contains("duplicate_child_records"));
    validation.revalidateUsages(pid, ids);
    assertThat(found(pid)).as("nothing touched by a repeated run").isEqualTo(together);
    jdbc.update("DELETE FROM issue WHERE project_id = ?", pid);
    ids.forEach(id -> validation.revalidateUsage(pid, id));
    assertThat(found(pid).stream().map(i -> i.substring(0, i.lastIndexOf('|'))).toList())
        .isEqualTo(together.stream().map(i -> i.substring(0, i.lastIndexOf('|'))).toList());
  }

  private List<String> found(int pid) {
    return jdbc.queryForList("SELECT concat_ws('|', entity_id, rule, severity, status, message, context, "
        + "updated_at) FROM issue WHERE project_id = ? ORDER BY entity_id, rule", String.class, pid);
  }

  @Test
  void theSameNamesValidatedAtTheSameTime() throws Exception {
    int pid = project("Parallel");
    List<Integer> ids = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      ids.add(add(pid, "Aus bus" + i, "species", Status.SYNONYM, null).getId());
    }
    try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        List<Integer> order = i % 2 == 0 ? ids : ids.reversed();
        tasks.add(() -> {
          validation.revalidateUsages(pid, order);
          return null;
        });
      }
      for (Future<Void> f : pool.invokeAll(tasks)) {
        f.get(); // no unique violation, no deadlock
      }
    }
    assertThat(issues.findByUsages(pid, ids)).filteredOn(i -> i.getRule().equals("synonym_without_accepted"))
        .hasSize(40);
  }

  @Test
  void issuesOfNamesThatAreGoneAreCleanedUp() {
    int pid = project("Orphans");
    NameUsage kept = add(pid, "Aus bus", "species", Status.SYNONYM, null);
    NameUsage gone = add(pid, "Aus cus", "species", Status.SYNONYM, null);
    validation.revalidateProject(pid);
    nameUsages.delete(pid, gone.getId()); // without the service, which deletes the issues too
    validation.revalidateProject(pid);
    assertThat(issues.findByUsages(pid, List.of(gone.getId()))).isEmpty();
    assertThat(issues.findByUsages(pid, List.of(kept.getId()))).isNotEmpty();
  }
}
