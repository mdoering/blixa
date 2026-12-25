package org.catalogueoflife.editor.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.catalogueoflife.editor.child.DistributionMapper;
import org.catalogueoflife.editor.child.dto.DistributionRequest;
import org.catalogueoflife.editor.merge.dto.Mode;
import org.catalogueoflife.editor.name.IdSeqMapper;
import org.catalogueoflife.editor.name.NameUsage;
import org.catalogueoflife.editor.name.NameUsageMapper;
import org.catalogueoflife.editor.name.Status;
import org.catalogueoflife.editor.name.SynonymAcceptedMapper;
import org.catalogueoflife.editor.parse.NameParserService;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUserService;
import org.gbif.nameparser.api.NomCode;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// Two projects to merge, and what a test needs to fill them and run a merge through the API.
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "mergeUser")
abstract class AbstractMergeIT extends AbstractPostgresIT {

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired ObjectMapper json;
  @Autowired NameUsageMapper usages;
  @Autowired SynonymAcceptedMapper synonymAccepted;
  @Autowired DistributionMapper distributions;
  @Autowired IdSeqMapper idSeq;
  @Autowired NameParserService parser;

  protected int userId;
  protected int target;
  protected int source;

  @BeforeEach
  void projects() throws Exception {
    if (users.requireByUsernameOrNull("mergeUser") == null) {
      users.createLocal("mergeUser", "pw", "mergeUser");
    }
    userId = users.requireByUsernameOrNull("mergeUser").getId();
    String tag = UUID.randomUUID().toString(); // project titles are unique
    target = createProject("target " + tag);
    source = createProject("source " + tag);
  }

  protected int createProject(String title) throws Exception {
    String body = mvc.perform(post("/api/projects").with(csrf()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"" + title + "\",\"nomCode\":\"zoological\"}"))
        .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
    return json.readTree(body).get("id").asInt();
  }

  protected int taxon(int project, String name, String rank, Status status, Integer parentId) {
    NameUsage u = new NameUsage();
    u.setProjectId(project);
    u.setScientificName(name);
    u.setRank(rank);
    u.setStatus(status);
    u.setParentId(parentId);
    u.setModifiedBy(userId);
    parser.parseInto(u, NomCode.ZOOLOGICAL);
    u.setId(idSeq.allocate(project, "name_usage"));
    usages.insert(u);
    return u.getId();
  }

  protected int synonym(int project, String name, String rank, Status status, int acceptedId) {
    int id = taxon(project, name, rank, status, null);
    synonymAccepted.link(project, id, acceptedId, 0);
    return id;
  }

  protected void distribution(int project, int usageId, String area) {
    distributions.insert(project, idSeq.allocate(project, "distribution"), usageId,
        new DistributionRequest(area, null, null, null, null, null, null, null), userId);
  }

  protected JsonNode poll(long runId) throws Exception {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
    JsonNode run;
    do {
      run = json.readTree(mvc.perform(get("/api/projects/" + target + "/merge/" + runId))
          .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
      if (!List.of("RUNNING", "APPLYING").contains(run.get("status").asString())) {
        return run;
      }
      Thread.sleep(50);
    } while (Instant.now().isBefore(deadline));
    throw new AssertionError("merge run still busy: " + run);
  }

  protected JsonNode plan() throws Exception {
    String body = mvc.perform(post("/api/projects/" + target + "/merge").with(csrf())
            .param("source", String.valueOf(source)))
        .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
    JsonNode planned = poll(json.readTree(body).get("id").asLong());
    assertThat(planned.get("status").asString()).isEqualTo("PLANNED");
    return planned;
  }

  // Applies a plan that is expected to succeed, and returns the messages of its issues.
  protected List<String> apply(JsonNode planned, Mode mode, boolean transactional) throws Exception {
    JsonNode done = applied(planned, mode, transactional);
    assertThat(done.get("status").asString()).as(String.valueOf(done.get("error"))).isEqualTo("DONE");
    return done.get("issues").valueStream().map(i -> i.get("message").asString()).toList();
  }

  protected JsonNode applied(JsonNode planned, Mode mode, boolean transactional) throws Exception {
    long runId = planned.get("id").asLong();
    mvc.perform(post("/api/projects/" + target + "/merge/" + runId + "/apply").with(csrf())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"mode\":\"" + mode + "\",\"transactional\":" + transactional + "}"))
        .andExpect(status().isAccepted());
    return poll(runId);
  }

  protected JsonNode mapping(JsonNode planned, String query) throws Exception {
    return json.readTree(mvc.perform(
            get("/api/projects/" + target + "/merge/" + planned.get("id").asLong() + "/mapping?" + query))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("items");
  }

  protected NameUsage merged(String name) {
    List<NameUsage> found = usages.findAllByProject(target).stream()
        .filter(u -> name.equals(u.getScientificName())).toList();
    assertThat(found).as(name).hasSize(1);
    return found.get(0);
  }
}
