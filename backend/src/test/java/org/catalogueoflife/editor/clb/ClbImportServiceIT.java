package org.catalogueoflife.editor.clb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import life.catalogue.api.model.Distribution;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.NameUsageRelation;
import life.catalogue.api.model.Synonym;
import life.catalogue.api.model.Synonymy;
import life.catalogue.api.model.Taxon;
import life.catalogue.api.model.UsageInfo;
import life.catalogue.api.model.VernacularName;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.api.vocab.area.GenericArea;
import org.catalogueoflife.editor.child.DistributionMapper;
import org.catalogueoflife.editor.child.NameRelationMapper;
import org.catalogueoflife.editor.child.VernacularMapper;
import org.catalogueoflife.editor.child.dto.DistributionResponse;
import org.catalogueoflife.editor.child.dto.NameRelationResponse;
import org.catalogueoflife.editor.child.dto.VernacularResponse;
import org.catalogueoflife.editor.clb.dto.ClbImportRequest;
import org.catalogueoflife.editor.clb.dto.ClbImportSummary;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.project.Project;
import org.catalogueoflife.editor.project.ProjectService;
import org.catalogueoflife.editor.project.dto.CreateProjectRequest;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUser;
import org.catalogueoflife.editor.user.AppUserMapper;
import org.catalogueoflife.editor.validation.IssueMapper;
import org.gbif.nameparser.api.Rank;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;

// ClbImportService.importFromClb exercised at the service/mapper level (like ColMatchJobIT) -- no
// MockMvc/HTTP needed, ClbImportController is a thin pass-through. The external CLB call
// (ClbImportClient) is entirely mocked; every fixture UsageInfo is built directly from the CLB api
// model's own constructors, exactly like ClbUsageMapperTest.
class ClbImportServiceIT extends AbstractPostgresIT {

  private static final String NAME_USAGE_ENTITY = "name_usage";

  @Autowired ProjectService projectService;
  @Autowired AppUserMapper users;
  @Autowired NameUsageMapper usages;
  @Autowired SynonymAcceptedMapper synonymAccepted;
  @Autowired ReferenceMapper references;
  @Autowired DistributionMapper distributions;
  @Autowired VernacularMapper vernaculars;
  @Autowired NameRelationMapper nameRelationMapper;
  @Autowired IdSeqMapper idSeq;
  @Autowired IssueMapper issueMapper;
  @Autowired ClbImportService service;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired org.catalogueoflife.editor.child.TypeMaterialMapper typeMaterials;

  @MockitoBean ClbImportClient clb;

  private int createUser(String username) {
    AppUser u = new AppUser();
    u.setUsername(username);
    users.insert(u);
    return u.getId();
  }

  private int createProject(int userId, String title) {
    Project p = projectService.create(userId, new CreateProjectRequest(title, null, "zoological"));
    return p.getId();
  }

  private int createFocalUsage(int projectId, int userId) {
    NameUsage u = new NameUsage();
    u.setProjectId(projectId);
    u.setId(idSeq.allocate(projectId, NAME_USAGE_ENTITY));
    u.setStatus(Status.ACCEPTED);
    u.setScientificName("Root");
    u.setRank("family");
    u.setModifiedBy(userId);
    usages.insert(u);
    return u.getId();
  }

  private NameUsage findByName(int projectId, String scientificName) {
    return usages.findAllByProject(projectId).stream()
        .filter(u -> u.getScientificName().equals(scientificName))
        .findFirst().orElseThrow(() -> new AssertionError("not found: " + scientificName));
  }

  private void awaitIssue(int projectId, int usageId, String rule) {
    long end = System.currentTimeMillis() + 10_000;
    while (issueMapper.findByEntity(projectId, "name_usage", usageId).stream()
        .noneMatch(i -> rule.equals(i.getRule()))) {
      assertThat(System.currentTimeMillis()).as("no " + rule + " issue for " + usageId).isLessThan(end);
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  // GEN > SP1 in COL, below a new focal name of a new project.
  private int[] genusWithSpecies(String tag, TaxonomicStatus genus, TaxonomicStatus species) {
    int userId = createUser(tag);
    int pid = createProject(userId, tag);
    when(clb.childrenIds("3LXR", "GEN")).thenReturn(List.of("SP1"));
    when(clb.childrenIds("3LXR", "SP1")).thenReturn(List.of());
    // built anew each time, as the import works on the objects it gets
    when(clb.usageInfo("3LXR", "GEN")).thenAnswer(x -> {
      UsageInfo info = genusInfo("GEN", "Aus");
      ((Taxon) info.getUsage()).setStatus(genus);
      ((Taxon) info.getUsage()).setExtinct(true);
      return info;
    });
    when(clb.usageInfo("3LXR", "SP1")).thenAnswer(x -> speciesInfo("SP1", "Aus bus", species));
    return new int[] {userId, pid, createFocalUsage(pid, userId)};
  }

  private static final ClbImportRequest SUBTREE =
      new ClbImportRequest("3LXR", "GEN", ImportMode.TAXON_SUBTREE, null);

  private int count(String table, int projectId) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE project_id = ?", Integer.class, projectId);
  }

  @Test
  void aFailedImportLeavesNothingBehind() {
    int[] p = genusWithSpecies("clb-atomic", TaxonomicStatus.ACCEPTED, TaxonomicStatus.ACCEPTED);
    jdbc.execute("ALTER TABLE distribution ADD CONSTRAINT clb_boom CHECK (project_id <> " + p[1] + ")");
    try {
      assertThatThrownBy(() -> service.importFromClb(p[0], p[1], p[2], SUBTREE))
          .hasMessageContaining("clb_boom");
    } finally {
      jdbc.execute("ALTER TABLE distribution DROP CONSTRAINT clb_boom");
    }
    assertThat(count("name_usage", p[1])).isEqualTo(1);
    assertThat(count("reference", p[1])).isZero();

    assertThat(service.importFromClb(p[0], p[1], p[2], SUBTREE).nameUsages()).isEqualTo(2);
  }

  @Test
  void repeatingAnImportAddsNothingTwice() {
    int[] p = genusWithSpecies("clb-repeat", TaxonomicStatus.ACCEPTED, TaxonomicStatus.ACCEPTED);
    service.importFromClb(p[0], p[1], p[2], SUBTREE);
    int genus = findByName(p[1], "Aus").getId();
    // meanwhile CLB has a second species
    when(clb.childrenIds("3LXR", "GEN")).thenReturn(List.of("SP1", "SP2"));
    when(clb.childrenIds("3LXR", "SP2")).thenReturn(List.of());
    when(clb.usageInfo("3LXR", "SP2")).thenAnswer(x -> speciesInfo("SP2", "Aus cus", TaxonomicStatus.ACCEPTED));

    ClbImportSummary again = service.importFromClb(p[0], p[1], p[2], SUBTREE);

    assertThat(again.nameUsages()).isEqualTo(1);
    assertThat(again.synonyms()).isEqualTo(1);
    assertThat(again.issues()).extracting(ClbImportSummary.ClbImportIssue::message)
        .containsExactly("2 names are already here from an earlier import and were left as they are");
    assertThat(findByName(p[1], "Aus cus").getParentId()).isEqualTo(genus);
    assertThat(count("name_usage", p[1])).isEqualTo(6); // focal, genus, two species with a synonym each
    assertThat(count("distribution", p[1])).isEqualTo(2);
    assertThat(count("reference", p[1])).isEqualTo(2);
  }

  @Test
  void repeatingAnUpdateOfTheFocalNameAddsNothingTwice() {
    int[] p = genusWithSpecies("clb-repeat-focal", TaxonomicStatus.ACCEPTED, TaxonomicStatus.ACCEPTED);
    ClbImportRequest update = new ClbImportRequest("3LXR", "SP1", ImportMode.UPDATE_FOCAL,
        Set.of("synonyms", "distribution"));
    ClbImportSummary first = service.importFromClb(p[0], p[1], p[2], update);
    assertThat(List.of(first.synonyms(), first.children().get("distribution"), first.references()))
        .containsExactly(1, 1, 1);

    ClbImportSummary again = service.importFromClb(p[0], p[1], p[2], update);

    assertThat(List.of(again.synonyms(), again.children().get("distribution"), again.references()))
        .containsExactly(0, 0, 0);
    assertThat(synonymAccepted.findSynonymsOf(p[1], p[2])).hasSize(1);
    assertThat(distributions.findByUsage(p[1], p[2])).hasSize(1);
    assertThat(count("reference", p[1])).isEqualTo(1);
  }

  @Test
  void aSynonymIsNotImportedAsATaxon() {
    int[] p = genusWithSpecies("clb-synonym", TaxonomicStatus.ACCEPTED, TaxonomicStatus.ACCEPTED);
    when(clb.childrenIds("3LXR", "SYN")).thenReturn(List.of());
    when(clb.usageInfo("3LXR", "SYN")).thenAnswer(x -> {
      Synonym syn = new Synonym(name("SYN-N", "Aus dus", null, Rank.SPECIES));
      syn.setId("SYN");
      syn.setStatus(TaxonomicStatus.SYNONYM);
      return new UsageInfo(syn);
    });
    assertThatThrownBy(() -> service.importFromClb(p[0], p[1], p[2],
        new ClbImportRequest("3LXR", "SYN", ImportMode.TAXON_SUBTREE, null)))
        .hasMessageContaining("Aus dus is a synonym in ChecklistBank");
    assertThat(count("name_usage", p[1])).isEqualTo(1);
  }

  // An accepted name can't sit below an unassessed one here, so it goes to the next accepted one.
  @Test
  void anAcceptedNameBelowAProvisionalOneIsPlacedHigherUp() {
    int[] p = genusWithSpecies("clb-provisional", TaxonomicStatus.PROVISIONALLY_ACCEPTED, TaxonomicStatus.ACCEPTED);

    ClbImportSummary summary = service.importFromClb(p[0], p[1], p[2], SUBTREE);

    NameUsage genus = findByName(p[1], "Aus");
    assertThat(genus.getStatus()).isEqualTo(Status.UNASSESSED);
    assertThat(genus.getExtinct()).isTrue(); // an unassessed taxon keeps its taxon data
    assertThat(findByName(p[1], "Aus bus").getParentId()).isEqualTo(p[2]);
    assertThat(summary.issues()).extracting(ClbImportSummary.ClbImportIssue::message)
        .containsExactly("Aus bus was placed higher up: it is accepted, but its parent is not");
  }

  @Test
  void anImportIsInTheHistory() {
    int[] p = genusWithSpecies("clb-history", TaxonomicStatus.ACCEPTED, TaxonomicStatus.ACCEPTED);
    service.importFromClb(p[0], p[1], p[2], SUBTREE);
    int species = findByName(p[1], "Aus bus").getId();

    assertThat(jdbc.queryForList("SELECT entity_type || ' ' || count(*) FROM change WHERE project_id = ? "
        + "AND operation = 'CREATE' AND entity_type <> 'project' GROUP BY entity_type", String.class, p[1]))
        .containsExactlyInAnyOrder("name_usage 3", "reference 1", "distribution 1", "synonym_link 1");
    assertThat(jdbc.queryForObject("SELECT diff->'after'->>'usageId' FROM change WHERE project_id = ? "
        + "AND entity_type = 'distribution'", Integer.class, p[1])).isEqualTo(species);
  }

  private static Name name(String id, String sciName, String authorship, Rank rank) {
    Name n = new Name();
    n.setId(id);
    n.setScientificName(sciName);
    n.setAuthorship(authorship);
    n.setRank(rank);
    return n;
  }

  private static UsageInfo genusInfo(String id, String sciName) {
    Taxon t = new Taxon(name(id + "-N", sciName, null, Rank.GENUS));
    t.setId(id);
    t.setStatus(TaxonomicStatus.ACCEPTED);
    return new UsageInfo(t);
  }

  // A species usage carrying exactly one synonym + one distribution + the reference the
  // distribution cites -- the fixture shape the design brief's own test description calls for.
  private static UsageInfo speciesInfo(String id, String sciName, TaxonomicStatus status) {
    Taxon t = new Taxon(name(id + "-N", sciName, "L.", Rank.SPECIES));
    t.setId(id);
    t.setStatus(status);
    UsageInfo info = new UsageInfo(t);

    Synonym syn = new Synonym(name(id + "-SYN-N", sciName + " somenymus", null, Rank.SPECIES));
    syn.setId(id + "-SYN");
    info.setSynonyms(new Synonymy());
    info.getSynonyms().getHomotypic().add(syn);

    Distribution d = new Distribution();
    d.setArea(new GenericArea(Gazetteer.ISO, "DE", "Germany"));
    d.setReferenceId(id + "-REF");
    info.setDistributions(List.of(d));

    life.catalogue.api.model.Reference ref = new life.catalogue.api.model.Reference();
    ref.setId(id + "-REF");
    ref.setCitation("citation for " + id);
    info.setReferences(Map.of(id + "-REF", ref));

    return info;
  }

  @Test
  void taxonSubtreeInsertsGenusAndSpeciesUnderFocalWithColProvenance() {
    int userId = createUser("clb-import-a");
    int pid = createProject(userId, "clb-import-a-project");
    int focalId = createFocalUsage(pid, userId);

    // 3LXR is the configured default COL dataset (coldp.col.match-dataset) -- provenance CURIEs
    // for this import must therefore use the "col:" scope, not the raw dataset key.
    String ds = "3LXR";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("SP1", "SP2"));
    when(clb.childrenIds(ds, "SP1")).thenReturn(List.of());
    when(clb.childrenIds(ds, "SP2")).thenReturn(List.of());
    when(clb.usageInfo(ds, "GEN")).thenReturn(genusInfo("GEN", "Testgenus"));
    when(clb.usageInfo(ds, "SP1")).thenReturn(speciesInfo("SP1", "Testgenus unus", TaxonomicStatus.ACCEPTED));
    when(clb.usageInfo(ds, "SP2")).thenReturn(speciesInfo("SP2", "Testgenus duo", TaxonomicStatus.ACCEPTED));

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.TAXON_SUBTREE, null));

    assertThat(summary.nameUsages()).isEqualTo(3);
    assertThat(summary.synonyms()).isEqualTo(2);
    assertThat(summary.references()).isEqualTo(2);
    assertThat(summary.children().get("distribution")).isEqualTo(2);

    NameUsage genus = findByName(pid, "Testgenus");
    assertThat(genus.getParentId()).isEqualTo(focalId);
    assertThat(genus.getAlternativeId()).containsExactly("col:GEN");

    NameUsage sp1 = findByName(pid, "Testgenus unus");
    assertThat(sp1.getParentId()).isEqualTo(genus.getId());
    assertThat(sp1.getAlternativeId()).containsExactly("col:SP1");

    NameUsage sp2 = findByName(pid, "Testgenus duo");
    assertThat(sp2.getParentId()).isEqualTo(genus.getId());

    NameUsage syn1 = findByName(pid, "Testgenus unus somenymus");
    assertThat(synonymAccepted.findAcceptedFor(pid, syn1.getId())).containsExactly(sp1.getId());

    List<DistributionResponse> sp1Dist = distributions.findByUsage(pid, sp1.getId());
    assertThat(sp1Dist).hasSize(1);
    assertThat(sp1Dist.get(0).area()).isEqualTo("Germany");
    assertThat(sp1Dist.get(0).referenceId()).isNotNull();

    // Everything the import touched is validated in the background, the focal name included. None of
    // the names has a published-in reference.
    awaitIssue(pid, sp1.getId(), "missing_published_in");
    awaitIssue(pid, focalId, "missing_published_in");
  }

  @Test
  void childrenOnlyInsertsSpeciesButNotGenusUsingRawDatasetKeyAsScope() {
    int userId = createUser("clb-import-b");
    int pid = createProject(userId, "clb-import-b-project");
    int focalId = createFocalUsage(pid, userId);

    // A non-COL dataset key: provenance must fall back to the raw key itself, not "col:".
    String ds = "9XYZ";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("SP1", "SP2"));
    when(clb.childrenIds(ds, "SP1")).thenReturn(List.of());
    when(clb.childrenIds(ds, "SP2")).thenReturn(List.of());
    when(clb.usageInfo(ds, "SP1")).thenReturn(speciesInfo("SP1", "Otherus unus", TaxonomicStatus.ACCEPTED));
    when(clb.usageInfo(ds, "SP2")).thenReturn(speciesInfo("SP2", "Otherus duo", TaxonomicStatus.ACCEPTED));

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.CHILDREN_ONLY, null));

    assertThat(summary.nameUsages()).isEqualTo(2);
    // the genus source itself is never fetched/inserted in CHILDREN_ONLY mode.
    verify(clb, never()).usageInfo(ds, "GEN");

    assertThat(usages.findAllByProject(pid).stream().anyMatch(u -> u.getScientificName().equals("Testgenus")))
        .isFalse();

    NameUsage sp1 = findByName(pid, "Otherus unus");
    assertThat(sp1.getParentId()).isEqualTo(focalId);
    // mergeScopedId lower-cases the scope prefix (see NameUsageService.mergeScopedId /
    // ColMatchJobService's identical convention) -- the raw dataset key's casing is preserved
    // nowhere else, only the id portion of the CURIE keeps its original CLB casing.
    assertThat(sp1.getAlternativeId()).containsExactly("9xyz:SP1");
    NameUsage sp2 = findByName(pid, "Otherus duo");
    assertThat(sp2.getParentId()).isEqualTo(focalId);
  }

  @Test
  void updateFocalAttachesOnlySelectedEntityTypesToTheFocalUsage() {
    int userId = createUser("clb-import-c");
    int pid = createProject(userId, "clb-import-c-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    UsageInfo src = speciesInfo("SRC", "Focalis testis", TaxonomicStatus.ACCEPTED);
    VernacularName vn = new VernacularName();
    vn.setName("Should Not Appear");
    vn.setLanguage("eng");
    src.setVernacularNames(List.of(vn));
    when(clb.usageInfo(ds, "SRC")).thenReturn(src);

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "SRC", ImportMode.UPDATE_FOCAL, Set.of("synonyms", "distribution")));

    // no new accepted usage is created in mode C.
    assertThat(summary.nameUsages()).isEqualTo(0);
    assertThat(summary.synonyms()).isEqualTo(1);
    assertThat(summary.children().get("distribution")).isEqualTo(1);
    assertThat(summary.children().get("vernacular")).isEqualTo(0);

    List<Integer> focalSynonyms = usages.findAllByProject(pid).stream()
        .filter(u -> u.getStatus() != Status.ACCEPTED)
        .map(NameUsage::getId)
        .toList();
    assertThat(focalSynonyms).hasSize(1);
    assertThat(synonymAccepted.findAcceptedFor(pid, focalSynonyms.get(0))).containsExactly(focalId);

    assertThat(distributions.findByUsage(pid, focalId)).hasSize(1);
    // vernacular was NOT in entityTypes -> not attached, despite being present on the source.
    List<VernacularResponse> vernacularsOnFocal = vernaculars.findByUsage(pid, focalId);
    assertThat(vernacularsOnFocal).isEmpty();
  }

  @Test
  void subtreeLargerThanCapIsRejectedBeforeFetchingAnyUsageInfo() {
    int userId = createUser("clb-import-cap");
    int pid = createProject(userId, "clb-import-cap-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    lenient().when(clb.childrenIds(anyString(), anyString())).thenReturn(List.of());
    List<String> tooMany = IntStream.range(0, 501).mapToObj(i -> "C" + i).toList();
    when(clb.childrenIds(ds, "BIG")).thenReturn(tooMany);

    assertThatThrownBy(() -> service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "BIG", ImportMode.CHILDREN_ONLY, null)))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
            .isEqualTo(HttpStatus.BAD_REQUEST))
        .hasMessageContaining("too large");

    verify(clb, never()).usageInfo(anyString(), anyString());
  }

  @Test
  void diamondReachableChildIsGatheredAndInsertedOnlyOnce() {
    int userId = createUser("clb-import-cycle");
    int pid = createProject(userId, "clb-import-cycle-project");
    int focalId = createFocalUsage(pid, userId);

    // A malformed/cyclic-ish CLB response: GEN -> [SP1, SP2], and BOTH SP1 and SP2 list the SAME
    // child DUP. Without gather()'s `visited` guard (Fix 3), DUP would be enqueued -- and
    // therefore inserted -- twice, only ever caught (if at all) by the unrelated size cap.
    String ds = "3LXR";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("SP1", "SP2"));
    when(clb.childrenIds(ds, "SP1")).thenReturn(List.of("DUP"));
    when(clb.childrenIds(ds, "SP2")).thenReturn(List.of("DUP"));
    when(clb.childrenIds(ds, "DUP")).thenReturn(List.of());
    when(clb.usageInfo(ds, "GEN")).thenReturn(genusInfo("GEN", "Diamondus"));
    when(clb.usageInfo(ds, "SP1")).thenReturn(genusInfo("SP1", "Diamondus sub1"));
    when(clb.usageInfo(ds, "SP2")).thenReturn(genusInfo("SP2", "Diamondus sub2"));
    when(clb.usageInfo(ds, "DUP")).thenReturn(genusInfo("DUP", "Diamondus dup"));

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.TAXON_SUBTREE, null));

    // GEN, SP1, SP2, DUP -- DUP counted (and inserted) only once despite being reachable via both
    // SP1 and SP2, instead of the 5 a double-insert would produce.
    assertThat(summary.nameUsages()).isEqualTo(4);
    verify(clb, times(1)).usageInfo(ds, "DUP");
    assertThat(usages.findAllByProject(pid).stream()
        .filter(u -> u.getScientificName().equals("Diamondus dup")).count()).isEqualTo(1);
  }

  @Test
  void taxonScopedChildIsKeptForAProvisionallyAcceptedUsage() {
    int userId = createUser("clb-import-guard");
    int pid = createProject(userId, "clb-import-guard-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("SP1"));
    when(clb.childrenIds(ds, "SP1")).thenReturn(List.of());
    when(clb.usageInfo(ds, "GEN")).thenReturn(genusInfo("GEN", "Guardus"));
    // PROVISIONALLY_ACCEPTED collapses to our UNASSESSED status, which is a TAXON -- so its
    // taxon-level data (here, a distribution) is kept, exactly like an accepted taxon's.
    when(clb.usageInfo(ds, "SP1"))
        .thenReturn(speciesInfo("SP1", "Guardus unus", TaxonomicStatus.PROVISIONALLY_ACCEPTED));

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.TAXON_SUBTREE, null));

    assertThat(summary.nameUsages()).isEqualTo(2);
    // the provisional species' distribution is kept (it is a taxon) -- no "not accepted" skip.
    assertThat(summary.children().get("distribution")).isEqualTo(1);
    assertThat(summary.issues()).noneSatisfy(i -> assertThat(i.message()).contains("not accepted"));

    NameUsage sp1 = findByName(pid, "Guardus unus");
    assertThat(sp1.getStatus()).isEqualTo(Status.UNASSESSED);
    assertThat(distributions.findByUsage(pid, sp1.getId())).hasSize(1);
    // the synonym itself carries no taxon-scoped kinds (only the taxon owner does).
    assertThat(usages.findAllByProject(pid).stream()
        .anyMatch(u -> u.getScientificName().equals("Guardus unus somenymus"))).isTrue();
  }

  // Fix 1: name-relation inserts are deferred to a final pass after the whole gathered import is in
  // usageIdMap -- without that, S1's relation to S2 (inserted LATER in the same TAXON_SUBTREE walk)
  // would wrongly resolve relatedUsageId to null and be dropped/reported as "not found", even though
  // both endpoints are part of THIS import. A second relation, to a usage genuinely outside the
  // import, must still be reported as an issue -- proving the final pass distinguishes "not yet
  // inserted" (fixed) from "actually not part of this import" (still an issue).
  @Test
  void forwardNameRelationBetweenTwoImportedUsagesResolvesInFinalPass() {
    int userId = createUser("clb-import-relfwd");
    int pid = createProject(userId, "clb-import-relfwd-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("S1", "S2"));
    when(clb.childrenIds(ds, "S1")).thenReturn(List.of());
    when(clb.childrenIds(ds, "S2")).thenReturn(List.of());

    Taxon s1 = new Taxon(name("S1-N", "Relgenus unus", "L.", Rank.SPECIES));
    s1.setId("S1");
    s1.setStatus(TaxonomicStatus.ACCEPTED);
    UsageInfo s1Info = new UsageInfo(s1);
    // A forward reference (S1 -> S2, S2 inserted only AFTER S1 in this same TAXON_SUBTREE walk)...
    NameUsageRelation forward = new NameUsageRelation();
    forward.setType(NomRelType.BASIONYM);
    forward.setUsageId("S1");
    forward.setRelatedUsageId("S2");
    // ...plus a relation to a usage genuinely outside this import.
    NameUsageRelation outside = new NameUsageRelation();
    outside.setType(NomRelType.BASIONYM);
    outside.setUsageId("S1");
    outside.setRelatedUsageId("NOT-IN-IMPORT");
    s1Info.setNameRelations(List.of(forward, outside));

    Taxon s2 = new Taxon(name("S2-N", "Relgenus duo", "L.", Rank.SPECIES));
    s2.setId("S2");
    s2.setStatus(TaxonomicStatus.ACCEPTED);
    UsageInfo s2Info = new UsageInfo(s2);

    when(clb.usageInfo(ds, "GEN")).thenReturn(genusInfo("GEN", "Relgenus"));
    when(clb.usageInfo(ds, "S1")).thenReturn(s1Info);
    when(clb.usageInfo(ds, "S2")).thenReturn(s2Info);

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.TAXON_SUBTREE, null));

    assertThat(summary.nameUsages()).isEqualTo(3);
    // only the forward relation actually landed -- the outside one is an issue, not an insert.
    assertThat(summary.children().get("nameRelation")).isEqualTo(1);
    assertThat(summary.issues()).anySatisfy(i -> assertThat(i.message()).contains("related usage not found"));

    NameUsage s1u = findByName(pid, "Relgenus unus");
    NameUsage s2u = findByName(pid, "Relgenus duo");
    List<NameRelationResponse> rels = nameRelationMapper.findByUsage(pid, s1u.getId());
    assertThat(rels).hasSize(1);
    assertThat(rels.get(0).relatedUsageId()).isEqualTo(s2u.getId());
    assertThat(rels.get(0).type()).isEqualTo("basionym");
  }

  // Fix 2: mode C with a narrow entityTypes selection must insert only the references its OWN
  // attached entities cite -- not every reference present in the source bundle. The vernacular name
  // here is present on the source but NOT selected, so its own (distinct) reference must never be
  // inserted, even though the distribution's reference is.
  @Test
  void updateFocalWithNarrowSelectionInsertsOnlyCitedReferences() {
    int userId = createUser("clb-import-refs");
    int pid = createProject(userId, "clb-import-refs-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    Taxon t = new Taxon(name("SRC2-N", "Selectus refsus", "L.", Rank.SPECIES));
    t.setId("SRC2");
    t.setStatus(TaxonomicStatus.ACCEPTED);
    UsageInfo src = new UsageInfo(t);

    Distribution d = new Distribution();
    d.setArea(new GenericArea(Gazetteer.ISO, "DE", "Germany"));
    d.setReferenceId("SRC2-DIST-REF");
    src.setDistributions(List.of(d));

    VernacularName vn = new VernacularName();
    vn.setName("Should Not Count");
    vn.setLanguage("eng");
    vn.setReferenceId("SRC2-VERN-REF");
    src.setVernacularNames(List.of(vn));

    life.catalogue.api.model.Reference distRef = new life.catalogue.api.model.Reference();
    distRef.setId("SRC2-DIST-REF");
    distRef.setCitation("distribution ref");
    life.catalogue.api.model.Reference vernRef = new life.catalogue.api.model.Reference();
    vernRef.setId("SRC2-VERN-REF");
    vernRef.setCitation("vernacular ref");
    src.setReferences(Map.of("SRC2-DIST-REF", distRef, "SRC2-VERN-REF", vernRef));

    when(clb.usageInfo(ds, "SRC2")).thenReturn(src);

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "SRC2", ImportMode.UPDATE_FOCAL, Set.of("distribution")));

    assertThat(summary.children().get("distribution")).isEqualTo(1);
    assertThat(summary.children().get("vernacular")).isEqualTo(0);
    // exactly one reference inserted -- the distribution's own, not the unselected vernacular's.
    assertThat(summary.references()).isEqualTo(1);

    List<DistributionResponse> focalDist = distributions.findByUsage(pid, focalId);
    assertThat(focalDist).hasSize(1);
    assertThat(focalDist.get(0).referenceId()).isNotNull();
    assertThat(vernaculars.findByUsage(pid, focalId)).isEmpty();
  }

  // Fix 3: a malformed CLB record (usage or synonym with no Name at all) must degrade to a skipped
  // record + issue, not NPE the whole import into a 500. BAD (top-level, null name) is skipped
  // entirely; GOOD imports normally except for its own null-name synonym, which is likewise skipped
  // while GOOD's other, valid synonym still imports.
  @Test
  void gatheredUsageOrSynonymWithNullNameIsSkippedWithIssueRatherThanFailing() {
    int userId = createUser("clb-import-nullname");
    int pid = createProject(userId, "clb-import-nullname-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("BAD", "GOOD"));
    when(clb.childrenIds(ds, "BAD")).thenReturn(List.of());
    when(clb.childrenIds(ds, "GOOD")).thenReturn(List.of());

    Taxon bad = new Taxon();
    bad.setId("BAD");
    bad.setStatus(TaxonomicStatus.ACCEPTED);
    UsageInfo badInfo = new UsageInfo(bad);

    UsageInfo goodInfo = speciesInfo("GOOD", "Goodus testus", TaxonomicStatus.ACCEPTED);
    Synonym badSyn = new Synonym();
    badSyn.setId("GOOD-BADSYN");
    goodInfo.getSynonyms().getHomotypic().add(badSyn);

    when(clb.usageInfo(ds, "BAD")).thenReturn(badInfo);
    when(clb.usageInfo(ds, "GOOD")).thenReturn(goodInfo);

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.CHILDREN_ONLY, null));

    // BAD skipped entirely -- only GOOD counted.
    assertThat(summary.nameUsages()).isEqualTo(1);
    // GOOD's one valid synonym still imports; its null-name synonym is skipped.
    assertThat(summary.synonyms()).isEqualTo(1);
    assertThat(summary.issues().stream().filter(i -> i.message().contains("has no name")).count())
        .isEqualTo(2);

    // exactly 3 rows total: the pre-existing focal usage, GOOD itself, and GOOD's 1 valid synonym --
    // proving neither BAD nor its null-name synonym landed in the project.
    assertThat(usages.findAllByProject(pid)).hasSize(3);
    assertThat(findByName(pid, "Goodus testus").getParentId()).isEqualTo(focalId);
  }

  // Fix 4: gather()'s CHILDREN_ONLY branch must mark the source itself visited too, mirroring
  // TAXON_SUBTREE -- otherwise a malformed CLB response where a child lists the source as its own
  // child would re-import the source, violating "the source itself is never inserted in this mode".
  @Test
  void childrenOnlyGatherMarksSourceVisitedAgainstACyclicChildListing() {
    int userId = createUser("clb-import-cyclesrc");
    int pid = createProject(userId, "clb-import-cyclesrc-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    // GEN's own children list includes "GEN" itself (malformed/cyclic).
    when(clb.childrenIds(ds, "GEN")).thenReturn(List.of("GEN", "SP1"));
    when(clb.childrenIds(ds, "SP1")).thenReturn(List.of());
    when(clb.usageInfo(ds, "SP1")).thenReturn(speciesInfo("SP1", "Cyclus unus", TaxonomicStatus.ACCEPTED));

    ClbImportSummary summary = service.importFromClb(userId, pid, focalId,
        new ClbImportRequest(ds, "GEN", ImportMode.CHILDREN_ONLY, null));

    assertThat(summary.nameUsages()).isEqualTo(1);
    verify(clb, never()).usageInfo(ds, "GEN");
    assertThat(usages.findAllByProject(pid).stream()
        .anyMatch(u -> u.getScientificName().equals("Cyclus unus"))).isTrue();
  }

  @Test
  void copyFromClbAttachesExactlyTheChosenRecordsAndCreatesThePublishedInReference() {
    int userId = createUser("clb-copy");
    int pid = createProject(userId, "clb-copy-project");
    int focalId = createFocalUsage(pid, userId);

    String ds = "3LXR";
    Taxon t = new Taxon(name("CP-N", "Copyus testis", "L.", Rank.SPECIES));
    t.setId("CP");
    t.setStatus(TaxonomicStatus.ACCEPTED);
    t.getName().setPublishedInId("PUB");
    UsageInfo src = new UsageInfo(t);
    Synonym s1 = new Synonym(name("S1-N", "Copyus primus", null, Rank.SPECIES));
    s1.setId("S1");
    Synonym s2 = new Synonym(name("S2-N", "Copyus secundus", "Mill.", Rank.SPECIES));
    s2.setId("S2");
    src.setSynonyms(new Synonymy());
    src.getSynonyms().getHeterotypic().add(s1);
    src.getSynonyms().getHeterotypic().add(s2);
    VernacularName v1 = new VernacularName();
    v1.setId(11);
    v1.setName("Copy Bug");
    v1.setLanguage("eng");
    VernacularName v2 = new VernacularName();
    v2.setId(12);
    v2.setName("Kopierkäfer");
    v2.setLanguage("deu");
    src.setVernacularNames(List.of(v1, v2));
    life.catalogue.api.model.TypeMaterial tm1 = new life.catalogue.api.model.TypeMaterial();
    tm1.setId("T1");
    tm1.setCitation("holotype one");
    life.catalogue.api.model.TypeMaterial tm2 = new life.catalogue.api.model.TypeMaterial();
    tm2.setId("T2");
    tm2.setCitation("paratype two");
    src.getTypeMaterial().put("CP-N", new java.util.ArrayList<>(List.of(
        new life.catalogue.api.model.TypeDesignation("CP-N", null, tm1),
        new life.catalogue.api.model.TypeDesignation("CP-N", null, tm2))));
    life.catalogue.api.model.Reference pub = new life.catalogue.api.model.Reference();
    pub.setId("PUB");
    pub.setCitation("Syst. Nat. 1758");
    src.setReferences(Map.of("PUB", pub));
    when(clb.usageInfo(ds, "CP")).thenReturn(src);

    var result = service.copyFromClb(userId, pid, focalId, new org.catalogueoflife.editor.clb.dto.ClbCopyRequest(
        ds, "CP", List.of("S2"), List.of("12"), List.of("T1"), Boolean.TRUE, null));

    assertThat(result.summary().synonyms()).isEqualTo(1);
    NameUsage copied = findByName(pid, "Copyus secundus");
    assertThat(copied.getAuthorship()).isEqualTo("Mill.");
    assertThat(synonymAccepted.findAcceptedFor(pid, copied.getId())).containsExactly(focalId);
    assertThat(usages.findAllByProject(pid).stream().map(NameUsage::getScientificName))
        .doesNotContain("Copyus primus");

    assertThat(vernaculars.findByUsage(pid, focalId)).extracting(VernacularResponse::name)
        .containsExactly("Kopierkäfer");
    assertThat(typeMaterials.findByUsage(pid, focalId))
        .extracting(org.catalogueoflife.editor.child.dto.TypeMaterialResponse::citation)
        .containsExactly("holotype one");

    assertThat(result.publishedInReferenceId()).isNotNull();
    assertThat(references.findByIdInProject(pid, result.publishedInReferenceId()).getCitation())
        .isEqualTo("Syst. Nat. 1758");
  }

  @Test
  void copyFromClbWithNothingSelectedIsRejected() {
    int userId = createUser("clb-copy-none");
    int pid = createProject(userId, "clb-copy-none-project");
    int focalId = createFocalUsage(pid, userId);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.copyFromClb(userId, pid, focalId,
            new org.catalogueoflife.editor.clb.dto.ClbCopyRequest("3LXR", "CP", List.of(), null, null, null, null)))
        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
        .hasMessageContaining("nothing selected");
  }

  // A CLB taxon whose name has a basionym relation to its own homotypic synonym, and a
  // "spelling correction" relation to a name that is neither a synonym nor in our project.
  private static UsageInfo relInfo() {
    Taxon t = new Taxon(name("RL-N", "Panthera leo", "(Linnaeus, 1758)", Rank.SPECIES));
    t.setId("RL");
    t.setStatus(TaxonomicStatus.ACCEPTED);
    UsageInfo info = new UsageInfo(t);
    Synonym bas = new Synonym(name("BAS-N", "Felis leo", "Linnaeus, 1758", Rank.SPECIES));
    bas.setId("BAS");
    info.setSynonyms(new Synonymy());
    info.getSynonyms().getHomotypic().add(bas);
    life.catalogue.api.model.NameUsageRelation r1 = new life.catalogue.api.model.NameUsageRelation();
    r1.setUsageId("RL");
    r1.setNameId("RL-N");
    r1.setRelatedUsageId("BAS");
    r1.setRelatedNameId("BAS-N");
    r1.setType(life.catalogue.api.vocab.NomRelType.BASIONYM);
    life.catalogue.api.model.NameUsageRelation r2 = new life.catalogue.api.model.NameUsageRelation();
    r2.setUsageId("RL");
    r2.setNameId("RL-N");
    r2.setRelatedUsageId("ELSE");
    r2.setRelatedNameId("ELSE-N");
    r2.setType(life.catalogue.api.vocab.NomRelType.SPELLING_CORRECTION);
    info.setNameRelations(List.of(r1, r2));
    info.getNames().put("BAS-N", name("BAS-N", "Felis leo", "Linnaeus, 1758", Rank.SPECIES));
    info.getNames().put("ELSE-N", name("ELSE-N", "Panthera leoo", null, Rank.SPECIES));
    return info;
  }

  @Test
  void copyNameRelationBringsItsSynonymAlongWhenNotInProject() {
    int userId = createUser("clb-rel-1");
    int pid = createProject(userId, "clb-rel-1-project");
    int focalId = createFocalUsage(pid, userId);
    when(clb.usageInfo("3LXR", "RL")).thenReturn(relInfo());

    var result = service.copyFromClb(userId, pid, focalId, new org.catalogueoflife.editor.clb.dto.ClbCopyRequest(
        "3LXR", "RL", null, null, null, null, List.of("BAS|basionym", "ELSE|spelling correction")));

    NameUsage bas = findByName(pid, "Felis leo");
    assertThat(synonymAccepted.findAcceptedFor(pid, bas.getId())).containsExactly(focalId);
    assertThat(nameRelationMapper.findByUsage(pid, focalId))
        .extracting(r -> r.type() + "->" + r.relatedUsageId())
        .containsExactly("basionym->" + bas.getId());
    // the relation to a name that is neither in the project nor a CLB synonym is reported, not made
    assertThat(result.summary().issues()).extracting(ClbImportSummary.ClbImportIssue::message)
        .containsExactly("related usage not found");
  }

  @Test
  void copyNameRelationLinksAnExistingUsageOfTheProject() {
    int userId = createUser("clb-rel-2");
    int pid = createProject(userId, "clb-rel-2-project");
    int focalId = createFocalUsage(pid, userId);
    NameUsage existing = new NameUsage();
    existing.setProjectId(pid);
    existing.setId(idSeq.allocate(pid, NAME_USAGE_ENTITY));
    existing.setStatus(Status.SYNONYM);
    existing.setScientificName("Felis leo");
    existing.setAuthorship("L.");
    existing.setRank("species");
    existing.setModifiedBy(userId);
    usages.insert(existing);
    when(clb.usageInfo("3LXR", "RL")).thenReturn(relInfo());

    service.copyFromClb(userId, pid, focalId, new org.catalogueoflife.editor.clb.dto.ClbCopyRequest(
        "3LXR", "RL", null, null, null, null, List.of("BAS|basionym")));

    // linked to the existing usage -- no second "Felis leo" created
    assertThat(usages.findByScientificName(pid, "Felis leo")).hasSize(1);
    assertThat(nameRelationMapper.findByUsage(pid, focalId))
        .extracting(r -> r.relatedUsageId())
        .containsExactly(existing.getId());
  }
}
