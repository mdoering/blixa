package org.catalogueoflife.editor.auth;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUser;
import org.catalogueoflife.editor.user.AppUserMapper;
import org.catalogueoflife.editor.user.AppUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

// Only ACTIVE accounts may use the API, however the path is written (see ActiveAccount).
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AccountGateIT extends AbstractPostgresIT {

  private static final String PENDING = "0000-0003-7777-0001";
  private static final String DISABLED = "0000-0003-7777-0002";
  private static final String ACTIVE = "0000-0003-7777-0003";

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired AppUserMapper mapper;

  @BeforeEach
  void accounts() {
    account(PENDING, "PENDING");
    account(DISABLED, "DISABLED");
    account(ACTIVE, "ACTIVE");
  }

  private void account(String orcid, String state) {
    AppUser u = users.upsertFromOrcid(orcid, "Gate " + state, "Gate", state);
    u.setState(state);
    mapper.update(u);
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "/api/projects",
      "/%61pi/projects", // the same endpoint to Spring MVC
      "/api/%70rojects",
      "/api/me/username",
      "/api/no-such-endpoint",
      "/no-such-page"})
  void inactiveAccountsAreShutOut(String path) throws Exception {
    mvc.perform(get(URI.create(path)).with(user(PENDING)))
       .andExpect(status().isForbidden())
       .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
       .andExpect(jsonPath("$.error").value("account not active"))
       .andExpect(jsonPath("$.state").value("PENDING"));
    mvc.perform(get(URI.create(path)).with(user(DISABLED)))
       .andExpect(status().isForbidden())
       .andExpect(jsonPath("$.state").value("DISABLED"));
  }

  @Test
  void aPendingAccountCannotCreateAProjectThroughAnEncodedPath() throws Exception {
    mvc.perform(post(URI.create("/%61pi/projects")).with(user(PENDING)).with(csrf())
            .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"Smuggled in\"}"))
       .andExpect(status().isForbidden());
    // the path itself is fine for an active account
    mvc.perform(get(URI.create("/%61pi/projects")).with(user(ACTIVE))).andExpect(status().isOk());
  }

  @Test
  void anAccountThatNoLongerExistsHasToSignInAgain() throws Exception {
    mvc.perform(get("/api/projects").with(user("gone"))).andExpect(status().isUnauthorized());
    mvc.perform(get("/api/me").with(user("gone"))).andExpect(status().isUnauthorized());
  }

  @Test
  void whatTheApprovalScreenNeedsStaysOpen() throws Exception {
    mvc.perform(get("/api/me").with(user(PENDING)))
       .andExpect(status().isOk())
       .andExpect(jsonPath("$.state").value("PENDING"));
    mvc.perform(get("/api/config").with(user(PENDING))).andExpect(status().isOk());
    mvc.perform(get("/api/public/projects").with(user(PENDING))).andExpect(status().isOk());
    mvc.perform(post("/api/auth/logout").with(user(PENDING)).with(csrf())).andExpect(status().isOk());
  }

  @Test
  void otherDenialsKeepTheirAnswer() throws Exception {
    // not signed in at all: 401, which is what sends the frontend to the sign-in page
    mvc.perform(get("/api/projects")).andExpect(status().isUnauthorized());
    mvc.perform(get(URI.create("/%61pi/projects"))).andExpect(status().isUnauthorized());
    // a missing CSRF token is not reported as an inactive account
    mvc.perform(post("/api/projects").with(user(ACTIVE))
            .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"No token\"}"))
       .andExpect(status().isForbidden())
       .andExpect(content().string(""));
  }
}
