package org.catalogueoflife.editor.validation;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.gbif.nameparser.api.NomCode;

// What the validation rules need to know about the surroundings of a number of names, one query for
// all of them each. See RuleContextLoader.
@Mapper
public interface RuleContextMapper {

  @Select("SELECT nom_code FROM project WHERE id = #{projectId}")
  NomCode findNomCode(@Param("projectId") int projectId);

  // The given names and everything above them, each once. UNION instead of UNION ALL also ends the walk
  // should there ever be a ring of parents.
  @Select("""
      WITH RECURSIVE up AS (
        SELECT id, parent_id, rank, scientific_name, specific_epithet, published_in_year
        FROM name_usage
        WHERE project_id = #{projectId}
          AND id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
        UNION
        SELECT n.id, n.parent_id, n.rank, n.scientific_name, n.specific_epithet, n.published_in_year
        FROM up JOIN name_usage n ON n.project_id = #{projectId} AND n.id = up.parent_id
      )
      SELECT id, parent_id, rank, scientific_name, specific_epithet, published_in_year FROM up
      """)
  List<Ancestor> findWithAncestors(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  record Ancestor(Integer id, Integer parentId, String rank, String scientificName,
      String specificEpithet, Integer publishedInYear) {}

  // How often each combination of name and authorship is used in the project, if more than once.
  @Select("""
      SELECT scientific_name, authorship, count(*) AS uses
      FROM name_usage
      WHERE project_id = #{projectId}
        AND scientific_name = ANY(#{names,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler})
      GROUP BY scientific_name, authorship
      HAVING count(*) > 1
      """)
  List<Repeated> findRepeatedNames(@Param("projectId") int projectId, @Param("names") List<String> names);

  record Repeated(String scientificName, String authorship, Long uses) {}

  // The accepted names of synonyms: how many, how many of them are not accepted (a chain), and whether
  // one has another rank. A rank missing on either side is no difference.
  @Select("""
      SELECT sa.synonym_id AS id, count(*) AS targets,
             count(*) FILTER (WHERE a.status <> 'ACCEPTED') AS not_accepted,
             coalesce(bool_or(s.rank <> a.rank), false) AS rank_differs
      FROM synonym_accepted sa
        JOIN name_usage s ON s.project_id = sa.project_id AND s.id = sa.synonym_id
        JOIN name_usage a ON a.project_id = sa.project_id AND a.id = sa.accepted_id
      WHERE sa.project_id = #{projectId}
        AND sa.synonym_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY sa.synonym_id
      """)
  List<Targets> findSynonymTargets(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  record Targets(Integer id, Long targets, Long notAccepted, Boolean rankDiffers) {}

  // The kinds of records a name has twice: the same area, name and language, url, estimate, or
  // property. coalesce() makes two empty values equal.
  @Select("""
      SELECT DISTINCT usage_id AS id, 'distribution' AS type FROM distribution
      WHERE project_id = #{projectId}
        AND usage_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY usage_id, coalesce(area_id,''), coalesce(gazetteer,''), coalesce(area,'')
      HAVING count(*) > 1
      UNION ALL
      SELECT DISTINCT usage_id, 'vernacular' FROM vernacular
      WHERE project_id = #{projectId}
        AND usage_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY usage_id, coalesce(name,''), coalesce(language,'')
      HAVING count(*) > 1
      UNION ALL
      SELECT DISTINCT usage_id, 'media' FROM media
      WHERE project_id = #{projectId}
        AND usage_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY usage_id, coalesce(url,'')
      HAVING count(*) > 1
      UNION ALL
      SELECT DISTINCT usage_id, 'estimate' FROM estimate
      WHERE project_id = #{projectId}
        AND usage_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY usage_id, coalesce(estimate,-1), coalesce(type,'')
      HAVING count(*) > 1
      UNION ALL
      SELECT DISTINCT usage_id, 'property' FROM property
      WHERE project_id = #{projectId}
        AND usage_id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      GROUP BY usage_id, coalesce(property,''), coalesce(value,'')
      HAVING count(*) > 1
      """)
  List<RepeatedRecords> findRepeatedRecords(@Param("projectId") int projectId,
      @Param("ids") List<Integer> ids);

  record RepeatedRecords(Integer id, String type) {}

  // The names of genera, as names below them spell it.
  @Select("""
      SELECT id, coalesce(uninomial, scientific_name) AS name FROM name_usage
      WHERE project_id = #{projectId}
        AND id = ANY(#{ids,typeHandler=org.catalogueoflife.editor.name.IntegerArrayTypeHandler})
      """)
  List<Genus> findGenera(@Param("projectId") int projectId, @Param("ids") List<Integer> ids);

  record Genus(Integer id, String name) {}
}
