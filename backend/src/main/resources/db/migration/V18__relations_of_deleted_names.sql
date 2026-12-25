-- Deleting a name left the relations OTHER names have to it, pointing to a name that doesn't exist, which
-- also made an exported archive invalid. They are removed -- each stays readable in the history, without a
-- user -- and from now on they go with the name.
WITH removed AS (
  DELETE FROM public.name_relation nr
  WHERE nr.related_usage_id IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM public.name_usage u
                    WHERE u.project_id = nr.project_id AND u.id = nr.related_usage_id)
  RETURNING nr.*
)
INSERT INTO public.change (project_id, entity_type, entity_id, operation, diff)
SELECT project_id, 'name_relation', id, 'DELETE',
       jsonb_build_object('before', jsonb_strip_nulls(jsonb_build_object('id', id, 'usageId', usage_id,
           'relatedUsageId', related_usage_id, 'type', type, 'referenceId', reference_id, 'page', page,
           'remarks', remarks)))
FROM removed;

ALTER TABLE public.name_relation ADD CONSTRAINT name_relation_project_id_related_usage_id_fkey
    FOREIGN KEY (project_id, related_usage_id) REFERENCES public.name_usage(project_id, id) ON DELETE CASCADE;
