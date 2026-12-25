-- Indexes for projects with many names, two broken foreign keys, and a guard against a name being
-- its own parent.

-- Both columns are ON DELETE SET NULL foreign keys. Without an index, every deleted name or
-- reference scans all names of the project.
CREATE INDEX name_usage_genus_idx ON public.name_usage USING btree (project_id, genus_id)
    WHERE genus_id IS NOT NULL;
CREATE INDEX name_usage_published_in_idx ON public.name_usage USING btree (project_id, published_in_reference_id)
    WHERE published_in_reference_id IS NOT NULL;
-- Sort order of the names list, exact-name lookups, and the duplicate-name rule.
CREATE INDEX name_usage_sciname_idx ON public.name_usage USING btree (project_id, scientific_name);
-- Genus lookup by name.
CREATE INDEX name_usage_genus_name_idx ON public.name_usage USING btree (project_id, uninomial)
    WHERE rank = 'genus';
-- Tree roots. Synonyms have no parent either, so parent_id alone does not single them out.
CREATE INDEX name_usage_roots_idx ON public.name_usage USING btree (project_id, status)
    WHERE parent_id IS NULL;
-- Names citing a reference (reference_id @> ARRAY[x]; `x = ANY(reference_id)` can not use it).
CREATE INDEX name_usage_reference_ids_idx ON public.name_usage USING gin (reference_id);
-- A user's latest changes (dashboard).
CREATE INDEX change_user_at_idx ON public.change USING btree (user_id, at DESC, id DESC);

-- V6 declared these ON DELETE SET NULL for both columns, project_id included, which is NOT NULL: a
-- discussion that changes or locks were made under could not be deleted.
ALTER TABLE public.change DROP CONSTRAINT change_discussion_id_fkey;
ALTER TABLE public.change ADD CONSTRAINT change_discussion_id_fkey
    FOREIGN KEY (project_id, discussion_id) REFERENCES public.discussion(project_id, id)
    ON DELETE SET NULL (discussion_id);
ALTER TABLE public.lock DROP CONSTRAINT lock_discussion_id_fkey;
ALTER TABLE public.lock ADD CONSTRAINT lock_discussion_id_fkey
    FOREIGN KEY (project_id, discussion_id) REFERENCES public.discussion(project_id, id)
    ON DELETE SET NULL (discussion_id);

-- A name that is its own parent hides its whole branch from the tree. Merges and imports could
-- create one: make those roots again, then rule them out.
UPDATE public.name_usage SET parent_id = NULL WHERE parent_id = id;
ALTER TABLE public.name_usage ADD CONSTRAINT name_usage_not_own_parent CHECK (parent_id <> id);
