package org.catalogueoflife.editor.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.catalogueoflife.editor.merge.dto.Mode;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;

// Merges where a matched name has a different status in the two projects. The target's status wins,
// so whatever the source attaches to that name (children, synonyms) has to go to the taxon it stands
// for in the target, and no name may end up accepted and a synonym at once.
class MergeStatusIT extends AbstractMergeIT {

  // The two projects disagree on which genus is accepted: Cus is a synonym of Aus in the target. New
  // names of the source's Cus go where the target keeps its species, in every mode.
  @ParameterizedTest
  @EnumSource(Mode.class)
  void childrenOfATargetSynonymGoToItsAcceptedName(Mode mode) throws Exception {
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, null);
    int cusSynonym = synonym(target, "Cus", "genus", Status.SYNONYM, aus);
    int cus = taxon(source, "Cus", "genus", Status.ACCEPTED, null);
    distribution(source, cus, "Africa");
    int dus = taxon(source, "Cus dus", "species", Status.ACCEPTED, cus);
    synonym(source, "Eus", "genus", Status.SYNONYM, cus);
    synonym(source, "Eus dus", "species", Status.SYNONYM, dus);

    List<String> issues = apply(plan(), mode, mode != Mode.OVERWRITE);

    NameUsage newSpecies = merged("Cus dus");
    assertThat(newSpecies.getStatus()).isEqualTo(Status.ACCEPTED);
    assertThat(newSpecies.getParentId()).isEqualTo(aus);
    assertThat(synonymAccepted.findAcceptedFor(target, merged("Eus").getId())).containsExactly(aus);
    assertThat(synonymAccepted.findAcceptedFor(target, merged("Eus dus").getId()))
        .containsExactly(newSpecies.getId());
    NameUsage genus = usages.findByIdInProject(target, cusSynonym);
    assertThat(genus.getStatus()).isEqualTo(Status.SYNONYM);
    assertThat(genus.getParentId()).isNull();
    assertThat(synonymAccepted.findAcceptedFor(target, cusSynonym)).containsExactly(aus);
    assertThat(distributions.findByUsage(target, cusSynonym)).isEmpty();

    assertThat(issues).contains("Cus dus placed under Aus: Cus is a synonym in the target",
        "Eus linked to Aus: Cus is a synonym in the target");
    if (mode != Mode.NEW_ONLY) {
      assertThat(issues).contains("status differs: Cus is accepted in the source but a synonym in the "
          + "target, left unchanged; its vernacular names, distributions etc. were not copied (1)");
    }
  }

  // The reverse: Aus bus is accepted in the target and a synonym in the source.
  @ParameterizedTest
  @EnumSource(Mode.class)
  void acceptedTargetNameNeverBecomesASynonymAsWell(Mode mode) throws Exception {
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, null);
    int bus = taxon(target, "Aus bus", "species", Status.ACCEPTED, aus);
    int srcAus = taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int cus = taxon(source, "Aus cus", "species", Status.ACCEPTED, srcAus);
    synonym(source, "Aus bus", "species", Status.SYNONYM, cus);

    List<String> issues = apply(plan(), mode, true);

    NameUsage kept = usages.findByIdInProject(target, bus);
    assertThat(kept.getStatus()).isEqualTo(Status.ACCEPTED);
    assertThat(kept.getParentId()).isEqualTo(aus);
    assertThat(synonymAccepted.findAcceptedFor(target, bus)).isEmpty();
    assertThat(merged("Aus cus").getParentId()).isEqualTo(aus);
    if (mode == Mode.NEW_ONLY) {
      assertThat(issues).isEmpty();
    } else {
      assertThat(issues).containsExactly(
          "status differs: Aus bus is a synonym in the source but accepted in the target, left unchanged");
    }
  }

  // An accepted name can't have an unassessed parent, and a synonym of two names has no single
  // accepted one: both times the next higher taxon that can hold the new name does.
  @Test
  void newTaxonClimbsToTheNearestTaxonThatCanHoldIt() throws Exception {
    int family = taxon(target, "Ausidae", "family", Status.ACCEPTED, null);
    int unassessed = taxon(target, "Bus", "genus", Status.UNASSESSED, family);
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, family);
    int xus = taxon(target, "Xus", "genus", Status.ACCEPTED, family);
    int split = synonym(target, "Cus", "genus", Status.SYNONYM, aus);
    synonymAccepted.link(target, split, xus, 1);

    int srcFamily = taxon(source, "Ausidae", "family", Status.ACCEPTED, null);
    int srcBus = taxon(source, "Bus", "genus", Status.ACCEPTED, srcFamily);
    taxon(source, "Bus novus", "species", Status.ACCEPTED, srcBus);
    taxon(source, "Bus dubius", "species", Status.UNASSESSED, srcBus);
    int srcCus = taxon(source, "Cus", "genus", Status.ACCEPTED, srcFamily);
    taxon(source, "Cus novus", "species", Status.ACCEPTED, srcCus);

    List<String> issues = apply(plan(), Mode.FILL_GAPS, true);

    assertThat(merged("Bus novus").getParentId()).isEqualTo(family);
    assertThat(merged("Bus dubius").getParentId()).isEqualTo(unassessed);
    assertThat(merged("Cus novus").getParentId()).isEqualTo(family);
    assertThat(issues).contains("Bus novus placed under Ausidae: Bus is unassessed in the target",
        "Cus novus placed under Ausidae: Cus is a synonym in the target");
  }

  // Unassessed names are taxa: they have a place in the tree and taxon data.
  @Test
  void newUnassessedTaxonKeepsItsParentAndData() throws Exception {
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, null);
    int srcAus = taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int dubius = taxon(source, "Aus dubius", "species", Status.UNASSESSED, srcAus);
    distribution(source, dubius, "Africa");

    List<String> issues = apply(plan(), Mode.FILL_GAPS, true);

    NameUsage added = merged("Aus dubius");
    assertThat(added.getStatus()).isEqualTo(Status.UNASSESSED);
    assertThat(added.getParentId()).isEqualTo(aus);
    assertThat(distributions.findByUsage(target, added.getId())).hasSize(1);
    assertThat(issues).isEmpty();
  }

  // A misapplied name is a different usage of the same name, so it is neither merged into the
  // accepted one nor the other way round.
  @Test
  void misappliedNameIsAddedNextToTheAcceptedNameOfTheSameSpelling() throws Exception {
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, null);
    int bus = taxon(target, "Aus bus", "species", Status.ACCEPTED, aus);
    int cus = taxon(target, "Aus cus", "species", Status.ACCEPTED, aus);
    int srcAus = taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int srcCus = taxon(source, "Aus cus", "species", Status.ACCEPTED, srcAus);
    synonym(source, "Aus bus", "species", Status.MISAPPLIED, srcCus);

    JsonNode planned = plan();
    assertThat(planned.get("metrics").get("names").get("possibleHomonym").asInt()).isEqualTo(1);
    apply(planned, Mode.FILL_GAPS, true);

    List<NameUsage> both = usages.findAllByProject(target).stream()
        .filter(u -> "Aus bus".equals(u.getScientificName())).toList();
    assertThat(both).extracting(NameUsage::getStatus)
        .containsExactlyInAnyOrder(Status.ACCEPTED, Status.MISAPPLIED);
    int added = both.stream().filter(u -> u.getId() != bus).findFirst().orElseThrow().getId();
    assertThat(synonymAccepted.findAcceptedFor(target, added)).containsExactly(cus);

    // Merging the same source again finds the misapplied name instead of adding another one.
    apply(plan(), Mode.FILL_GAPS, true);
    assertThat(usages.findAllByProject(target)).hasSize(4);
  }

  @Test
  void planCountsAndListsMatchedNamesWithADifferentStatus() throws Exception {
    int aus = taxon(target, "Aus", "genus", Status.ACCEPTED, null);
    synonym(target, "Cus", "genus", Status.SYNONYM, aus);
    taxon(source, "Aus", "genus", Status.ACCEPTED, null);
    int cus = taxon(source, "Cus", "genus", Status.ACCEPTED, null);
    taxon(source, "Cus dus", "species", Status.ACCEPTED, cus);

    JsonNode planned = plan();
    assertThat(planned.get("metrics").get("statusDiffers").asInt()).isEqualTo(1);

    JsonNode rows = mapping(planned, "entity=name&statusDiffers=true");
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).get("sourceId").asString()).isEqualTo(String.valueOf(cus));
    assertThat(rows.get(0).get("sourceStatus").asString()).isEqualTo("ACCEPTED");
    assertThat(rows.get(0).get("targetStatus").asString()).isEqualTo("SYNONYM");
    assertThat(mapping(planned, "entity=name")).hasSize(3);
    assertThat(mapping(planned, "entity=reference&statusDiffers=true")).isEmpty();
  }
}
