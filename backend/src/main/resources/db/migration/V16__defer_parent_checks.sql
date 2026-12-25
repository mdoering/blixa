-- Lets an import write names in the order of the archive, with their parents, and have the parents
-- checked at the end of its transaction. Everyone else's are checked at once, as before.
ALTER TABLE public.name_usage
    ALTER CONSTRAINT name_usage_project_id_parent_id_fkey DEFERRABLE INITIALLY IMMEDIATE;
