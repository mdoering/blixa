package org.catalogueoflife.editor.child;

import static org.hamcrest.Matchers.is;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.concurrent.atomic.AtomicInteger;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;

// A name and its records may only cite a reference of the same project.
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "childRefOwner")
class ChildReferenceIT extends AbstractPostgresIT {

  private static final AtomicInteger SEQ = new AtomicInteger();

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired ObjectMapper json;

  private String project;
  private long usage;
  private long ref;
  private long foreignRef; // exists, but only in another project

  @BeforeEach
  void setUp() throws Exception {
    if (users.requireByUsernameOrNull("childRefOwner") == null) {
      users.createLocal("childRefOwner", "pw", "childRefOwner");
    }
    String other = newProject();
    reference(other);
    foreignRef = reference(other);
    project = newProject();
    ref = reference(project);
    usage = id(send(post(project + "/usages"),
        "{\"scientificName\":\"Aus\",\"rank\":\"genus\",\"status\":\"accepted\"}"));
  }

  private String newProject() throws Exception {
    return "/api/projects/" + id(send(post("/api/projects"),
        "{\"title\":\"childref " + SEQ.incrementAndGet() + "\",\"nomCode\":\"zoological\"}"));
  }

  private long reference(String project) throws Exception {
    return id(send(post(project + "/references"), "{\"citation\":\"Smith 1900\"}"));
  }

  private ResultActions send(MockHttpServletRequestBuilder request, String body) throws Exception {
    return mvc.perform(request.with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private long id(ResultActions result) throws Exception {
    return json.readTree(result.andExpect(status().isCreated()).andReturn().getResponse()
        .getContentAsString()).get("id").asLong();
  }

  private void rejected(ResultActions result) throws Exception {
    result.andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error", is("reference not in project: " + foreignRef)));
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "vernaculars|\"name\":\"Ay\"", "distributions|\"area\":\"Asia\"", "estimates|\"estimate\":3",
      "properties|\"property\":\"size\"", "type-material|\"citation\":\"NHM\"", "relations|\"type\":\"basionym\""})
  void recordsCiteOnlyReferencesOfTheProject(String kind, String field) throws Exception {
    String url = project + "/usages/" + usage + "/" + kind;
    rejected(send(post(url), "{" + field + ",\"referenceId\":" + foreignRef + "}"));

    long id = id(send(post(url), "{" + field + ",\"referenceId\":" + ref + "}"));
    rejected(send(put(url + "/" + id), "{" + field + ",\"referenceId\":" + foreignRef + ",\"version\":0}"));
    send(put(url + "/" + id), "{" + field + ",\"referenceId\":null,\"version\":0}")
        .andExpect(status().isOk());
  }

  @Test
  void namesArePublishedOnlyInReferencesOfTheProject() throws Exception {
    String body = "{\"scientificName\":\"Bus\",\"rank\":\"genus\",\"status\":\"accepted\",\"version\":0,"
        + "\"publishedInReferenceId\":";
    rejected(send(post(project + "/usages"), body + foreignRef + "}"));
    rejected(send(put(project + "/usages/" + usage), body + foreignRef + "}"));
    send(put(project + "/usages/" + usage), body + ref + "}").andExpect(status().isOk());
  }
}
