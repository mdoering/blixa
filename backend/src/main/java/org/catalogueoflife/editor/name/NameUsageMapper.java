package org.catalogueoflife.editor.name;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.cursor.Cursor;
import org.catalogueoflife.editor.name.dto.IdStatus;
import org.catalogueoflife.editor.name.dto.RankName;
import org.catalogueoflife.editor.name.dto.UsageCounts;

@Mapper
public interface NameUsageMapper {

  // id is app-allocated (see IdSeqMapper) and set on `u` before calling insert -- the compound
  // (project_id, id) primary key means there is no DB identity/generated key to read back.
  // version and modified are left out of the insert column list so the DB defaults
  // (0 / now()) apply -- setting them explicitly to a null POJO value would insert
  // an explicit NULL and violate the NOT NULL constraint instead of using the default.
  @Insert("""
      INSERT INTO name_usage (
          project_id, id, alternative_id, parent_id, genus_id, ordinal,
          status, name_phrase, reference_id,
          scientific_name, authorship, rank, uninomial, genus, infrageneric_epithet,
          specific_epithet, infraspecific_epithet, cultivar_epithet, notho,
          combination_authorship, combination_ex_authorship, combination_authorship_year,
          basionym_authorship, basionym_ex_authorship, basionym_authorship_year,
          sanctioning_author, nom_status, published_in_reference_id, published_in_year,
          published_in_page, published_in_page_link, gender, gender_agreement, etymology, name_type,
          parse_state, remarks, modified_by)
      VALUES (
          #{projectId}, #{id},
          #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
          #{parentId}, #{genusId}, #{ordinal},
          #{status}, #{namePhrase},
          #{referenceId,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler},
          #{scientificName}, #{authorship}, #{rank}, #{uninomial}, #{genus}, #{infragenericEpithet},
          #{specificEpithet}, #{infraspecificEpithet}, #{cultivarEpithet}, #{notho},
          #{combinationAuthorship}, #{combinationExAuthorship}, #{combinationAuthorshipYear},
          #{basionymAuthorship}, #{basionymExAuthorship}, #{basionymAuthorshipYear},
          #{sanctioningAuthor}, #{nomStatus}, #{publishedInReferenceId}, #{publishedInYear},
          #{publishedInPage}, #{publishedInPageLink}, #{gender}, #{genderAgreement}, #{etymology}, #{nameType},
          #{parseState}, #{remarks}, #{modifiedBy})
      """)
  void insert(NameUsage u);

  @Select("""
      SELECT nu.*, ti.extinct, ti.environment,
             ti.temporal_range_start, ti.temporal_range_end
      FROM name_usage nu
      LEFT JOIN taxon_info ti ON ti.project_id = nu.project_id AND ti.usage_id = nu.id
      WHERE nu.project_id = #{projectId} AND nu.id = #{id}
      """)
  @Results(id = "nameUsageResult", value = {
      @Result(property = "id", column = "id", id = true),
      @Result(property = "projectId", column = "project_id", id = true),
      @Result(property = "alternativeId", column = "alternative_id",
          typeHandler = StringArrayTypeHandler.class),
      @Result(property = "referenceId", column = "reference_id",
          typeHandler = IntegerArrayTypeHandler.class),
      @Result(property = "environment", column = "environment",
          typeHandler = EnvironmentArrayTypeHandler.class)
  })
  NameUsage findByIdInProject(@Param("projectId") int projectId, @Param("id") int id);

  // The same rows as findByIdInProject, for many ids, in no particular order.
  @Select("""
      SELECT nu.*, ti.extinct, ti.environment,
             ti.temporal_range_start, ti.temporal_range_end
      FROM name_usage nu
      LEFT JOIN taxon_info ti ON ti.project_id = nu.project_id AND ti.usage_id = nu.id
      WHERE nu.project_id = #{projectId}
        AND nu.id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> findByIds(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  // Scientific name of a single usage, or null if it doesn't exist in this project. Used by
  // discussion.DiscussionMentionService to resolve #nameID mentions to a label and to gate
  // reverse-links to existing usages only.
  @Select("SELECT scientific_name FROM name_usage WHERE project_id = #{projectId} AND id = #{id}")
  String findScientificName(@Param("projectId") int projectId, @Param("id") int id);

  // Count a usage's direct children that have the given status -- used to guard the accepted
  // backbone (a taxon can't become unassessed while it still has accepted children).
  @Select("SELECT count(*) FROM name_usage WHERE project_id = #{projectId}"
      + " AND parent_id = #{parentId} AND status = #{status}")
  int countChildrenWithStatus(@Param("projectId") int projectId, @Param("parentId") int parentId,
      @Param("status") String status);

  // The ids of a usage's direct children with the given status -- bulkChangeStatus' variant of the
  // guard above, which lets accepted children through when they are changed in the same batch.
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId}"
      + " AND parent_id = #{parentId} AND status = #{status} ORDER BY id")
  List<Integer> findChildIdsWithStatus(@Param("projectId") int projectId,
      @Param("parentId") int parentId, @Param("status") String status);

  // The direct child of a taxon that has this identifier, e.g. "col:6W3C4"; the oldest if several do.
  @Select("""
      SELECT * FROM name_usage
      WHERE project_id = #{projectId} AND parent_id = #{parentId} AND #{identifier} = ANY(alternative_id)
      ORDER BY id LIMIT 1
      """)
  @ResultMap("nameUsageResult")
  NameUsage findChildByIdentifier(@Param("projectId") int projectId, @Param("parentId") int parentId,
      @Param("identifier") String identifier);

  // Every name of a project in full, by id. For small projects only, see streamByProject.
  @Select("""
      SELECT nu.*, ti.extinct, ti.environment,
             ti.temporal_range_start, ti.temporal_range_end
      FROM name_usage nu
      LEFT JOIN taxon_info ti ON ti.project_id = nu.project_id AND ti.usage_id = nu.id
      WHERE nu.project_id = #{projectId}
      ORDER BY nu.id
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> findAllByProject(@Param("projectId") int projectId);

  // The same, read as it is needed instead of all at once. To be used within a transaction.
  @Select("""
      SELECT nu.*, ti.extinct, ti.environment,
             ti.temporal_range_start, ti.temporal_range_end
      FROM name_usage nu
      LEFT JOIN taxon_info ti ON ti.project_id = nu.project_id AND ti.usage_id = nu.id
      WHERE nu.project_id = #{projectId}
      ORDER BY nu.id
      """)
  @Options(fetchSize = 1000)
  @ResultMap("nameUsageResult")
  Cursor<NameUsage> streamByProject(@Param("projectId") int projectId);

  // The names with these ids, by id. In parts, so that a long list makes no huge result.
  default Map<Integer, NameUsage> findMap(int projectId, Collection<Integer> ids) {
    List<Integer> all = List.copyOf(ids);
    Map<Integer, NameUsage> found = new HashMap<>();
    for (int from = 0; from < all.size(); from += 1000) {
      findByIds(projectId, all.subList(from, Math.min(from + 1000, all.size())))
          .forEach(u -> found.put(u.getId(), u));
    }
    return found;
  }

  // Every name with a parent, and that parent.
  @Select("SELECT id, parent_id FROM name_usage WHERE project_id = #{projectId} AND parent_id IS NOT NULL")
  List<ParentLink> findParentLinks(@Param("projectId") int projectId);

  record ParentLink(Integer id, Integer parentId) {}

  // Only id and status of every usage: what MergeService needs to compare the statuses of matched
  // names, without loading both projects in full.
  @Select("SELECT id, status FROM name_usage WHERE project_id = #{projectId}")
  List<IdStatus> findStatuses(@Param("projectId") int projectId);

  // The filters of the Names page: q, rank and status, each optional. q finds
  //  - names that start with it, and nothing else as long as it is only one or two letters,
  //  - names with a word that starts with it, so "leo" finds Panthera leo,
  //  - from five letters on also names spelled similarly (pg_trgm).
  // rank and status are compared with their stored form, which the caller has to bring them into.
  String SEARCH_FILTER = """
      <bind name="qLike" value="@org.catalogueoflife.editor.name.SearchTerms@prefixLike(q)"/>
      <bind name="qLetters" value="q == null ? 0 : q.trim().length()"/>
      <if test="q != null">AND (lower(nu.scientific_name) LIKE lower(#{qLike})
        <if test="qLetters &gt; 2">OR nu.scientific_name ILIKE '% ' || #{qLike}</if>
        <if test="qLetters &gt; 4">OR nu.scientific_name % #{q}</if>)</if>
      <if test="rank != null">AND nu.rank = #{rank}</if>
      <if test="status != null">AND nu.status = #{status}</if>
      """;

  // The best match first, else by name. The id makes the order of equal names the same on each page.
  String SEARCH_ORDER = """
      ORDER BY
      <if test="qLetters &gt; 2">lower(nu.scientific_name) LIKE lower(#{qLike}) DESC,
        nu.scientific_name ILIKE '% ' || #{qLike} DESC,
        similarity(nu.scientific_name, #{q}) DESC,</if>
      nu.scientific_name, nu.id
      """;

  @Select("""
      <script>
      SELECT nu.*, ti.extinct, ti.environment,
             ti.temporal_range_start, ti.temporal_range_end
      FROM name_usage nu
      LEFT JOIN taxon_info ti ON ti.project_id = nu.project_id AND ti.usage_id = nu.id
      WHERE nu.project_id = #{projectId}
      """ + SEARCH_FILTER + SEARCH_ORDER + """
      LIMIT #{limit} OFFSET #{offset}
      </script>
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> searchItems(@Param("projectId") int projectId, @Param("q") String q,
      @Param("rank") String rank, @Param("status") String status,
      @Param("limit") int limit, @Param("offset") int offset);

  // All matches of searchItems, with the columns of the table only. To be read within a transaction.
  @Select("""
      <script>
      SELECT nu.id, nu.project_id, nu.scientific_name, nu.authorship, nu.rank, nu.status
      FROM name_usage nu
      WHERE nu.project_id = #{projectId}
      """ + SEARCH_FILTER + SEARCH_ORDER + """
      </script>
      """)
  @Options(fetchSize = 1000)
  @ResultMap("nameUsageResult")
  Cursor<NameUsage> streamSearch(@Param("projectId") int projectId, @Param("q") String q,
      @Param("rank") String rank, @Param("status") String status);

  // How many names searchItems finds in all.
  @Select("""
      <script>
      SELECT COUNT(*) FROM name_usage nu
      WHERE nu.project_id = #{projectId}
      """ + SEARCH_FILTER + """
      </script>
      """)
  long countMatches(@Param("projectId") int projectId, @Param("q") String q,
      @Param("rank") String rank, @Param("status") String status);

  // The ids of all names searchItems finds: the selection behind a "select all matching" bulk status
  // change (NameUsageService.bulkChangeStatus).
  @Select("""
      <script>
      SELECT nu.id FROM name_usage nu
      WHERE nu.project_id = #{projectId}
      """ + SEARCH_FILTER + """
      ORDER BY nu.id
      </script>
      """)
  List<Integer> searchIds(@Param("projectId") int projectId, @Param("q") String q,
      @Param("rank") String rank, @Param("status") String status);

  // Every usage with only what matching names and walking the tree need, which is a fraction of
  // findAllByProject's rows.
  @Select("""
      SELECT id, project_id, alternative_id, parent_id, status, scientific_name, authorship, rank,
             uninomial, genus, infrageneric_epithet, specific_epithet, infraspecific_epithet,
             cultivar_epithet, notho, combination_authorship, combination_ex_authorship,
             combination_authorship_year, basionym_authorship, basionym_ex_authorship,
             basionym_authorship_year
      FROM name_usage
      WHERE project_id = #{projectId}
      ORDER BY id
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> findNames(@Param("projectId") int projectId);

  @Delete("DELETE FROM name_usage WHERE project_id = #{projectId} AND id = #{id}")
  int delete(@Param("projectId") int projectId, @Param("id") int id);

  // All usage ids in a project, in id order.
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId} ORDER BY id")
  List<Integer> findIdsByProject(@Param("projectId") int projectId);

  // Same query as findIdsByProject, kept as its own named entry point for col/ColMatchJobService.
  // runSync (the bulk COL-match job's per-usage loop) so the two call sites -- revalidation vs.
  // COL-matching -- can evolve independently (e.g. a later col-match pass excluding bare/unranked
  // names) without one accidentally changing the other's scope.
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId} ORDER BY id")
  List<Integer> findAllIds(@Param("projectId") int projectId);

  // Every usage in the project citing a given reference as its published_in -- when the reference
  // changes, these are the usages whose year_vs_reference finding may now read differently
  // (ReferenceService publishes one ValidationEvent per id this returns; see
  // ReferenceService.update).
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId} AND published_in_reference_id = #{refId}")
  List<Integer> findIdsByPublishedInReference(@Param("projectId") int projectId, @Param("refId") int refId);

  // Every usage in the project whose taxonomic reference_id[] contains a given reference id --
  // reference_id has NO array FK (see V3__name_core.sql's comment), so unlike
  // published_in_reference_id above there is no DB-level ON DELETE SET NULL to lean on; this is
  // ReferenceService.delete's read side for finding both the array-cleanup targets AND the usages
  // that need a ValidationEvent republished. `@>` rather than `= ANY(...)`, because only the former
  // can use the GIN index on reference_id.
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId} AND reference_id @> ARRAY[#{referenceId}]::integer[]")
  List<Integer> findUsageIdsCitingReference(@Param("projectId") int projectId,
      @Param("referenceId") int referenceId);

  // The same usages with their reference_id[]; every other field is left out.
  @Select("SELECT project_id, id, reference_id FROM name_usage"
      + " WHERE project_id = #{projectId} AND reference_id @> ARRAY[#{referenceId}]::integer[]")
  @ResultMap("nameUsageResult")
  List<NameUsage> findReferenceIdsCiting(@Param("projectId") int projectId,
      @Param("referenceId") int referenceId);

  // Strips a deleted reference's id out of every citing usage's reference_id[] (ReferenceService.
  // delete's write side, the array-column counterpart of the published_in_reference_id FK's ON
  // DELETE SET NULL). Deliberately does NOT bump version: this is maintenance cleanup after a
  // reference the usage cited is gone, not an edit the usage's own optimistic lock should guard --
  // bumping version here would surprise a concurrent, unrelated edit of the same usage with a
  // spurious 409 CAS failure (mirrors the FK SET NULL path, which also doesn't touch version).
  @Update("""
      UPDATE name_usage SET reference_id = array_remove(reference_id, #{referenceId}),
          modified_by = #{modifiedBy}, modified = now()
      WHERE project_id = #{projectId} AND reference_id @> ARRAY[#{referenceId}]::integer[]
      """)
  int removeReferenceIdFromAll(@Param("projectId") int projectId, @Param("referenceId") int referenceId,
      @Param("modifiedBy") int modifiedBy);

  // Direct children of a usage (parent_id = id). The tree only ever links accepted->accepted, so
  // these are the accepted children the demote workflow (NameUsageService.demote) must reassign
  // when their parent is turned into a synonym.
  @Select("SELECT id FROM name_usage WHERE project_id = #{projectId} AND parent_id = #{parentId}")
  List<Integer> findChildIds(@Param("projectId") int projectId, @Param("parentId") int parentId);

  // Every id in the subtree rooted at `id` (the focal itself included), following parent_id. Same
  // depth guard as the ancestor CTEs. Drives the SUBTREE delete + reparent-target validation.
  @Select("""
      WITH RECURSIVE sub AS (
        SELECT project_id, id, 0 AS depth FROM name_usage WHERE project_id = #{projectId} AND id = #{id}
        UNION ALL
        SELECT n.project_id, n.id, sub.depth + 1 FROM name_usage n
          JOIN sub ON n.project_id = sub.project_id AND n.parent_id = sub.id
        WHERE sub.depth < 10000
      )
      SELECT id FROM sub
      """)
  List<Integer> findSubtreeIds(@Param("projectId") int projectId, @Param("id") int id);

  @Delete("""
      DELETE FROM name_usage WHERE project_id = #{projectId}
        AND id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      """)
  int deleteByIds(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  // Direct accepted children of a usage, full row (same projection/mapping as findByIdInProject) --
  // bulk-insert's (BulkInsertService, CHILDREN mode) source of existing usages to canonical-key
  // against, so authorship on either side never masks a duplicate (see NameMatcher.canonicalKey).
  // Parent links are only ever accepted->accepted, so this returns the target's accepted children.
  @Select("SELECT * FROM name_usage WHERE project_id = #{projectId} AND parent_id = #{parentId}")
  @ResultMap("nameUsageResult")
  List<NameUsage> findChildrenByParent(@Param("projectId") int projectId,
      @Param("parentId") int parentId);

  // ACCEPTED usages with exactly this name and rank (rank compared case-insensitively) -- the
  // Compare-with-CLB classification wiring's "does this higher taxon already exist?" lookup.
  @Select("""
      SELECT * FROM name_usage
      WHERE project_id = #{projectId} AND scientific_name = #{scientificName}
        AND lower(rank) = lower(#{rank}) AND status = 'ACCEPTED'
      ORDER BY id
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> findAcceptedByNameAndRank(@Param("projectId") int projectId,
      @Param("scientificName") String scientificName, @Param("rank") String rank);

  // Every usage (any status) with exactly this scientific name -- resolving the related name of a
  // name relation copied from CLB.
  @Select("SELECT * FROM name_usage WHERE project_id = #{projectId} AND scientific_name = #{scientificName} ORDER BY id")
  @ResultMap("nameUsageResult")
  List<NameUsage> findByScientificName(@Param("projectId") int projectId,
      @Param("scientificName") String scientificName);

  // Every synonym of an accepted usage, full row (same projection/mapping as findByIdInProject) --
  // bulk-insert's (BulkInsertService, SYNONYMS mode) source of existing usages to canonical-key
  // against, mirroring findChildrenByParent above for the CHILDREN-mode case.
  @Select("""
      SELECT nu.* FROM name_usage nu JOIN synonym_accepted sa ON sa.synonym_id = nu.id
      WHERE sa.project_id = #{projectId} AND sa.accepted_id = #{acceptedId}
        AND nu.project_id = #{projectId}
      """)
  @ResultMap("nameUsageResult")
  List<NameUsage> findSynonymsOfAccepted(@Param("projectId") int projectId,
      @Param("acceptedId") int acceptedId);

  // Per-tab record counts for one usage in a single round trip (the TaxonDetail tab labels). Each
  // subquery mirrors the WHERE of the list its tab shows: synonyms = synonym_accepted rows pointing
  // at it (incl. misapplied), relations = those it owns (usage_id), issues = all statuses (IssueList).
  @Select("""
      SELECT
        (SELECT count(*) FROM name_usage WHERE project_id = #{projectId} AND parent_id = #{id}) AS children,
        (SELECT count(*) FROM synonym_accepted WHERE project_id = #{projectId} AND accepted_id = #{id}) AS synonyms,
        (SELECT count(*) FROM name_relation WHERE project_id = #{projectId} AND usage_id = #{id}) AS name_relations,
        (SELECT count(*) FROM type_material WHERE project_id = #{projectId} AND usage_id = #{id}) AS type_material,
        (SELECT count(*) FROM vernacular WHERE project_id = #{projectId} AND usage_id = #{id}) AS vernaculars,
        (SELECT count(*) FROM distribution WHERE project_id = #{projectId} AND usage_id = #{id}) AS distributions,
        (SELECT count(*) FROM media WHERE project_id = #{projectId} AND usage_id = #{id}) AS media,
        (SELECT count(*) FROM estimate WHERE project_id = #{projectId} AND usage_id = #{id}) AS estimates,
        (SELECT count(*) FROM property WHERE project_id = #{projectId} AND usage_id = #{id}) AS properties,
        (SELECT count(*) FROM issue WHERE project_id = #{projectId} AND entity_type = 'name_usage'
           AND entity_id = #{id}) AS issues,
        (SELECT count(*) FROM discussion_usage WHERE project_id = #{projectId} AND usage_id = #{id}) AS discussions
      """)
  UsageCounts countTabRecords(@Param("projectId") int projectId, @Param("id") int id);

  // The id (not name) of the nearest STRICT genus ancestor -- for an accepted name, the genus usage
  // it sits under in the tree, which its genus_id should equal (see AcceptedGenusLinkRule and the
  // "Link genera" batch's accepted-name resolution). Null when there is none. Same cycle guard.
  @Select("""
      WITH RECURSIVE anc AS (
        SELECT project_id, id, parent_id, rank, 0 AS depth
        FROM name_usage WHERE project_id = #{projectId} AND id = #{id}
        UNION ALL
        SELECT n.project_id, n.id, n.parent_id, n.rank, anc.depth + 1
        FROM name_usage n JOIN anc ON n.project_id = anc.project_id AND n.id = anc.parent_id
        WHERE anc.depth < 10000
      )
      SELECT id FROM anc WHERE depth > 0 AND rank = 'genus' ORDER BY depth LIMIT 1
      """)
  Integer findAncestorGenusId(@Param("projectId") int projectId, @Param("id") int id);

  // Grammatical gender of a bi/trinomial's NOMENCLATURAL genus -- the gender its epithets must agree
  // with -- looked up by the genus token in the name (not the classification ancestor: the two
  // coincide for an accepted name but diverge for a synonym, whose own genus usually differs from the
  // accepted hierarchy it hangs under). Finds a rank=genus usage named `genus` that carries a gender,
  // preferring an accepted one; null when no such genus usage exists (e.g. a synonym whose old
  // combination's genus isn't in this project). Read-only display on the name form
  // (NameUsageResponse.genusGender). uninomial is the parsed bare genus name (no authorship), so it's
  // the reliable match; scientific_name is a fallback for a genus whose uninomial didn't parse.
  @Select("""
      SELECT gender FROM name_usage
      WHERE project_id = #{projectId} AND rank = 'genus' AND gender IS NOT NULL
        AND (uninomial = #{genus} OR scientific_name = #{genus})
      ORDER BY (status = 'ACCEPTED') DESC, id
      LIMIT 1
      """)
  String findGenusGenderByName(@Param("projectId") int projectId, @Param("genus") String genus);

  // Full higher classification of a usage: every STRICT ancestor (depth > 0, self excluded),
  // root-first (ORDER BY depth DESC), skipping unranked ancestors -- fed to the COL name matcher
  // as higher-classification query params (see Task 4 / the bulk-match plan). Same
  // `anc.depth < 10000` cycle guard as the other ancestor CTEs in this file (and
  // TreeMapper.findPath): a defensive statement-timeout/DoS bound in case a cycle ever slips past
  // the write-time guards (TreeMapper.isDescendant) -- it does not change behavior for any valid
  // (acyclic) tree.
  @Select("""
      WITH RECURSIVE anc AS (
        SELECT parent_id, rank, scientific_name, 0 AS depth
          FROM name_usage WHERE project_id = #{projectId} AND id = #{usageId}
        UNION ALL
        SELECT p.parent_id, p.rank, p.scientific_name, anc.depth + 1
          FROM name_usage p JOIN anc ON p.project_id = #{projectId} AND p.id = anc.parent_id
        WHERE anc.depth < 10000
      )
      SELECT rank, scientific_name AS name FROM anc
      WHERE depth > 0 AND rank IS NOT NULL
      ORDER BY depth DESC
      """)
  List<RankName> findClassification(@Param("projectId") int projectId, @Param("usageId") int usageId);

  // Bulk reparent every direct child of oldParentId onto newParentId (which may be null = root).
  // Used by demote: a server-orchestrated move of a whole child set under the project advisory lock,
  // so unlike the single-node reparent it carries no per-child optimistic version -- it still bumps
  // version/modified so any client holding a stale child conflicts on its next own write.
  @Update("""
      UPDATE name_usage
      SET parent_id = #{newParentId}, version = version + 1, modified = now(), modified_by = #{modifiedBy}
      WHERE project_id = #{projectId} AND parent_id = #{oldParentId}
      """)
  int reparentChildren(@Param("projectId") int projectId, @Param("oldParentId") int oldParentId,
      @Param("newParentId") Integer newParentId, @Param("modifiedBy") int modifiedBy);

  // Set just the status of a usage (+ bump version/modified). Used by demote's synonymsTo=unassessed
  // branch to detach a now-orphaned synonym; the status value is the Status enum's name().
  @Update("""
      UPDATE name_usage
      SET status = #{status}, version = version + 1, modified = now(), modified_by = #{modifiedBy}
      WHERE project_id = #{projectId} AND id = #{id}
      """)
  int setStatus(@Param("projectId") int projectId, @Param("id") int id,
      @Param("status") String status, @Param("modifiedBy") int modifiedBy);

  @Update("""
      UPDATE name_usage
      SET alternative_id = #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
          parent_id = #{parentId}, genus_id = #{genusId}, ordinal = #{ordinal},
          status = #{status}, name_phrase = #{namePhrase},
          reference_id = #{referenceId,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler},
          scientific_name = #{scientificName}, authorship = #{authorship}, rank = #{rank},
          uninomial = #{uninomial}, genus = #{genus}, infrageneric_epithet = #{infragenericEpithet},
          specific_epithet = #{specificEpithet}, infraspecific_epithet = #{infraspecificEpithet},
          cultivar_epithet = #{cultivarEpithet}, notho = #{notho},
          combination_authorship = #{combinationAuthorship},
          combination_ex_authorship = #{combinationExAuthorship},
          combination_authorship_year = #{combinationAuthorshipYear},
          basionym_authorship = #{basionymAuthorship},
          basionym_ex_authorship = #{basionymExAuthorship},
          basionym_authorship_year = #{basionymAuthorshipYear},
          sanctioning_author = #{sanctioningAuthor}, nom_status = #{nomStatus},
          published_in_reference_id = #{publishedInReferenceId}, published_in_year = #{publishedInYear},
          published_in_page = #{publishedInPage}, published_in_page_link = #{publishedInPageLink},
          gender = #{gender}, gender_agreement = #{genderAgreement}, etymology = #{etymology},
          name_type = #{nameType}, parse_state = #{parseState}, remarks = #{remarks},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int update(NameUsage u);

  // Narrow CAS write of just alternative_id (PUT /usages/{id}/identifiers): the "match to COL"
  // write path stores col:<id> here (see NameUsageService.mergeColId) without touching any of the
  // name/nomenclatural fields the full update() above rewrites. Bumps version/modified like every
  // other name_usage write; 0 rows updated -> caller treats as a stale-version 409.
  @Update("""
      UPDATE name_usage SET alternative_id = #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int updateAlternativeId(@Param("projectId") int projectId, @Param("id") int id,
      @Param("alternativeId") List<String> alternativeId,
      @Param("modifiedBy") int modifiedBy, @Param("version") Integer version);

  // Narrow CAS write of just reference_id (PUT /usages/{id}/references and the web-reference
  // append, see NameUsageService.setReferences/addWebReference): the References tab's write
  // path, kept separate from update() so editing a usage's taxonomic references doesn't require
  // touching (or re-parsing) any of its name/nomenclatural fields. Same INTEGER[] binding as
  // insert()/update() above. Bumps version/modified like every other name_usage write; 0 rows
  // updated -> caller treats as a stale-version 409.
  @Update("""
      UPDATE name_usage SET reference_id = #{referenceIds,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int updateReferenceIds(@Param("projectId") int projectId, @Param("id") int id,
      @Param("referenceIds") List<Integer> referenceIds,
      @Param("modifiedBy") int modifiedBy, @Param("version") Integer version);

  // Genus usages whose name equals a binomial's genus token, each with whether it's accepted -- the
  // raw input to NameUsageService.resolveGenusId, which picks the single match / the single accepted
  // one / null (ambiguous). uninomial is the parsed bare genus name; scientific_name is a fallback.
  @Select("""
      SELECT id, (status = 'ACCEPTED') AS accepted FROM name_usage
      WHERE project_id = #{projectId} AND rank = 'genus'
        AND (uninomial = #{genus} OR scientific_name = #{genus})
      """)
  List<GenusMatch> findGenusMatches(@Param("projectId") int projectId, @Param("genus") String genus);

  record GenusMatch(int id, boolean accepted) {}

  // The linked genus usage's name + gender (for NameUsageResponse.genusName + the authoritative gender
  // derivation, and RuleContext.linkedGenusName). name is uninomial or, if unparsed, scientific_name.
  @Select("""
      SELECT coalesce(uninomial, scientific_name) AS name, gender FROM name_usage
      WHERE project_id = #{projectId} AND id = #{id}
      """)
  LinkedGenus findLinkedGenus(@Param("projectId") int projectId, @Param("id") int id);

  record LinkedGenus(String name, String gender) {}

  // Every binomial with a genus token but no genus_id yet -- the fill-missing-only input to the
  // project-wide "Link genera" batch (LinkGeneraService). Already-linked usages are excluded, so the
  // batch never overrides an existing (manual or prior) link.
  @Select("""
      SELECT id, genus, status FROM name_usage
      WHERE project_id = #{projectId} AND genus_id IS NULL AND genus IS NOT NULL AND genus <> ''
      """)
  List<UnlinkedBinomial> findUnlinkedBinomials(@Param("projectId") int projectId);

  record UnlinkedBinomial(int id, String genus, String status) {}

  // Narrow CAS write of just genus_id (PUT /usages/{id}/genus and the "Link genera" batch): sets or
  // clears (genusId null) a usage's nomenclatural-genus link without touching any name field. Bumps
  // version/modified like every other name_usage write; 0 rows -> stale-version 409 (the batch passes
  // the freshly-read version so it never conflicts with itself).
  @Update("""
      UPDATE name_usage SET genus_id = #{genusId}, modified = now(), modified_by = #{modifiedBy},
          version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int updateGenusId(@Param("projectId") int projectId, @Param("id") int id,
      @Param("genusId") Integer genusId, @Param("modifiedBy") int modifiedBy,
      @Param("version") Integer version);

  // The current version of a usage, for the batch's per-row CAS write (it reads then writes without a
  // client-supplied version). null if the usage is gone.
  @Select("SELECT version FROM name_usage WHERE project_id = #{projectId} AND id = #{id}")
  Integer findVersion(@Param("projectId") int projectId, @Param("id") int id);

  // Version-guarded bump of just version/modified, touching no other name_usage column -- the CAS
  // half of NameUsageService.updateTaxonInfo (the taxon_info fields live in a separate table, so
  // unlike updateReferenceIds/updateAlternativeId the payload can't ride along on a name_usage
  // update). 0 rows updated -> caller treats as a stale-version 409, same as the other narrow writers.
  @Update("""
      UPDATE name_usage SET modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int touchVersion(@Param("projectId") int projectId, @Param("id") int id,
      @Param("modifiedBy") int modifiedBy, @Param("version") Integer version);
}
