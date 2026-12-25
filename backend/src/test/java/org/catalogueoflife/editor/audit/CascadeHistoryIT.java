package org.catalogueoflife.editor.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// One action that changes many records -- deleting or demoting a name, deleting a reference -- must
// leave a history entry for each of them, not only for the one the user clicked on.
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "cascadeOwner")
class CascadeHistoryIT extends AbstractPostgresIT {

  private static final AtomicInteger SEQ = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;

  private String project;
  private long lastSeen; // the newest change before the action under test

  @BeforeEach
  void setUp() throws Exception {
    if (users.requireByUsernameOrNull("cascadeOwner") == null) {
      users.createLocal("cascadeOwner", "pw", "cascadeOwner");
    }
    project = "/api/projects/" + create("/api/projects",
        "{\"title\":\"cascade " + SEQ.incrementAndGet() + "\",\"nomCode\":\"zoological\"}");
  }

  private long create(String url, String body) throws Exception {
    return json.readTree(mvc.perform(post(url).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).get("id").asLong();
  }

  private long name(String name, String rank, String status, Long parentId) throws Exception {
    return create(project + "/usages", "{\"scientificName\":\"" + name + "\",\"rank\":\"" + rank
        + "\",\"status\":\"" + status + "\",\"parentId\":" + parentId + "}");
  }

  private long record(long usageId, String kind, String body) throws Exception {
    return create(project + "/usages/" + usageId + "/" + kind, body);
  }

  private void link(long synonym, long accepted) throws Exception {
    mvc.perform(put(project + "/usages/" + synonym + "/synonym-of/" + accepted).with(csrf()))
        .andExpect(status().isNoContent());
  }

  private JsonNode read(String path) throws Exception {
    return json.readTree(mvc.perform(get(project + path)).andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString());
  }

  private void act(MockHttpServletRequestBuilder request) throws Exception {
    lastSeen = read("/changes?limit=1").get(0).get("id").asLong();
    mvc.perform(request.with(csrf())).andExpect(status().is2xxSuccessful());
  }

  // What the action logged, newest first: "DELETE name_usage 3 Aus bus".
  private List<String> logged() throws Exception {
    List<String> out = new ArrayList<>();
    for (JsonNode c : changes()) {
      String label = c.get("entityLabel").isNull() ? "-" : c.get("entityLabel").asString();
      out.add(c.get("operation").asString() + " " + c.get("entityType").asString() + " "
          + c.get("entityId").asLong() + " " + label);
    }
    return out;
  }

  private List<JsonNode> changes() throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode c : read("/changes?limit=200")) {
      if (c.get("id").asLong() > lastSeen) out.add(c);
    }
    return out;
  }

  private JsonNode diff(String entityType, long entityId) throws Exception {
    for (JsonNode c : changes()) {
      if (c.get("entityType").asString().equals(entityType) && c.get("entityId").asLong() == entityId) {
        return json.readTree(c.get("diff").asString());
      }
    }
    throw new AssertionError("no change for " + entityType + " " + entityId);
  }

  private void demote(long id, long acceptedId, String more) throws Exception {
    act(post(project + "/usages/" + id + "/demote").contentType(MediaType.APPLICATION_JSON)
        .content("{\"acceptedId\":" + acceptedId + ",\"status\":\"SYNONYM\"," + more + "\"version\":"
            + read("/usages/" + id).get("version").asInt() + "}"));
  }

  // Validation runs in the background after the commit.
  private int eventuallyOpenIssues(String rule, long usageId) throws Exception {
    int pid = Integer.parseInt(project.substring("/api/projects/".length()));
    int found = 0;
    for (int i = 0; i < 100 && found == 0; i++) {
      Thread.sleep(100);
      found = jdbc.queryForObject("SELECT count(*) FROM issue WHERE project_id = ? AND entity_id = ?"
          + " AND rule = ? AND status = 'OPEN'", Integer.class, pid, usageId, rule);
    }
    return found;
  }

  @Test
  void deletingASubtreeLogsEveryNameRecordAndLink() throws Exception {
    long family = name("Aidae", "family", "accepted", null);
    long genus = name("Aus", "genus", "accepted", family);
    long species = name("Aus bus", "species", "accepted", genus);
    long synonym = name("Xus bus", "species", "synonym", null);
    link(synonym, species);
    long vernacular = record(species, "vernaculars", "{\"name\":\"Aye\",\"language\":\"eng\"}");
    long distribution = record(species, "distributions", "{\"area\":\"Europe\"}");
    long media = record(species, "media", "{\"url\":\"http://x/a.jpg\"}");
    long estimate = record(genus, "estimates", "{\"estimate\":3}");
    long property = record(species, "properties", "{\"property\":\"size\",\"value\":\"3 mm\"}");
    long type = record(species, "type-material", "{\"citation\":\"NHM 1\"}");
    long relation = record(synonym, "relations", "{\"type\":\"basionym\",\"relatedUsageId\":" + species + "}");
    // of a name that stays, to one that doesn't
    long incoming = record(family, "relations", "{\"type\":\"later homonym\",\"relatedUsageId\":" + species + "}");

    act(delete(project + "/usages/" + genus).param("mode", "SUBTREE"));

    List<String> logged = logged();
    // the names are still named although they are gone, and the one the user deleted is on top
    assertThat(logged.subList(0, 3)).containsExactly("DELETE name_usage " + genus + " Aus",
        "DELETE name_usage " + species + " Aus bus", "DELETE name_usage " + synonym + " Xus bus");
    assertThat(logged.subList(3, logged.size())).containsExactlyInAnyOrder(
        "DELETE synonym_link " + synonym + " -", "DELETE vernacular " + vernacular + " -",
        "DELETE distribution " + distribution + " -", "DELETE media " + media + " -",
        "DELETE estimate " + estimate + " -", "DELETE property " + property + " -",
        "DELETE type_material " + type + " -", "DELETE name_relation " + relation + " -",
        "DELETE name_relation " + incoming + " Aidae");
    assertThat(read("/usages/" + family + "/relations")).isEmpty();
    assertThat(diff("name_relation", incoming).at("/before/relatedUsageId").asLong()).isEqualTo(species);
    // enough to enter the lost data again
    assertThat(diff("name_usage", species).at("/before/parentId").asLong()).isEqualTo(genus);
    assertThat(diff("distribution", distribution).at("/before/area").asString()).isEqualTo("Europe");
    assertThat(diff("distribution", distribution).at("/before/usageId").asLong()).isEqualTo(species);
    assertThat(diff("synonym_link", synonym).at("/before/acceptedId").asLong()).isEqualTo(species);
  }

  @Test
  void deletingOneNameLogsItsMovedChildrenAndRechecksItsSynonyms() throws Exception {
    long family = name("Bidae", "family", "accepted", null);
    long genus = name("Bus", "genus", "accepted", family);
    long species = name("Bus cus", "species", "accepted", genus);
    long synonym = name("Yus", "genus", "synonym", null);
    link(synonym, genus);

    act(delete(project + "/usages/" + genus).param("mode", "FOCAL_ONLY"));

    assertThat(logged()).containsExactly("DELETE name_usage " + genus + " Bus",
        "DELETE synonym_link " + synonym + " Yus", "UPDATE name_usage " + species + " Bus cus");
    JsonNode moved = diff("name_usage", species);
    assertThat(moved.at("/parentId/from").asLong()).isEqualTo(genus);
    assertThat(moved.at("/parentId/to").asLong()).isEqualTo(family);
    // the synonym has lost its accepted name, which is an issue
    assertThat(eventuallyOpenIssues("synonym_without_accepted", synonym)).isOne();
  }

  @Test
  void demotingLogsDroppedRecordsMovedChildrenAndLinks() throws Exception {
    long target = name("Cus", "genus", "accepted", null);
    long genus = name("Dus", "genus", "accepted", null);
    long species = name("Dus eus", "species", "accepted", genus);
    long synonym = name("Zus", "genus", "synonym", null);
    link(synonym, genus);
    long distribution = record(genus, "distributions", "{\"area\":\"Asia\"}");
    long type = record(genus, "type-material", "{\"citation\":\"NHM 2\"}"); // stays: synonyms have types

    demote(genus, target, "\"childrenTo\":\"new-accepted\",\"synonymsTo\":\"new-accepted\",");

    List<String> logged = logged();
    assertThat(logged.getFirst()).isEqualTo("UPDATE name_usage " + genus + " Dus");
    assertThat(logged).containsExactlyInAnyOrder("UPDATE name_usage " + genus + " Dus",
        "CREATE synonym_link " + genus + " Dus", "CREATE synonym_link " + synonym + " Zus",
        "DELETE synonym_link " + synonym + " Zus", "UPDATE name_usage " + species + " Dus eus",
        "DELETE distribution " + distribution + " Dus");
    assertThat(diff("distribution", distribution).at("/before/area").asString()).isEqualTo("Asia");
    assertThat(read("/usages/" + genus + "/type-material").get(0).get("id").asLong()).isEqualTo(type);
  }

  @Test
  void demotingLogsSynonymsMadeUnassessedAndPromotingLogsLinks() throws Exception {
    long target = name("Eus", "genus", "accepted", null);
    long genus = name("Fus", "genus", "accepted", null);
    long synonym = name("Wus", "genus", "synonym", null);
    link(synonym, genus);

    demote(genus, target, "\"synonymsTo\":\"unassessed\",");
    assertThat(logged()).containsExactlyInAnyOrder("UPDATE name_usage " + genus + " Fus",
        "CREATE synonym_link " + genus + " Fus", "DELETE synonym_link " + synonym + " Wus",
        "UPDATE name_usage " + synonym + " Wus");
    JsonNode status = diff("name_usage", synonym).get("status");
    assertThat(status.get("from").asString()).isEqualTo("SYNONYM");
    assertThat(status.get("to").asString()).isEqualTo("UNASSESSED");

    act(post(project + "/usages/" + genus + "/promote").contentType(MediaType.APPLICATION_JSON)
        .content("{\"parentId\":null,\"keepAcceptedIds\":[" + target + "],\"version\":"
            + read("/usages/" + genus).get("version").asInt() + "}"));
    long copy = read("/usages/" + target).get("synonymIds").get(0).asLong();
    assertThat(logged()).containsExactlyInAnyOrder("UPDATE name_usage " + genus + " Fus",
        "DELETE synonym_link " + genus + " Fus", "CREATE name_usage " + copy + " Fus",
        "CREATE synonym_link " + copy + " Fus");
  }

  @Test
  void deletingAReferenceClearsAndLogsEveryLinkToIt() throws Exception {
    long kept = create(project + "/references", "{\"citation\":\"Kept 1900\"}");
    long ref = create(project + "/references", "{\"citation\":\"Gone 1901\"}");
    long genus = name("Gus", "genus", "accepted", null);
    long other = name("Hus", "genus", "accepted", null);
    mvc.perform(put(project + "/usages/" + genus + "/references").with(csrf())
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"referenceIds\":[" + kept + "," + ref + "],\"version\":0}")).andExpect(status().isOk());
    long published = create(project + "/usages", "{\"scientificName\":\"Ius\",\"rank\":\"genus\","
        + "\"status\":\"accepted\",\"publishedInReferenceId\":" + ref + "}");
    String cites = "\"referenceId\":" + ref + "}";
    long vernacular = record(genus, "vernaculars", "{\"name\":\"Gee\"," + cites);
    long distribution = record(genus, "distributions", "{\"area\":\"Asia\"," + cites);
    long estimate = record(genus, "estimates", "{\"estimate\":3," + cites);
    long property = record(genus, "properties", "{\"property\":\"size\",\"value\":\"3 mm\"," + cites);
    long type = record(genus, "type-material", "{\"citation\":\"NHM 3\"," + cites);
    long relation = record(genus, "relations", "{\"type\":\"basionym\",\"relatedUsageId\":" + other + "," + cites);

    act(delete(project + "/references/" + ref));

    for (String kind : List.of("vernaculars", "distributions", "estimates", "properties", "type-material", "relations")) {
      assertThat(read("/usages/" + genus + "/" + kind).get(0).get("referenceId").isNull()).as(kind).isTrue();
    }
    List<String> logged = logged();
    assertThat(logged.getFirst()).startsWith("DELETE reference " + ref + " ").contains("Gone 1901");
    assertThat(logged.subList(1, logged.size())).containsExactlyInAnyOrder(
        "UPDATE name_usage " + genus + " Gus", "UPDATE name_usage " + published + " Ius",
        "UPDATE vernacular " + vernacular + " -", "UPDATE distribution " + distribution + " -",
        "UPDATE estimate " + estimate + " -", "UPDATE property " + property + " -",
        "UPDATE type_material " + type + " -", "UPDATE name_relation " + relation + " -");
    assertThat(diff("distribution", distribution).at("/referenceId/from").asLong()).isEqualTo(ref);
    assertThat(diff("name_usage", published).at("/publishedInReferenceId/from").asLong()).isEqualTo(ref);
    assertThat(diff("name_usage", genus).at("/referenceId/from")).hasSize(2);
    assertThat(diff("name_usage", genus).at("/referenceId/to").get(0).asLong()).isEqualTo(kept);
  }
}
