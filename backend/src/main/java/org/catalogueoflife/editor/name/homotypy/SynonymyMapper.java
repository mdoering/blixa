package org.catalogueoflife.editor.name.homotypy;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SynonymyMapper {

  // Every usage transitively homotypically related to #{usageId} via name_relation edges of a
  // homotypic type (walked in BOTH directions, type normalized case/_/-). Depth-guarded; excludes
  // the seed usage itself. Blixa datasets are small so depth 100 is ample.
  @Select("""
      <script>
      WITH RECURSIVE closure(uid, depth) AS (
        SELECT #{usageId}, 0
        UNION
        SELECT CASE WHEN nr.usage_id = c.uid THEN nr.related_usage_id ELSE nr.usage_id END, c.depth + 1
        FROM closure c
        JOIN name_relation nr ON nr.project_id = #{projectId}
          AND lower(regexp_replace(btrim(nr.type), '[_-]', ' ', 'g')) IN
            <foreach item="t" collection="types" open="(" separator="," close=")">#{t}</foreach>
          AND (nr.usage_id = c.uid OR nr.related_usage_id = c.uid)
        WHERE c.depth &lt; 100
      )
      SELECT DISTINCT uid FROM closure WHERE uid IS NOT NULL AND uid &lt;&gt; #{usageId}
      </script>
      """)
  // `types` are the normalized homotypic labels (RelTypes.HOMOTYPIC_LABELS); must be non-empty.
  List<Integer> homotypicClosure(@Param("projectId") int projectId, @Param("usageId") int usageId,
      @Param("types") List<String> types);

  // Every pair of names of the project related by one of these types, for working out the homotypic
  // groups of many names at once.
  @Select("""
      SELECT usage_id, related_usage_id FROM name_relation
      WHERE project_id = #{projectId} AND related_usage_id IS NOT NULL
        AND lower(regexp_replace(btrim(type), '[_-]', ' ', 'g'))
          = ANY(#{types,typeHandler=org.catalogueoflife.editor.name.StringArrayTypeHandler})
      """)
  List<HomotypicLink> findHomotypicLinks(@Param("projectId") int projectId,
      @Param("types") List<String> types);

  record HomotypicLink(Integer usageId, Integer relatedUsageId) {}
}
