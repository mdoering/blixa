package org.catalogueoflife.editor.tree;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.catalogueoflife.editor.project.ProjectMember;
import org.catalogueoflife.editor.project.ProjectMemberMapper;
import org.catalogueoflife.editor.project.Role;
import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.catalogueoflife.editor.user.AppUser;
import org.catalogueoflife.editor.user.AppUserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@AutoConfigureMockMvc
@ActiveProfiles("test")
class TreeApiIT extends AbstractPostgresIT {

  @Autowired MockMvc mvc;
  @Autowired AppUserService users;
  @Autowired ProjectMemberMapper members;
  @Autowired ObjectMapper json;

  private void ensureUser(String username) {
    AppUser existing = users.requireByUsernameOrNull(username);
    if (existing == null) users.createLocal(username, "pw", username);
  }

  private long createProject(String title) throws Exception {
    String body = mvc.perform(post("/api/projects").with(csrf())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"title\":\"" + title + "\",\"nomCode\":\"zoological\"}"))
        .andExpect(status().isCreated())
        .andReturn().getResponse().getContentAsString();
    return json.readTree(body).get("id").asLong();
  }

  private long createUsage(long pid, String name, String rank, String statusValue, Long parentId)
      throws Exception {
    String parentJson = parentId == null ? "" : ",\"parentId\":" + parentId;
    String body = mvc.perform(post("/api/projects/" + pid + "/usages").with(csrf())
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"scientificName\":\"" + name + "\",\"rank\":\"" + rank
                + "\",\"status\":\"" + statusValue + "\"" + parentJson + "}"))
        .andExpect(status().isCreated())
        .andReturn().getResponse().getContentAsString();
    return json.readTree(body).get("id").asLong();
  }

  private java.util.List<Long> childIds(long pid, long parentId, int limit, int offset) throws Exception {
    String body = mvc.perform(get("/api/projects/" + pid + "/tree/children/" + parentId)
            .param("limit", String.valueOf(limit)).param("offset", String.valueOf(offset)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    java.util.List<Long> ids = new java.util.ArrayList<>();
    for (JsonNode n : json.readTree(body)) ids.add(n.get("id").asLong());
    return ids;
  }

  // children including the provisional (unassessed) layer -- needed to observe unassessed nodes,
  // which the default (accepted-backbone-only) children endpoint hides.
  private java.util.List<Long> childIdsUnassessed(long pid, long parentId) throws Exception {
    String body = mvc.perform(get("/api/projects/" + pid + "/tree/children/" + parentId)
            .param("unassessed", "true"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    java.util.List<Long> ids = new java.util.ArrayList<>();
    for (JsonNode n : json.readTree(body)) ids.add(n.get("id").asLong());
    return ids;
  }

  @Test
  @WithMockUser(username = "treePagingOwner")
  void childrenPagingIsDeterministicAndNonOverlapping() throws Exception {
    ensureUser("treePagingOwner");
    long pid = createProject("treepagingproj");
    long genus = createUsage(pid, "Aus", "genus", "accepted", null);
    // 5 accepted children, no explicit ordinal (all NULL) -- the case where a non-deterministic
    // ORDER BY would let offset pages skip/duplicate. The n.id tiebreaker makes paging stable.
    for (int i = 1; i <= 5; i++) createUsage(pid, "Aus sp" + i, "species", "accepted", genus);

    java.util.List<Long> full = childIds(pid, genus, 50, 0);
    assertThat(full).hasSize(5);

    // Paged in windows of 2 (2 + 2 + 1) -> exactly the full list, same order, no overlap/gap.
    java.util.List<Long> paged = new java.util.ArrayList<>();
    paged.addAll(childIds(pid, genus, 2, 0));
    paged.addAll(childIds(pid, genus, 2, 2));
    paged.addAll(childIds(pid, genus, 2, 4));
    assertThat(paged).containsExactlyElementsOf(full);
    assertThat(new java.util.HashSet<>(paged)).hasSize(5); // no duplicates across page boundaries
  }

  @Test
  @WithMockUser(username = "treeOwner")
  void rootsChildrenPathAndAuthz() throws Exception {
    ensureUser("treeOwner");
    ensureUser("treeOutsider");
    long pid = createProject("treeproj");

    // Animalia -> Chordata -> Mammalia, plus a second root Plantae.
    long animaliaId = createUsage(pid, "Animalia", "kingdom", "accepted", null);
    long chordataId = createUsage(pid, "Chordata", "phylum", "accepted", animaliaId);
    long mammaliaId = createUsage(pid, "Mammalia", "class", "accepted", chordataId);
    long plantaeId = createUsage(pid, "Plantae", "kingdom", "accepted", null);

    // a synonym, linked to Mammalia via synonym-of -- it must NOT show up as a tree node
    // anywhere (not a root, not a child of Mammalia, and Mammalia's childCount stays 0).
    long synId = createUsage(pid, "Mammalia synonym", "class", "synonym", null);
    mvc.perform(put("/api/projects/" + pid + "/usages/" + synId + "/synonym-of/" + mammaliaId)
            .with(csrf()))
        .andExpect(status().isNoContent());

    // roots: Animalia (childCount 1) + Plantae (childCount 0), alphabetically ordered; no synonym.
    mvc.perform(get("/api/projects/" + pid + "/tree/roots"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].id").value(animaliaId))
        .andExpect(jsonPath("$[0].scientificName").value("Animalia"))
        .andExpect(jsonPath("$[0].childCount").value(1))
        .andExpect(jsonPath("$[1].id").value(plantaeId))
        .andExpect(jsonPath("$[1].childCount").value(0));

    // children of Animalia: just Chordata, which itself has one child (Mammalia).
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + animaliaId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(chordataId))
        .andExpect(jsonPath("$[0].scientificName").value("Chordata"))
        .andExpect(jsonPath("$[0].childCount").value(1));

    // children of Mammalia: empty -- the linked synonym is NOT a tree child.
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + mammaliaId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));

    // ancestor path of Mammalia is root-first: Animalia, Chordata, Mammalia.
    mvc.perform(get("/api/projects/" + pid + "/tree/path/" + mammaliaId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(3))
        .andExpect(jsonPath("$[0].scientificName").value("Animalia"))
        .andExpect(jsonPath("$[1].scientificName").value("Chordata"))
        .andExpect(jsonPath("$[2].scientificName").value("Mammalia"));

    // a root's own path is just itself.
    mvc.perform(get("/api/projects/" + pid + "/tree/path/" + plantaeId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].scientificName").value("Plantae"));

    // a non-member gets 404, not an empty/leaked result.
    mvc.perform(get("/api/projects/" + pid + "/tree/roots").with(user("treeOutsider")))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error").exists());
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + animaliaId).with(user("treeOutsider")))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/projects/" + pid + "/tree/nodes/" + mammaliaId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scientificName").value("Mammalia"))
        .andExpect(jsonPath("$.childCount").value(0));
    mvc.perform(get("/api/projects/" + pid + "/tree/nodes/" + mammaliaId).with(user("treeOutsider")))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/projects/" + pid + "/tree/path/" + mammaliaId).with(user("treeOutsider")))
        .andExpect(status().isNotFound());

    // a synonym is never a tree node, so its "path" must not leak out as a 200 -- the recursive
    // CTE's base case is filtered to status = 'ACCEPTED', producing an empty path that
    // TreeService.path turns into 404 (see findPath's Javadoc).
    mvc.perform(get("/api/projects/" + pid + "/tree/nodes/" + synId))
        .andExpect(status().isNotFound());
    mvc.perform(get("/api/projects/" + pid + "/tree/path/" + synId))
        .andExpect(status().isNotFound());
  }

  private org.springframework.test.web.servlet.ResultActions move(long pid, long id, Long parentId,
      int version, String asUser) throws Exception {
    String parentJson = parentId == null ? "null" : String.valueOf(parentId);
    var req = put("/api/projects/" + pid + "/tree/usages/" + id + "/parent").with(csrf())
        .contentType(MediaType.APPLICATION_JSON)
        .content("{\"parentId\":" + parentJson + ",\"version\":" + version + "}");
    if (asUser != null) {
      req = req.with(user(asUser));
    }
    return mvc.perform(req);
  }

  @Test
  @WithMockUser(username = "treeMoveOwner")
  void moveReparentCycleSafe() throws Exception {
    ensureUser("treeMoveOwner");
    ensureUser("treeMoveViewer");
    long pid = createProject("treemoveproj");

    AppUser viewer = users.requireByUsernameOrNull("treeMoveViewer");
    members.upsert(new ProjectMember((int) pid, viewer.getId(), Role.VIEWER.dbValue()));

    // Animalia -> Chordata -> Mammalia, plus a second root Plantae, plus a synonym of Mammalia
    // (never a valid move target -- it isn't ACCEPTED).
    long animaliaId = createUsage(pid, "Animalia", "kingdom", "accepted", null);
    long chordataId = createUsage(pid, "Chordata", "phylum", "accepted", animaliaId);
    long mammaliaId = createUsage(pid, "Mammalia", "class", "accepted", chordataId);
    long plantaeId = createUsage(pid, "Plantae", "kingdom", "accepted", null);
    long synId = createUsage(pid, "Mammalia synonym", "class", "synonym", null);
    mvc.perform(put("/api/projects/" + pid + "/usages/" + synId + "/synonym-of/" + mammaliaId)
            .with(csrf()))
        .andExpect(status().isNoContent());

    // Cycle guard: Mammalia is still Animalia's descendant (via Chordata) at this point, so
    // making Animalia a child of Mammalia would loop the tree back on itself -- rejected.
    move(pid, animaliaId, mammaliaId, 0, null).andExpect(status().isBadRequest());

    // A viewer may not move anything, regardless of whether the move would otherwise be valid.
    move(pid, mammaliaId, plantaeId, 0, "treeMoveViewer").andExpect(status().isForbidden());

    // A synonym is not a valid parent -- it was never a tree node.
    move(pid, mammaliaId, synId, 0, null).andExpect(status().isBadRequest());

    // Stale version on the moved node itself: reparent's optimistic-lock CAS matches no row.
    move(pid, mammaliaId, plantaeId, 99, null).andExpect(status().isConflict());

    // The actual move: Mammalia leaves Chordata and becomes a direct child of Plantae.
    move(pid, mammaliaId, plantaeId, 0, null).andExpect(status().isOk());

    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + plantaeId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(mammaliaId))
        .andExpect(jsonPath("$[0].scientificName").value("Mammalia"));
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + chordataId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
    mvc.perform(get("/api/projects/" + pid + "/tree/path/" + mammaliaId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].scientificName").value("Plantae"))
        .andExpect(jsonPath("$[1].scientificName").value("Mammalia"));

    // parentId: null moves Chordata (still version 0 -- untouched by the Mammalia move above) to
    // the top level, making it a third root; Animalia loses its only child.
    move(pid, chordataId, null, 0, null).andExpect(status().isOk());

    mvc.perform(get("/api/projects/" + pid + "/tree/roots"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(3))
        .andExpect(jsonPath("$[0].scientificName").value("Animalia"))
        .andExpect(jsonPath("$[0].childCount").value(0))
        .andExpect(jsonPath("$[1].scientificName").value("Chordata"))
        .andExpect(jsonPath("$[1].childCount").value(0))
        .andExpect(jsonPath("$[2].scientificName").value("Plantae"))
        .andExpect(jsonPath("$[2].childCount").value(1));
  }

  @Test
  @WithMockUser(username = "treeUnaMoveOwner")
  void unassessedTaxonCanBeReparented() throws Exception {
    ensureUser("treeUnaMoveOwner");
    long pid = createProject("treeunamoveproj");
    // Accepted backbone: two genera. An unassessed ("provisionally accepted") species under Aus.
    long genusA = createUsage(pid, "Aus", "genus", "accepted", null);
    long genusB = createUsage(pid, "Bus", "genus", "accepted", null);
    long prov = createUsage(pid, "Aus provisius", "species", "unassessed", genusA);

    assertThat(childIdsUnassessed(pid, genusA)).containsExactly(prov);

    // An unassessed taxon is a tree node and may be reparented (formerly accepted-only -> 404).
    move(pid, prov, genusB, 0, null).andExpect(status().isOk());
    assertThat(childIdsUnassessed(pid, genusA)).isEmpty();
    assertThat(childIdsUnassessed(pid, genusB)).containsExactly(prov);

    // It may also hang under an unassessed parent (the provisional layer may nest).
    long provRoot = createUsage(pid, "Provisrootus", "genus", "unassessed", null);
    move(pid, prov, provRoot, 1, null).andExpect(status().isOk());
    assertThat(childIdsUnassessed(pid, provRoot)).containsExactly(prov);

    // But an ACCEPTED taxon may never sit under an unassessed parent -- the accepted backbone stays
    // self-contained.
    move(pid, genusA, provRoot, 0, null).andExpect(status().isBadRequest());

    // Cycle guard holds through the unassessed layer too: an unassessed chain U1 -> U2 cannot be
    // looped by moving U1 under its own (unassessed) descendant U2.
    long u1 = createUsage(pid, "Unoa", "genus", "unassessed", null);
    long u2 = createUsage(pid, "Unoa duo", "species", "unassessed", u1);
    move(pid, u1, u2, 0, null).andExpect(status().isBadRequest());
  }

  @Test
  @WithMockUser(username = "treeUnaOwner")
  void unassessedToggleControlsWhetherProvisionalNodesShow() throws Exception {
    ensureUser("treeUnaOwner");
    long pid = createProject("treeunaproj");
    long acc = createUsage(pid, "Acceptedgenus", "genus", "accepted", null);
    long accSp = createUsage(pid, "Acceptedgenus speciesa", "species", "accepted", acc);
    createUsage(pid, "Acceptedgenus provisia", "species", "unassessed", acc); // unassessed child
    createUsage(pid, "Provisrootus", "genus", "unassessed", null); // unassessed root

    // Default: only the accepted backbone. One root (the accepted genus), whose childCount counts
    // only its accepted child; the unassessed root and unassessed child are hidden.
    mvc.perform(get("/api/projects/" + pid + "/tree/roots"))
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value((int) acc))
        .andExpect(jsonPath("$[0].childCount").value(1));
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + acc))
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value((int) accSp));

    // With ?unassessed=true the provisional layer shows too: the unassessed root appears, and the
    // accepted genus's childCount + children now include its unassessed child.
    mvc.perform(get("/api/projects/" + pid + "/tree/roots?unassessed=true"))
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].id").value((int) acc))
        .andExpect(jsonPath("$[0].childCount").value(2));
    mvc.perform(get("/api/projects/" + pid + "/tree/children/" + acc + "?unassessed=true"))
        .andExpect(jsonPath("$.length()").value(2));
  }
}
