package org.catalogueoflife.editor.coldp.imprt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import life.catalogue.coldp.ColdpTerm;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata;
import org.catalogueoflife.editor.coldp.io.ColdpMetadata.ColdpMetadataDto;
import org.catalogueoflife.editor.coldp.io.ColdpTsv;
import org.catalogueoflife.editor.coldp.io.ColdpZip;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUser;
import org.catalogueoflife.editor.user.AppUserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// Archives with separate Name, Taxon and Synonym files instead of one NameUsage file, see UsageRows.
@AutoConfigureMockMvc
class ImportSplitFormIT extends AbstractPostgresIT {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final Duration POLL_INTERVAL = Duration.ofMillis(100);

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired ObjectMapper json;
  @Autowired NameUsageMapper usages;
  @Autowired SynonymAcceptedMapper synonymAccepted;
  @Autowired ReferenceMapper references;
  @Autowired org.catalogueoflife.editor.child.NameRelationMapper nameRelations;

  private void ensureUser(String username) {
    AppUser existing = users.requireByUsernameOrNull(username);
    if (existing == null) users.createLocal(username, "pw", username);
  }

  private JsonNode getRun(long runId) throws Exception {
    String body = mvc.perform(get("/api/projects/import/" + runId))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    return json.readTree(body);
  }

  private JsonNode pollUntilTerminal(long runId) throws Exception {
    Instant deadline = Instant.now().plus(TIMEOUT);
    JsonNode last;
    do {
      last = getRun(runId);
      if (!"RUNNING".equals(last.get("status").asString())) {
        return last;
      }
      Thread.sleep(POLL_INTERVAL.toMillis());
    } while (Instant.now().isBefore(deadline));
    throw new AssertionError("run did not finish within " + TIMEOUT + "; last GET = " + last);
  }

  private static Map<ColdpTerm, String> row(Object... kv) {
    Map<ColdpTerm, String> row = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      row.put((ColdpTerm) kv[i], (String) kv[i + 1]);
    }
    return row;
  }

  // Two accepted taxa, and Felis leo as a synonym of both: one Name with two Synonym rows.
  private byte[] buildArchive(Path dir) throws IOException {
    ColdpMetadata.write(dir, new ColdpMetadataDto("Split Form Checklist", null, null, null, null, null));

    Map<ColdpTerm, String> ref1 = row(ColdpTerm.ID, "1", ColdpTerm.citation, "Linnaeus 1758");
    ColdpTsv.writeFile(dir, ColdpTerm.Reference, List.of(ref1));

    Map<ColdpTerm, String> n1 = row(ColdpTerm.ID, "n1", ColdpTerm.scientificName, "Animalia",
        ColdpTerm.rank, "kingdom");
    Map<ColdpTerm, String> n2 = row(ColdpTerm.ID, "n2", ColdpTerm.scientificName, "Panthera leo",
        ColdpTerm.authorship, "(Linnaeus, 1758)", ColdpTerm.rank, "species",
        ColdpTerm.referenceID, "1", ColdpTerm.publishedInYear, "1758");
    Map<ColdpTerm, String> n3 = row(ColdpTerm.ID, "n3", ColdpTerm.scientificName, "Felis leo",
        ColdpTerm.authorship, "Linnaeus, 1758", ColdpTerm.rank, "species");
    ColdpTsv.writeFile(dir, ColdpTerm.Name, List.of(n1, n2, n3));

    Map<ColdpTerm, String> t1 = row(ColdpTerm.ID, "t1", ColdpTerm.nameID, "n1");
    Map<ColdpTerm, String> t2 = row(ColdpTerm.ID, "t2", ColdpTerm.nameID, "n2", ColdpTerm.parentID, "t1");
    ColdpTsv.writeFile(dir, ColdpTerm.Taxon, List.of(t1, t2));

    Map<ColdpTerm, String> s1 = row(ColdpTerm.ID, "s1", ColdpTerm.nameID, "n3", ColdpTerm.taxonID, "t2");
    Map<ColdpTerm, String> s2 = row(ColdpTerm.ID, "s2", ColdpTerm.nameID, "n3", ColdpTerm.taxonID, "t1");
    ColdpTsv.writeFile(dir, ColdpTerm.Synonym, List.of(s1, s2));

    Path zip = dir.resolveSibling(dir.getFileName() + ".zip");
    ColdpZip.zipFolder(dir, zip);
    return Files.readAllBytes(zip);
  }

  @Test
  @WithMockUser(username = "importSplitFormOwner")
  void flattensNamePlusTaxonPlusSynonymIntoCombinedUsagesAndLinks(@TempDir Path tmp) throws Exception {
    ensureUser("importSplitFormOwner");

    Path dir = tmp.resolve("archive");
    Files.createDirectories(dir);
    byte[] zipBytes = buildArchive(dir);
    MockMultipartFile file = new MockMultipartFile("file", "splitform.zip", "application/zip", zipBytes);

    String startBody = mvc.perform(multipart("/api/projects/import").file(file).with(csrf()))
        .andExpect(status().isAccepted())
        .andReturn().getResponse().getContentAsString();
    long runId = json.readTree(startBody).get("id").asLong();

    JsonNode done = pollUntilTerminal(runId);
    assertThat(done.get("status").asString()).isEqualTo("DONE");
    assertThat(done.get("error").isNull()).isTrue();
    int projectId = done.get("projectId").asInt();

    assertThat(done.get("nameUsageCount").asInt()).isEqualTo(3);
    List<NameUsage> all = usages.findAllByProject(projectId);
    assertThat(all).hasSize(3);

    NameUsage animalia = byName(all, "Animalia");
    NameUsage pantheraLeo = byName(all, "Panthera leo");

    // Taxon.parentID -> classification parent_id.
    assertThat(animalia.getStatus()).isEqualTo(Status.ACCEPTED);
    assertThat(animalia.getParentId()).isNull();
    assertThat(pantheraLeo.getStatus()).isEqualTo(Status.ACCEPTED);
    assertThat(pantheraLeo.getParentId()).isEqualTo(animalia.getId());

    // Name.referenceID/publishedInYear (Name.tsv's OWN column names) correctly renamed into the
    // combined nameReferenceID/namePublishedInYear columns and remapped to the new reference id.
    List<Reference> refs = references.findAllByProject(projectId);
    Reference ref1 = refs.stream().filter(r -> "Linnaeus 1758".equals(r.getCitation())).findFirst().orElseThrow();
    assertThat(pantheraLeo.getPublishedInReferenceId()).isEqualTo(ref1.getId());
    assertThat(pantheraLeo.getPublishedInYear()).isEqualTo(1758);

    // one synonym with two accepted names
    NameUsage felisLeo = byName(all, "Felis leo");
    assertThat(felisLeo.getStatus()).isEqualTo(Status.SYNONYM);
    assertThat(felisLeo.getParentId()).isNull();
    assertThat(synonymAccepted.findAcceptedFor(projectId, felisLeo.getId()))
        .containsExactly(pantheraLeo.getId(), animalia.getId());
  }

  // Synonym rows of one name are one synonym only if they say the same of it. A name nothing uses is
  // imported all the same, so that it isn't lost and what refers to it still does.
  @Test
  @WithMockUser(username = "importSplitFormUsesOwner")
  void usesOfANameAreKeptApartOrTogetherByWhatTheySay(@TempDir Path tmp) throws Exception {
    ensureUser("importSplitFormUsesOwner");
    Path dir = Files.createDirectories(tmp.resolve("archive"));
    ColdpMetadata.write(dir, new ColdpMetadataDto("Split Form Uses", null, null, null, null, null));
    ColdpTsv.writeFile(dir, ColdpTerm.Reference, List.of(
        row(ColdpTerm.ID, "r1", ColdpTerm.citation, "First"), row(ColdpTerm.ID, "r2", ColdpTerm.citation, "Second")));
    ColdpTsv.writeFile(dir, ColdpTerm.Name, List.of(
        row(ColdpTerm.ID, "1", ColdpTerm.scientificName, "Aus", ColdpTerm.rank, "genus", ColdpTerm.code, "botanical"),
        row(ColdpTerm.ID, "2", ColdpTerm.scientificName, "Aus bus", ColdpTerm.rank, "species",
            ColdpTerm.code, "zoological", ColdpTerm.basionymID, "5"),
        row(ColdpTerm.ID, "3", ColdpTerm.scientificName, "Aus cus", ColdpTerm.rank, "species",
            ColdpTerm.code, "zoological"),
        row(ColdpTerm.ID, "4", ColdpTerm.scientificName, "Xus bus", ColdpTerm.rank, "species",
            ColdpTerm.remarks, "of the name"),
        row(ColdpTerm.ID, "5", ColdpTerm.scientificName, "Yus bus", ColdpTerm.rank, "species"),
        row(ColdpTerm.ID, "3", ColdpTerm.scientificName, "Aus again", ColdpTerm.rank, "species")));
    ColdpTsv.writeFile(dir, ColdpTerm.Taxon, List.of(
        row(ColdpTerm.ID, "g", ColdpTerm.nameID, "1"),
        row(ColdpTerm.ID, "b", ColdpTerm.nameID, "2", ColdpTerm.parentID, "g"),
        row(ColdpTerm.ID, "c", ColdpTerm.nameID, "3", ColdpTerm.parentID, "g"),
        row(ColdpTerm.ID, "x", ColdpTerm.nameID, "77", ColdpTerm.parentID, "g")));
    ColdpTsv.writeFile(dir, ColdpTerm.Synonym, List.of(
        row(ColdpTerm.nameID, "4", ColdpTerm.taxonID, "b", ColdpTerm.referenceID, "r1"),
        row(ColdpTerm.nameID, "4", ColdpTerm.taxonID, "c", ColdpTerm.referenceID, "r2",
            ColdpTerm.remarks, "in part"),
        row(ColdpTerm.nameID, "4", ColdpTerm.taxonID, "c", ColdpTerm.status, "misapplied",
            ColdpTerm.namePhrase, "auct. non L.")));
    Path zip = tmp.resolve("archive.zip");
    ColdpZip.zipFolder(dir, zip);

    String started = mvc.perform(multipart("/api/projects/import").with(csrf())
            .file(new MockMultipartFile("file", "uses.zip", "application/zip", Files.readAllBytes(zip))))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    JsonNode done = pollUntilTerminal(json.readTree(started).get("id").asLong());
    assertThat(done.get("status").asString()).as("import result: %s", done).isEqualTo("DONE");
    int pid = done.get("projectId").asInt();
    List<NameUsage> all = usages.findAllByProject(pid);
    assertThat(all).extracting(NameUsage::getScientificName)
        .containsExactlyInAnyOrder("Aus", "Aus bus", "Aus cus", "Xus bus", "Xus bus", "Yus bus");

    int bus = byName(all, "Aus bus").getId();
    int cus = byName(all, "Aus cus").getId();
    NameUsage synonym = all.stream().filter(u -> u.getStatus() == Status.SYNONYM).findFirst().orElseThrow();
    assertThat(synonymAccepted.findAcceptedFor(pid, synonym.getId())).containsExactly(bus, cus);
    assertThat(synonym.getReferenceId()).hasSize(2);
    assertThat(synonym.getRemarks()).isEqualTo("of the name; in part");
    NameUsage misapplied = all.stream().filter(u -> u.getStatus() == Status.MISAPPLIED).findFirst().orElseThrow();
    assertThat(misapplied.getNamePhrase()).isEqualTo("auct. non L.");
    assertThat(synonymAccepted.findAcceptedFor(pid, misapplied.getId())).containsExactly(cus);

    NameUsage unused = byName(all, "Yus bus");
    assertThat(unused.getStatus()).isEqualTo(Status.UNASSESSED);
    assertThat(nameRelations.findByUsage(pid, bus)).singleElement()
        .satisfies(rel -> assertThat(rel.relatedUsageId()).isEqualTo(unused.getId()));

    assertThat(done.get("issues")).extracting(i -> i.get("message").asString()).containsExactlyInAnyOrder(
        "nameID 77 not found in Name.tsv",
        "duplicate ID in Name.tsv — only the first row was imported",
        "1 name is used by no taxon or synonym — imported as Unassessed",
        "the names follow several nomenclatural codes (botanical: 1, zoological: 2)"
            + " — the project was set to zoological");
    mvc.perform(get("/api/projects/" + pid)).andExpect(status().isOk())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.nomCode")
            .value("zoological"));
  }

  private static NameUsage byName(List<NameUsage> all, String scientificName) {
    return all.stream().filter(u -> scientificName.equals(u.getScientificName())).findFirst()
        .orElseThrow(() -> new AssertionError("no usage found for scientificName=" + scientificName));
  }

  // Review-fix coverage: in a split-form archive, Name.basionymID is a Name-id (n1 below), but
  // ctx.usageIds is keyed by Taxon/Synonym ids (t1) -- so a plain ctx.usageIds lookup for it always
  // misses even though the archive is perfectly valid. n1's own Taxon row is t1, so the fix's
  // nameIdToUsage fallback (built from the Name-id -> Taxon/Synonym-id side index readSplitFormRows
  // records) must bridge n2's basionymID="n1" to t1's resulting usage id, WITHOUT emitting a
  // false-positive "basionym not found" issue.
  private byte[] buildBasionymArchive(Path dir) throws IOException {
    ColdpMetadata.write(dir, new ColdpMetadataDto("Split Form Basionym Checklist", null, null, null, null, null));

    Map<ColdpTerm, String> n1 = row(ColdpTerm.ID, "n1", ColdpTerm.scientificName, "Panthera leo",
        ColdpTerm.authorship, "(Linnaeus, 1758)", ColdpTerm.rank, "species");
    Map<ColdpTerm, String> n2 = row(ColdpTerm.ID, "n2", ColdpTerm.scientificName, "Felis leo",
        ColdpTerm.authorship, "Linnaeus, 1758", ColdpTerm.rank, "species",
        ColdpTerm.basionymID, "n1");
    ColdpTsv.writeFile(dir, ColdpTerm.Name, List.of(n1, n2));

    Map<ColdpTerm, String> t1 = row(ColdpTerm.ID, "t1", ColdpTerm.nameID, "n1");
    Map<ColdpTerm, String> t2 = row(ColdpTerm.ID, "t2", ColdpTerm.nameID, "n2", ColdpTerm.parentID, "t1");
    ColdpTsv.writeFile(dir, ColdpTerm.Taxon, List.of(t1, t2));

    Path zip = dir.resolveSibling(dir.getFileName() + ".zip");
    ColdpZip.zipFolder(dir, zip);
    return Files.readAllBytes(zip);
  }

  @Test
  @WithMockUser(username = "importSplitFormBasionymOwner")
  void resolvesSplitFormBasionymFromNameIdToItsOwnUsage(@TempDir Path tmp) throws Exception {
    ensureUser("importSplitFormBasionymOwner");

    Path dir = tmp.resolve("archive");
    Files.createDirectories(dir);
    byte[] zipBytes = buildBasionymArchive(dir);
    MockMultipartFile file = new MockMultipartFile("file", "splitformbasionym.zip", "application/zip", zipBytes);

    String startBody = mvc.perform(multipart("/api/projects/import").file(file).with(csrf()))
        .andExpect(status().isAccepted())
        .andReturn().getResponse().getContentAsString();
    long runId = json.readTree(startBody).get("id").asLong();

    JsonNode done = pollUntilTerminal(runId);
    assertThat(done.get("status").asString()).isEqualTo("DONE");
    assertThat(done.get("error").isNull()).isTrue();
    int projectId = done.get("projectId").asInt();

    assertThat(done.get("nameUsageCount").asInt()).isEqualTo(2);
    List<NameUsage> all = usages.findAllByProject(projectId);
    NameUsage pantheraLeo = byName(all, "Panthera leo");
    NameUsage felisLeo = byName(all, "Felis leo");

    // The whole point of the fix: basionym resolves to Panthera leo's usage id, even though
    // Felis leo's Name.basionymID="n1" is a Name-id, not a Taxon-id.
    assertThat(nameRelations.findByUsage(felisLeo.getProjectId(), felisLeo.getId()))
        .anySatisfy(r -> {
          assertThat(r.type()).isEqualToIgnoringCase("basionym");
          assertThat(r.relatedUsageId()).isEqualTo(pantheraLeo.getId());
        });

    // ...and no false-positive "basionym not found" issue was raised for it.
    JsonNode issues = done.get("issues");
    assertThat(issues).isNotNull();
    for (JsonNode issue : issues) {
      assertThat(issue.get("message").asString())
          .as("no basionym-not-found issue expected, got: " + issue)
          .doesNotContain("basionym");
    }
  }

  // Name, Taxon and Synonym ids are three id spaces. Databases export all of them as plain counters,
  // so they overlap without meaning the same: here taxon 1 is name 2, taxon 2 is name 1, and there is
  // both a taxon 1 and a synonym 1. nameID, relatedNameID and basionymID must resolve as Name ids and
  // taxonID and parentID as Taxon ids. The second synonym has no ID at all, which ColDP allows.
  @Test
  @WithMockUser(username = "importSplitFormOverlapOwner")
  void keepsOverlappingNameAndTaxonIdsApart(@TempDir Path tmp) throws Exception {
    ensureUser("importSplitFormOverlapOwner");
    Path dir = Files.createDirectories(tmp.resolve("archive"));
    ColdpMetadata.write(dir, new ColdpMetadataDto("Split Form Overlap", null, null, null, null, null));
    ColdpTsv.writeFile(dir, ColdpTerm.Name, List.of(
        row(ColdpTerm.ID, "1", ColdpTerm.scientificName, "Aus bus", ColdpTerm.rank, "species",
            ColdpTerm.basionymID, "4"),
        row(ColdpTerm.ID, "2", ColdpTerm.scientificName, "Aus", ColdpTerm.rank, "genus"),
        row(ColdpTerm.ID, "3", ColdpTerm.scientificName, "Xus cus", ColdpTerm.rank, "species"),
        row(ColdpTerm.ID, "4", ColdpTerm.scientificName, "Xus bus", ColdpTerm.rank, "species"),
        row(ColdpTerm.ID, "5", ColdpTerm.scientificName, "Aus dus", ColdpTerm.rank, "species")));
    ColdpTsv.writeFile(dir, ColdpTerm.Taxon, List.of(
        row(ColdpTerm.ID, "1", ColdpTerm.nameID, "2"),
        row(ColdpTerm.ID, "2", ColdpTerm.nameID, "1", ColdpTerm.parentID, "1"),
        row(ColdpTerm.ID, "4", ColdpTerm.nameID, "5", ColdpTerm.parentID, "1",
            ColdpTerm.provisional, "1")));
    ColdpTsv.writeFile(dir, ColdpTerm.Synonym, List.of(
        row(ColdpTerm.ID, "1", ColdpTerm.nameID, "3", ColdpTerm.taxonID, "2"),
        row(ColdpTerm.nameID, "4", ColdpTerm.taxonID, "2")));
    ColdpTsv.writeFile(dir, ColdpTerm.TypeMaterial, List.of(
        row(ColdpTerm.ID, "tm1", ColdpTerm.nameID, "1", ColdpTerm.citation, "type of Aus bus"),
        row(ColdpTerm.ID, "tm2", ColdpTerm.nameID, "4", ColdpTerm.citation, "type of Xus bus"),
        row(ColdpTerm.ID, "tm3", ColdpTerm.nameID, "99", ColdpTerm.citation, "type of nothing")));
    ColdpTsv.writeFile(dir, ColdpTerm.NameRelation, List.of(
        row(ColdpTerm.nameID, "3", ColdpTerm.relatedNameID, "1", ColdpTerm.type, "later homonym")));
    ColdpTsv.writeFile(dir, ColdpTerm.Distribution, List.of(
        row(ColdpTerm.taxonID, "1", ColdpTerm.area, "range of Aus")));
    Path zip = tmp.resolve("archive.zip");
    ColdpZip.zipFolder(dir, zip);

    String started = mvc.perform(multipart("/api/projects/import").with(csrf())
            .file(new MockMultipartFile("file", "overlap.zip", "application/zip", Files.readAllBytes(zip))))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    JsonNode done = pollUntilTerminal(json.readTree(started).get("id").asLong());
    assertThat(done.get("status").asString()).as("import result: %s", done).isEqualTo("DONE");
    int pid = done.get("projectId").asInt();
    List<NameUsage> all = usages.findAllByProject(pid);
    NameUsage aus = byName(all, "Aus");
    NameUsage ausBus = byName(all, "Aus bus");
    NameUsage xusCus = byName(all, "Xus cus");
    NameUsage xusBus = byName(all, "Xus bus");

    assertThat(ausBus.getParentId()).isEqualTo(aus.getId());
    assertThat(byName(all, "Aus dus").getParentId()).isEqualTo(aus.getId());
    assertThat(byName(all, "Aus dus").getStatus()).isEqualTo(Status.UNASSESSED);
    assertThat(synonymAccepted.findSynonymsOf(pid, ausBus.getId()))
        .containsExactlyInAnyOrder(xusCus.getId(), xusBus.getId());

    assertThat(childValues(pid, ausBus, "type-material", "citation")).containsExactly("type of Aus bus");
    assertThat(childValues(pid, xusBus, "type-material", "citation")).containsExactly("type of Xus bus");
    assertThat(childValues(pid, aus, "distributions", "area")).containsExactly("range of Aus");
    assertThat(nameRelations.findByUsage(pid, ausBus.getId())).singleElement().satisfies(r -> {
      assertThat(r.type()).isEqualToIgnoringCase("basionym");
      assertThat(r.relatedUsageId()).isEqualTo(xusBus.getId());
    });
    assertThat(nameRelations.findByUsage(pid, xusCus.getId())).singleElement().satisfies(r -> {
      assertThat(r.type()).isEqualToIgnoringCase("later homonym");
      assertThat(r.relatedUsageId()).isEqualTo(ausBus.getId());
    });

    assertThat(done.get("issues")).extracting(i -> i.get("message").asString())
        .containsExactly("name 99 not found");
  }

  private List<String> childValues(int pid, NameUsage u, String path, String field) throws Exception {
    JsonNode items = json.readTree(mvc.perform(get("/api/projects/" + pid + "/usages/" + u.getId() + "/" + path))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    List<String> values = new java.util.ArrayList<>();
    items.forEach(n -> values.add(n.get(field).asString()));
    return values;
  }
}
