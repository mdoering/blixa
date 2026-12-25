package org.catalogueoflife.editor.name;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.catalogueoflife.editor.name.dto.ContainerTitleFacet;

@Mapper
public interface ReferenceMapper {

  // id is app-allocated (see IdSeqMapper) and set on `r` before calling insert -- the compound
  // (project_id, id) primary key means there is no DB identity/generated key to read back.
  // version and modified are left out of the insert column list so the DB defaults
  // (0 / now()) apply -- setting them explicitly to a null POJO value would insert
  // an explicit NULL and violate the NOT NULL constraint instead of using the default.
  @Insert("""
      INSERT INTO reference (project_id, id, alternative_id, citation, citation_manual, type, author,
                              editor, title, title_short, container_title, container_title_short, issued,
                              volume, issue, page, publisher, doi, isbn, issn, link, accessed, remarks,
                              bhl_item_id, pdf, modified_by)
      VALUES (#{projectId}, #{id}, #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
              #{citation}, #{citationManual}, #{type},
              #{author,typeHandler=org.catalogueoflife.editor.name.CslNameListTypeHandler},
              #{editor,typeHandler=org.catalogueoflife.editor.name.CslNameListTypeHandler},
              #{title}, #{titleShort}, #{containerTitle}, #{containerTitleShort}, #{issued},
              #{volume}, #{issue}, #{page}, #{publisher}, #{doi}, #{isbn}, #{issn}, #{link},
              #{accessed}, #{remarks}, #{bhlItemId}, #{pdf}, #{modifiedBy})
      """)
  void insert(Reference r);

  @Select("SELECT * FROM reference WHERE project_id = #{projectId} AND id = #{id}")
  @Results(id = "referenceResult", value = {
      @Result(property = "id", column = "id", id = true),
      @Result(property = "projectId", column = "project_id", id = true),
      @Result(property = "alternativeId", column = "alternative_id",
          typeHandler = StringArrayTypeHandler.class),
      @Result(property = "author", column = "author", typeHandler = CslNameListTypeHandler.class),
      @Result(property = "editor", column = "editor", typeHandler = CslNameListTypeHandler.class)
  })
  Reference findByIdInProject(@Param("projectId") int projectId, @Param("id") int id);

  @Select("""
      SELECT * FROM reference
      WHERE project_id = #{projectId}
        AND id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      """)
  @ResultMap("referenceResult")
  List<Reference> findByIds(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  // The references with any of these identifiers, e.g. "col:1234", the oldest first.
  @Select("""
      SELECT * FROM reference
      WHERE project_id = #{projectId}
        AND alternative_id && #{identifiers,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler}
      ORDER BY id
      """)
  @ResultMap("referenceResult")
  List<Reference> findByIdentifiers(@Param("projectId") int projectId,
      @Param("identifiers") List<String> identifiers);

  @Select("SELECT id FROM reference WHERE project_id = #{projectId} ORDER BY id")
  List<Integer> findIds(@Param("projectId") int projectId);

  // Which of the given reference ids actually exist in this project -- ValidationService uses this
  // to detect a usage's dangling taxonomic reference_id[] entries (DanglingReferenceRule). Callers
  // must guard against an empty `ids` list (an empty IN (...) is a SQL error).
  @Select({"<script>",
      "SELECT id FROM reference WHERE project_id = #{projectId} AND id IN",
      "<foreach item='rid' collection='ids' open='(' separator=',' close=')'>#{rid}</foreach>",
      "</script>"})
  List<Integer> existingIds(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  // Every record of a name (distribution, type material, ...) that cites this reference.
  @Select("""
      SELECT 'vernacular' AS entity, id FROM vernacular WHERE project_id = #{projectId} AND reference_id = #{refId}
      UNION ALL
      SELECT 'distribution', id FROM distribution WHERE project_id = #{projectId} AND reference_id = #{refId}
      UNION ALL
      SELECT 'estimate', id FROM estimate WHERE project_id = #{projectId} AND reference_id = #{refId}
      UNION ALL
      SELECT 'property', id FROM property WHERE project_id = #{projectId} AND reference_id = #{refId}
      UNION ALL
      SELECT 'type_material', id FROM type_material WHERE project_id = #{projectId} AND reference_id = #{refId}
      UNION ALL
      SELECT 'name_relation', id FROM name_relation WHERE project_id = #{projectId} AND reference_id = #{refId}
      """)
  List<ReferenceLinks.Citing> findRecordsCiting(@Param("projectId") int projectId, @Param("refId") int refId);

  // Unpaginated: all of a project's references in one go, ORDER BY id -- for the ColDP export
  // (ReferenceColdpWriter), which needs every row rather than a UI page. Don't reuse
  // findByProject/LIMIT for this: a project with more references than any reasonable page size
  // would silently truncate the export.
  @Select("SELECT * FROM reference WHERE project_id = #{projectId} ORDER BY id")
  @ResultMap("referenceResult")
  List<Reference> findAllByProject(@Param("projectId") int projectId);

  // Paged reference listing with optional full-text citation search and an optional year range.
  // Backs both the bare list (all filters null -> every reference, id order) and the search box.
  //  * q: native pg full-text over the citation (websearch_to_tsquery, 'simple' config) -- matches
  //    whole words anywhere in the citation, ranked by ts_rank -- or every word of q as a word
  //    prefix (SearchTerms.prefixTsQuery), so a picker finds "Johnson" while typing "Johns". Replaces the old trigram `%`, which
  //    returned nothing for ordinary queries (a short term's similarity to a long citation is below
  //    the pg_trgm threshold). See V26__reference_citation_fts.sql.
  //  * yearFrom/yearTo: inclusive bounds on the 4-digit year parsed out of the free-text `issued`
  //    (CSL date). A reference whose `issued` has no 4-digit run is excluded once a year bound is
  //    set. Service passes a blank q as null so the <if> drops the full-text predicate entirely.
  @Select("""
      <script>
      SELECT * FROM reference
      WHERE project_id = #{projectId}
      <bind name="qPrefix" value="@org.catalogueoflife.editor.name.SearchTerms@prefixTsQuery(q)"/>
      <if test="q != null and q != ''">
        AND (to_tsvector('simple', coalesce(citation, '')) @@ websearch_to_tsquery('simple', #{q})
        <if test="qPrefix != null">
          OR to_tsvector('simple', coalesce(citation, '')) @@ to_tsquery('simple', #{qPrefix})
        </if>)
      </if>
      <if test="yearFrom != null">
        AND substring(issued from '\\d{4}')::int &gt;= #{yearFrom}
      </if>
      <if test="yearTo != null">
        AND substring(issued from '\\d{4}')::int &lt;= #{yearTo}
      </if>
      <choose>
        <when test="q != null and q != ''">
          ORDER BY ts_rank(to_tsvector('simple', coalesce(citation, '')),
                           websearch_to_tsquery('simple', #{q})) DESC,
          <if test="qPrefix != null">
                   ts_rank(to_tsvector('simple', coalesce(citation, '')),
                           to_tsquery('simple', #{qPrefix})) DESC,
          </if>
                   id
        </when>
        <otherwise>
          ORDER BY id
        </otherwise>
      </choose>
      LIMIT #{limit} OFFSET #{offset}
      </script>
      """)
  @ResultMap("referenceResult")
  List<Reference> search(@Param("projectId") int projectId, @Param("q") String q,
      @Param("yearFrom") Integer yearFrom, @Param("yearTo") Integer yearTo,
      @Param("limit") int limit, @Param("offset") int offset);

  // Total number of references matching search()'s filters (same WHERE, no ORDER/LIMIT/OFFSET) --
  // the list endpoint's row count for accurate paging ("Page N of M", precise last-page detection).
  @Select("""
      <script>
      SELECT count(*) FROM reference
      WHERE project_id = #{projectId}
      <bind name="qPrefix" value="@org.catalogueoflife.editor.name.SearchTerms@prefixTsQuery(q)"/>
      <if test="q != null and q != ''">
        AND (to_tsvector('simple', coalesce(citation, '')) @@ websearch_to_tsquery('simple', #{q})
        <if test="qPrefix != null">
          OR to_tsvector('simple', coalesce(citation, '')) @@ to_tsquery('simple', #{qPrefix})
        </if>)
      </if>
      <if test="yearFrom != null">
        AND substring(issued from '\\d{4}')::int &gt;= #{yearFrom}
      </if>
      <if test="yearTo != null">
        AND substring(issued from '\\d{4}')::int &lt;= #{yearTo}
      </if>
      </script>
      """)
  long searchCount(@Param("projectId") int projectId, @Param("q") String q,
      @Param("yearFrom") Integer yearFrom, @Param("yearTo") Integer yearTo);

  @Delete("DELETE FROM reference WHERE project_id = #{projectId} AND id = #{id}")
  int delete(@Param("projectId") int projectId, @Param("id") int id);

  @Update("""
      UPDATE reference
      SET alternative_id = #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
          citation = #{citation}, citation_manual = #{citationManual}, type = #{type},
          author = #{author,typeHandler=org.catalogueoflife.editor.name.CslNameListTypeHandler},
          editor = #{editor,typeHandler=org.catalogueoflife.editor.name.CslNameListTypeHandler},
          title = #{title}, title_short = #{titleShort}, container_title = #{containerTitle},
          container_title_short = #{containerTitleShort}, issued = #{issued},
          volume = #{volume}, issue = #{issue}, page = #{page}, publisher = #{publisher},
          doi = #{doi}, isbn = #{isbn}, issn = #{issn}, link = #{link}, accessed = #{accessed},
          remarks = #{remarks},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int update(Reference r);

  // Narrow CAS write of just alternative_id -- sibling of NameUsageMapper.updateAlternativeId.
  // MergeApplyService's provenance stamp uses this to add a src:<sourceRefId> CURIE onto a MATCHED
  // reference (via NameUsageService.mergeScopedId) without touching any of its other scalar fields
  // -- mode-based scalar reconciliation of a matched reference is Task 7. 0 rows updated -> caller
  // treats as a stale-version conflict, same convention as every other CAS write in this file.
  @Update("""
      UPDATE reference SET alternative_id = #{alternativeId,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int updateAlternativeId(@Param("projectId") int projectId, @Param("id") int id,
      @Param("alternativeId") List<String> alternativeId,
      @Param("modifiedBy") int modifiedBy, @Param("version") Integer version);

  // Narrow write of just the BHL item link (set or, with null, clear) -- sibling of updateAlternativeId
  // / updatePdf. Owned by the .../bhl-item endpoint so a normal reference edit never clobbers it.
  @Update("""
      UPDATE reference SET bhl_item_id = #{bhlItemId},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id}
      """)
  int setBhlItem(@Param("projectId") int projectId, @Param("id") int id,
      @Param("bhlItemId") Integer bhlItemId, @Param("modifiedBy") int modifiedBy);

  // Narrow CAS write of just pdf -- sibling of updateAlternativeId above. Deliberately never touches
  // `link`: PdfService/ReferenceService.attachPdf/removePdf own the pdf column exclusively, so a
  // hosted PDF never clobbers (or is clobbered by) the reference's own citable link. 0 rows updated
  // -> caller treats as a stale-version conflict, same convention as every other CAS write here.
  @Update("""
      UPDATE reference SET pdf = #{pdf},
          modified = now(), modified_by = #{modifiedBy}, version = version + 1
      WHERE project_id = #{projectId} AND id = #{id} AND version = #{version}
      """)
  int updatePdf(@Param("projectId") int projectId, @Param("id") int id, @Param("pdf") String pdf,
      @Param("modifiedBy") int modifiedBy, @Param("version") Integer version);

  // Distinct container_title values (journal names) with their reference counts, most-cited first --
  // ReconcileJournalsModal's facet, letting an editor spot variant spellings (e.g. "J. Bot." vs
  // "Journal of Botany") worth normalizing via mergeContainerTitle below. Blank/null titles are
  // excluded: they aren't a journal-name variant to reconcile, just an unset field.
  @Select("""
      SELECT container_title AS "value", count(*) AS "count" FROM reference
      WHERE project_id = #{projectId} AND container_title IS NOT NULL AND container_title <> ''
      GROUP BY container_title ORDER BY count(*) DESC, container_title
      """)
  List<ContainerTitleFacet> containerTitleFacet(@Param("projectId") int projectId);

  // Bulk field normalization: rewrites every reference in the project whose container_title is one
  // of `variants` (typically including `canonical` itself, which is a harmless no-op match) to
  // `canonical`. This is maintenance cleanup of a single field across many rows, not a per-row edit
  // -- deliberately no version bump / audit row, same convention as removeReferenceIdFromAll
  // (NameUsageMapper) for the same reason: a concurrent, unrelated edit of one of these references
  // shouldn't see a spurious CAS conflict just because its journal name got normalized underneath it.
  @Update({"<script>",
      "UPDATE reference SET container_title = #{canonical}",
      "WHERE project_id = #{projectId} AND container_title IN",
      "<foreach item='v' collection='variants' open='(' separator=',' close=')'>#{v}</foreach>",
      "</script>"})
  int mergeContainerTitle(@Param("projectId") int projectId, @Param("canonical") String canonical,
      @Param("variants") List<String> variants);

  // Narrow write of just `citation` -- ProjectService.updateMetadata uses this to bulk-regenerate
  // every non-manual reference's citation after a project cslStyle change. Same "bulk maintenance,
  // no version bump / no audit row" convention as mergeContainerTitle above: a citation regenerated
  // because the PROJECT'S style changed is not a per-reference edit a concurrent editor should see
  // as a CAS conflict.
  @Update("UPDATE reference SET citation = #{citation} WHERE project_id = #{projectId} AND id = #{id}")
  void updateCitation(@Param("projectId") int projectId, @Param("id") int id,
      @Param("citation") String citation);
}
