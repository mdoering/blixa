package org.catalogueoflife.editor.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import org.catalogueoflife.editor.merge.dto.Mode;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.PdfService;
import org.catalogueoflife.editor.name.Reference;
import org.catalogueoflife.editor.name.ReferenceMapper;
import org.catalogueoflife.editor.name.Status;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

// Merges that fail halfway, are repeated, or meet several records for one, and everything a merge has
// to carry over.
@TestPropertySource(properties = "coldp.merge.apply-batch=2")
class MergeResumeIT extends AbstractMergeIT {

  @Autowired JdbcTemplate jdbc;
  @Autowired ReferenceMapper references;
  @Autowired PdfService pdfs;

  private int reference(int project, String citation) {
    Reference r = new Reference();
    r.setProjectId(project);
    r.setCitation(citation);
    r.setModifiedBy(userId);
    r.setId(idSeq.allocate(project, "reference"));
    references.insert(r);
    return r.getId();
  }

  private Reference mergedReference() {
    assertThat(references.findAllByProject(target)).hasSize(1);
    return references.findAllByProject(target).get(0);
  }

  private int count(String table, int project) {
    return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE project_id = ?", Integer.class, project);
  }

  // Makes adding this name to the target fail, until the returned action is run.
  private Runnable failOn(String name) {
    jdbc.execute("""
        CREATE FUNCTION merge_boom() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'boom'; END $$""");
    jdbc.execute("CREATE TRIGGER merge_boom BEFORE INSERT ON name_usage FOR EACH ROW WHEN (NEW.project_id = "
        + target + " AND NEW.scientific_name = '" + name + "') EXECUTE FUNCTION merge_boom()");
    return () -> jdbc.execute("DROP FUNCTION merge_boom() CASCADE");
  }

  // Aidae > Aus > Aus bus, with a synonym, records, a reference and a relation. Aus zus fails.
  private void sourceTree() {
    int family = taxon(source, "Aidae", "family", Status.ACCEPTED, null);
    int genus = taxon(source, "Aus", "genus", Status.ACCEPTED, family);
    int bus = taxon(source, "Aus bus", "species", Status.ACCEPTED, genus);
    int zus = taxon(source, "Aus zus", "species", Status.ACCEPTED, genus);
    int synonym = synonym(source, "Aus cus", "species", Status.SYNONYM, bus);
    distribution(source, bus, "Greece");
    distribution(source, zus, "Italy");
    int ref = reference(source, "Smith 1900. On Aus.");
    jdbc.update("UPDATE name_usage SET published_in_reference_id = ?, genus_id = ? WHERE project_id = ? AND id = ?",
        ref, genus, source, bus);
    jdbc.update("INSERT INTO name_relation (project_id, id, usage_id, related_usage_id, type, modified_by) "
        + "VALUES (?, ?, ?, ?, 'HOMOTYPIC', ?)", source, idSeq.allocate(source, "name_relation"), bus, synonym, userId);
  }

  @Test
  void aMergeThatFailedHalfwayIsCompletedByMergingAgain() throws Exception {
    sourceTree();
    taxon(target, "Aidae", "family", Status.ACCEPTED, null); // something matched, else it is a full import
    Runnable repair = failOn("Aus zus");
    try {
      JsonNode failed = applied(plan(), Mode.FILL_GAPS, false);
      assertThat(failed.get("status").asString()).isEqualTo("FAILED");
      assertThat(failed.get("error").asString()).contains("boom");
    } finally {
      repair.run();
    }
    // What was saved is in its place already.
    assertThat(merged("Aus").getParentId()).isEqualTo(merged("Aidae").getId());

    assertThat(apply(plan(), Mode.FILL_GAPS, false)).isEmpty();

    assertThat(usages.findAllByProject(target)).extracting(NameUsage::getScientificName)
        .containsExactlyInAnyOrder("Aidae", "Aus", "Aus bus", "Aus zus", "Aus cus");
    NameUsage bus = merged("Aus bus");
    assertThat(bus.getParentId()).isEqualTo(merged("Aus").getId());
    assertThat(merged("Aus zus").getParentId()).isEqualTo(merged("Aus").getId());
    assertThat(bus.getGenusId()).isEqualTo(merged("Aus").getId());
    assertThat(bus.getPublishedInReferenceId()).isEqualTo(mergedReference().getId());
    assertThat(synonymAccepted.findAcceptedFor(target, merged("Aus cus").getId())).containsExactly(bus.getId());
    assertThat(count("distribution", target)).isEqualTo(2);
    assertThat(jdbc.queryForMap("SELECT usage_id, related_usage_id FROM name_relation WHERE project_id = ?", target))
        .isEqualTo(Map.of("usage_id", bus.getId(), "related_usage_id", merged("Aus cus").getId()));

    // A third time changes nothing more.
    assertThat(apply(plan(), Mode.FILL_GAPS, false)).isEmpty();
    assertThat(count("name_usage", target)).isEqualTo(5);
    assertThat(count("distribution", target)).isEqualTo(2);
    assertThat(count("name_relation", target)).isEqualTo(1);
    assertThat(count("reference", target)).isEqualTo(1);
  }

  @Test
  void aMergeInOneTransactionLeavesNothingBehindWhenItFails() throws Exception {
    sourceTree();
    taxon(target, "Aidae", "family", Status.ACCEPTED, null);
    Runnable repair = failOn("Aus zus");
    try {
      assertThat(applied(plan(), Mode.FILL_GAPS, true).get("status").asString()).isEqualTo("FAILED");
    } finally {
      repair.run();
    }
    assertThat(count("name_usage", target)).isEqualTo(1);
    assertThat(count("reference", target)).isZero();
  }

  // The target has the name twice, so the source's can't be matched and is added. Merging again finds
  // that copy, instead of adding another one each time.
  @Test
  void mergingAgainFindsTheCopyOfAnAmbiguousName() throws Exception {
    taxon(target, "Aus bus", "species", Status.ACCEPTED, null);
    taxon(target, "Aus bus", "species", Status.ACCEPTED, null);
    int src = taxon(source, "Aus bus", "species", Status.ACCEPTED, null);

    apply(plan(), Mode.FILL_GAPS, true);
    assertThat(count("name_usage", target)).isEqualTo(3);
    JsonNode again = plan();
    apply(again, Mode.FILL_GAPS, true);

    assertThat(count("name_usage", target)).isEqualTo(3);
    JsonNode row = mapping(again, "entity=name").get(0);
    assertThat(row.get("category").asString()).isEqualTo("MATCHED");
    assertThat(usages.findByIdInProject(target, row.get("targetId").asInt()).getAlternativeId())
        .containsExactly("src:" + src);
  }

  // Both source names are the same target name. With "overwrite" the second must not replace what the
  // first has just brought.
  @Test
  void ofTwoNamesMatchedToOneTheSecondOnlyFillsGaps() throws Exception {
    int tgt = taxon(target, "Aus bus", "species", Status.ACCEPTED, null);
    distribution(target, tgt, "Spain");
    int first = taxon(source, "Aus bus", "species", Status.ACCEPTED, null);
    int second = taxon(source, "Aus (Bus) bus", "species", Status.ACCEPTED, null);
    distribution(source, first, "Greece");
    distribution(source, second, "Italy");
    jdbc.update("UPDATE name_usage SET remarks = 'first' WHERE project_id = ? AND id = ?", source, first);
    jdbc.update("UPDATE name_usage SET remarks = 'second', etymology = 'after Bus' WHERE project_id = ? AND id = ?",
        source, second);

    assertThat(apply(plan(), Mode.OVERWRITE, true)).containsExactly(
        "Aus (Bus) bus is the same record as another one of the source: it only filled gaps");

    NameUsage merged = merged("Aus bus");
    assertThat(merged.getId()).isEqualTo(tgt);
    assertThat(merged.getRemarks()).isEqualTo("first");
    assertThat(merged.getEtymology()).isEqualTo("after Bus");
    assertThat(merged.getAlternativeId()).containsExactly("src:" + first);
    assertThat(distributions.findByUsage(target, tgt)).extracting(d -> d.area())
        .containsExactlyInAnyOrder("Greece", "Italy");
  }

  private void fillReference(int id) {
    String pdf = pdfs.store(source, id,
        new MockMultipartFile("file", "a.pdf", "application/pdf", "%PDF-1.4 test".getBytes()));
    jdbc.update("UPDATE reference SET title_short = 'Aus', bhl_item_id = 4711, citation_manual = true, pdf = ? "
        + "WHERE project_id = ? AND id = ?", pdf, source, id);
  }

  private void assertFilled(Reference r, int sourceRef) throws Exception {
    assertThat(r.getTitleShort()).isEqualTo("Aus");
    assertThat(r.getBhlItemId()).isEqualTo(4711);
    assertThat(r.isCitationManual()).isTrue();
    // a file of its own, so that deleting the source project's reference doesn't take it away
    assertThat(r.getPdf()).isNotNull()
        .isNotEqualTo(references.findByIdInProject(source, sourceRef).getPdf());
    assertThat(pdfs.resolve(r.getPdf())).hasContent("%PDF-1.4 test");
  }

  @Test
  void newRecordsKeepEveryField() throws Exception {
    int genus = taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int bus = taxon(source, "Aus bus", "species", Status.ACCEPTED, genus);
    jdbc.update("UPDATE name_usage SET genus_id = ?, gender_agreement = true WHERE project_id = ? AND id = ?",
        genus, source, bus);
    int ref = reference(source, "Smith 1900. On Aus.");
    fillReference(ref);

    apply(plan(), Mode.NEW_ONLY, true);

    assertThat(merged("Aus bus").getGenderAgreement()).isTrue();
    assertThat(merged("Aus bus").getGenusId()).isEqualTo(merged("Aus").getId());
    assertFilled(mergedReference(), ref);
  }

  @Test
  void fillingGapsFillsEveryField() throws Exception {
    int genus = taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int bus = taxon(source, "Aus bus", "species", Status.ACCEPTED, genus);
    jdbc.update("UPDATE name_usage SET genus_id = ?, gender_agreement = true WHERE project_id = ? AND id = ?",
        genus, source, bus);
    int ref = reference(source, "Smith 1900. On Aus.");
    fillReference(ref);
    taxon(target, "Aus bus", "species", Status.ACCEPTED, null);
    int tgtRef = reference(target, "Smith 1900. On Aus.");
    jdbc.update("UPDATE reference SET citation_manual = true WHERE project_id = ? AND id = ?", target, tgtRef);

    apply(plan(), Mode.FILL_GAPS, true);

    assertThat(merged("Aus bus").getGenderAgreement()).isTrue();
    assertThat(merged("Aus bus").getGenusId()).isEqualTo(merged("Aus").getId());
    assertThat(mergedReference().getId()).isEqualTo(tgtRef);
    assertFilled(mergedReference(), ref);
  }

  // Its text did not come from its fields, so filling those must not replace it by a generated one.
  @Test
  void fillingTheFieldsOfACitationKeepsItsText() throws Exception {
    int ref = reference(source, "Smith 1900. On Aus.");
    jdbc.update("UPDATE reference SET title = 'On Aus', issued = '1900' WHERE project_id = ? AND id = ?", source, ref);
    reference(target, "SMITH 1900. On Aus");

    apply(plan(), Mode.FILL_GAPS, true);

    assertThat(mergedReference().getTitle()).isEqualTo("On Aus");
    assertThat(mergedReference().getCitation()).isEqualTo("SMITH 1900. On Aus");
    assertThat(mergedReference().isCitationManual()).isTrue();
  }

  @Test
  void addingNamesIsPossibleWhileAMergeRuns() {
    // The ids are reserved in a transaction of their own: no lock on the counter is left behind.
    int before = idSeq.allocate(target, "name_usage");
    assertThat(idSeq.allocateBlock(target, "name_usage", 10)).isEqualTo(before + 10);
    assertThat(idSeq.allocate(target, "name_usage")).isEqualTo(before + 11);
  }

  @Test
  void aPlanCanBeDiscardedButNotAnAppliedMerge() throws Exception {
    taxon(source, "Aus bus", "species", Status.ACCEPTED, null);
    long discarded = plan().get("id").asLong();
    String url = "/api/projects/" + target + "/merge/";

    mvc.perform(delete(url + discarded).with(csrf())).andExpect(status().isNoContent());
    mvc.perform(get(url + discarded)).andExpect(status().isNotFound());
    mvc.perform(get(url + "latest")).andExpect(status().isNoContent());

    JsonNode planned = plan();
    apply(planned, Mode.NEW_ONLY, true);
    mvc.perform(delete(url + planned.get("id").asLong()).with(csrf())).andExpect(status().isConflict());
  }

  @Test
  void correctionsAreCheckedAgainstTheTarget() throws Exception {
    int src = taxon(source, "Aus bus", "species", Status.ACCEPTED, null);
    int tgt = taxon(target, "Xus yus", "species", Status.ACCEPTED, null);
    long run = plan().get("id").asLong();
    String url = "/api/projects/" + target + "/merge/" + run + "/overrides";

    for (String bad : List.of("999", "x")) {
      mvc.perform(put(url).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(
              "[{\"entity\":\"name\",\"sourceId\":\"" + src + "\",\"category\":\"MATCHED\",\"targetId\":\"" + bad + "\"}]"))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(put(url).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(
            "[{\"entity\":\"name\",\"sourceId\":\"" + src + "\",\"category\":\"MATCHED\",\"targetId\":\"" + tgt + "\"}]"))
        .andExpect(status().isOk());
  }
}
