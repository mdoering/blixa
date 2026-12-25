-- Issue list: sorted by severity, then newest first, with and without a status filter. Without an index
-- in that order every page sorts all issues of the project. The ids decide between the issues of one
-- validation run, which all have the same time.
CREATE INDEX issue_queue_idx ON public.issue USING btree (project_id, status,
    (CASE severity WHEN 'ERROR' THEN 0 WHEN 'WARNING' THEN 1 WHEN 'INFO' THEN 2 ELSE 3 END),
    created_at DESC, id DESC);
CREATE INDEX issue_order_idx ON public.issue USING btree (project_id,
    (CASE severity WHEN 'ERROR' THEN 0 WHEN 'WARNING' THEN 1 WHEN 'INFO' THEN 2 ELSE 3 END),
    created_at DESC, id DESC);
-- The unique index on (project_id, entity_type, entity_id, rule) serves the same queries.
DROP INDEX public.issue_entity_idx;

-- Names starting with a few letters. The trigram index can't tell many names apart by so little.
CREATE INDEX name_usage_prefix_idx ON public.name_usage USING btree
    (project_id, lower(scientific_name) text_pattern_ops);

-- The words of a citation, kept instead of being computed for every reference a search counts and ranks.
ALTER TABLE public.reference ADD COLUMN citation_words tsvector
    GENERATED ALWAYS AS (to_tsvector('simple'::regconfig, COALESCE(citation, ''::text))) STORED;
CREATE INDEX reference_citation_words_idx ON public.reference USING gin (citation_words);
DROP INDEX public.reference_citation_fts;

-- A match run over all names takes hours. It says how many names couldn't be looked up, and how far it
-- came, so that an interrupted run can go on from there.
ALTER TABLE public.col_match_run
    ADD COLUMN failed integer DEFAULT 0 NOT NULL,
    ADD COLUMN last_usage_id integer;
