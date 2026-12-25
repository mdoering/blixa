-- The records of a name (vernacular names, distributions, ...) could cite a reference that does not
-- exist: the id was not checked when saving, and deleting a reference left it behind. Links to
-- missing references are cleared -- each one stays readable in the history, without a user -- and
-- foreign keys rule out new ones: deleting a reference now clears the links to it, as
-- name_usage.published_in_reference_id always did. The index keeps such a delete from scanning.
DO $$
DECLARE
  t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['vernacular', 'distribution', 'estimate', 'property', 'type_material', 'name_relation'] LOOP
    EXECUTE format($sql$
      WITH cleared AS (
        UPDATE public.%1$I c SET reference_id = NULL
        FROM public.%1$I old
        WHERE old.project_id = c.project_id AND old.id = c.id AND old.reference_id IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM public.reference r
                          WHERE r.project_id = old.project_id AND r.id = old.reference_id)
        RETURNING old.project_id, old.id, old.reference_id
      )
      INSERT INTO public.change (project_id, entity_type, entity_id, operation, diff)
      SELECT project_id, %1$L, id, 'UPDATE',
             jsonb_build_object('referenceId', jsonb_build_object('from', reference_id, 'to', NULL))
      FROM cleared
      $sql$, t);
    EXECUTE format('CREATE INDEX %I ON public.%I USING btree (project_id, reference_id)
                    WHERE reference_id IS NOT NULL', t || '_reference_idx', t);
    EXECUTE format('ALTER TABLE public.%I ADD CONSTRAINT %I
                    FOREIGN KEY (project_id, reference_id) REFERENCES public.reference(project_id, id)
                    ON DELETE SET NULL (reference_id)', t, t || '_project_id_reference_id_fkey');
  END LOOP;
END $$;
