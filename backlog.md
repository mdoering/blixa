# Blixa — Backlog

Consolidated **2026-07-20** from `todo2.md`, `todo.md`, and `features.md`, audited
against the git history and the actual code. Only **open** items are listed here;
everything that the commit audit showed as already implemented was filtered out
(a short summary of what's done is at the bottom). This file supersedes the three
source files.

Rough priority: the **Big features** are the substantial, design-first pieces
(tackled one at a time, starting with the Issue tracker). The rest are smaller,
mostly self-contained follow-ups.

---

## Big features (new — each needs its own design pass)

### Name vs. parsed fields — editing model *(fundamental design/UX decision — parked, take our time)*
`name_usage` stores the full **scientificName** *and* the parser-derived atomised parts (genus,
epithets, authorship components, nameType, parseState). Today the name is the source of truth and the
parts are re-derived on every name/authorship/rank edit (not independently editable), so they can't
contradict *through the app* — the redundancy is a denormalised parse cache. **Agreed direction
(2026-07-24 discussion):** keep **name-first editing** (the parser atomises the ~95% that parse
cleanly; a full parts form would balloon and should be **rank-driven** if ever exposed), moving
toward **parts-as-canonical with the stored name always re-derived from them** (prevention over a
"name ≠ canonical" validation rule, which would be noisy — authorship parsing especially). Verbatim
escape hatch for unparsable names via `parseState`/`nameType`. **First step shipped:** the name form
now prominently flags **nameType ≠ SCIENTIFIC** (formula/informal/placeholder/identifier/other, red)
and a partially-parsed scientific name (orange), so we can observe how often names fall out of clean
parsing before committing to the parts-editable model. Needs its own spec before the model change.

### 1. Discussions  *(feature-complete — all 6 phases + identity polish + mention autocomplete shipped; see `docs/superpowers/specs/2026-07-20-discussions-design.md`)*
A forum-style, per-project discussion tracker keyed on **ORCIDs** (formerly "issue tracker" —
renamed to avoid collision with the validation *Issues*, and because the shape is a conversation thread).

- [x] **Phase 1 — foundation** *(shipped: V27 table, `discussion` API + `DiscussionsPage`)*: per-project
  discussions with **full-text search**, status + author filters, created/modified **sort**, paged;
  **states** for-review → open → rejected/resolved; create (any member), edit/status/delete (author or editor).
- [x] **Phase 2 — comments + inline links** *(shipped)*: markdown comments (author-editable) with
  `@orcid`/`@username` + `#nameID` rendered as links; reverse-link from a name to its discussions
  (Discussions tab on TaxonDetail). *(`#Genus_species` fuzzy name mentions still deferred.)*
- [x] **Phase 3 — public visibility + public URL route** *(shipped)*: editor toggles INTERNAL/PUBLIC;
  unauthenticated `/api/public/projects/{pid}/discussions[/{id}[/comments]]` (INTERNAL → 404); public
  read-only page at `/p/:pid/discussions/:id` (name mentions render as plain text there).
- [x] **Phase 4 — external API + per-project token** *(shipped)*: editor-managed API token (settings
  modal); token-gated `POST /api/public/projects/{pid}/discussions` (X-Api-Token) creates a `REVIEW`
  submission; editors Accept → `OPEN` / Reject on the detail page (turns COL user comments into discussions).
- [x] **Phase 5 — follow (heart) + email notifications** *(shipped)*: follow/unfollow with a heart on
  the detail page (following + follower count); authors/commenters auto-follow; new comments email
  followers (minus the actor) best-effort via `spring-boot-starter-mail` (sends only when
  `spring.mail.host` + `coldp.mail.from` are set, else logs).
- [x] **Phase 6 — link discussions to changes & work locks** *(shipped)*: `discussion_change` links a
  discussion to audit changelog entries (each carries its `task_id`, so the work session/lock is
  referenced too); "Linked changes" section on the detail page (editors link a recent change / unlink).
  *(Reverse indicator on the History page + explicit task/lock linking are optional follow-ups.)*
- [x] **Mention autocomplete** *(shipped — `MentionTextarea`)*: in the discussion/comment composer,
  `#` + a **capital letter** + 3+ letters (`#Xyz…`) opens a **name autocomplete** (reuses usage
  search) that inserts `#<id>` (the stable usage id), never the typed string; `@` + letters opens a
  member-username autocomplete inserting `@username`. Every mention stays precise, so fuzzy
  `#Genus_species` resolution isn't needed.

**Discussions — user identity polish (after Phase 2):** *(all shipped)*
- [x] **Avatars** — initials-based `UserAvatar` (ORCID exposes no photo) next to authors in the list,
  detail, comments, and the header user menu.
- [x] **Custom, unique username** — `PUT /api/me/username` + Account modal (header → Account).
- [x] **`@username`** mention syntax, alongside `@orcid`.

Spec: `docs/superpowers/specs/2026-07-20-discussions-design.md`.

### 2. AI-assisted curation  *(v1 slice shipped; spec `docs/superpowers/specs/2026-07-22-ai-assisted-curation-design.md`)*
- [x] **Backend config + availability** — `coldp.ai.*` (backend-only keys, installation-wide default
  provider/model); `GET /ai/config → {available, provider, model}` (never a key).
- [x] **Suggest pipeline** — `POST /usages/{id}/ai/suggest` (editor-only): context → LLM provider →
  **reference verification** against Crossref/DataCite (hallucinated refs dropped) → per-project
  **usage recording** (`ai_usage`). Provider abstraction (`LlmProvider`), **Anthropic adapter** via
  the official Java SDK (claude-opus-4-8).
- [x] **Frontend** — config-gated **brain icon** on the focal taxon → suggestions modal, **synonyms
  leading** (each with its verified nomenclatural reference); **one-click accept** creates the
  `SYNONYM` usage + link. Verified references listed; other categories shown for manual review.
- [x] **All four provider adapters** — Anthropic (official Java SDK) + OpenAI, Mistral
  (OpenAI-compatible), Google/Gemini via the shared `RestClient` + `AiPrompts`/`AiJson` helpers.
- **Follow-ups:** one-click accept for the non-synonym categories (references-attach — nomenclatural
  ref → the **name**, basionym's ref → the **basionym**; vernaculars; distribution; description;
  etymology); **per-project provider/model override** + settings UI; richer context (classification);
  "children" and bulk "review" scopes; live-key runtime test of the provider adapters (they compile
  but make live calls, so none is test-exercised).

### 3. Compare focal taxon with CLB  *(shipped; spec `docs/superpowers/specs/2026-07-20-clb-comparison-design.md`)*
- [x] Compare the focal taxon against one in ChecklistBank — side-by-side (name/authorship/rank/status
  + classification + synonyms, differences highlighted): `CompareClbModal` + `ClbComparisonView`,
  `GET /api/clb/{key}/compare/{id}`.
- [x] Pick a **dataset**, or **search the name across all datasets** (`GET /api/clb/usages`).
- [x] Keep a list of **favorite CLB datasets** in project settings (`project.favorite_clb_datasets` JSONB;
  managed in ProjectMetadataPage → Settings; favorite chips in the compare modal's "by dataset" mode).
- Note: the all-datasets search JSON parsing needs a live-CLB check (the by-dataset path reuses proven endpoints).

### 4. Delete options  *(shipped)*
- [x] Deleting a taxon asks what to remove: **focal only**, **focal + synonyms**, or **entire subtree** (DeleteNameModal + `DELETE /usages/{id}?mode=&reparentTo=`); non-subtree modes reparent children to the grandparent (default) or a searched-for new parent.

### 5. Global admin & user lifecycle  *(shipped)*
- [x] A global **admin** role (distinct from per-project owner/editor/viewer): `app_user.admin` flag → `ROLE_ADMIN`; bootstrapped from the `editor.admin.orcids` allowlist (and the dev login).
- [x] User **states** PENDING → ACTIVE → DISABLED (`app_user.state`): new ORCID self-signups land PENDING; local/allowlisted logins are ACTIVE. `ActiveAccount` (the default rule in `SecurityConfig`) 403s non-ACTIVE users on all protected routes; the SPA shows an "awaiting approval" / "account disabled" gate (RequireAuth → PendingApprovalPage).
- [x] Admin **Users** page (`/admin/users`, admin-only nav): list users, approve pending signups, disable/reactivate, toggle the admin flag (`GET/POST /api/admin/users…`); self-lockout guarded (can't demote or disable yourself).
- [x] **Project invitations by email** *(spec `docs/superpowers/specs/2026-09-19-email-project-invitations-design.md`)*: an owner invites anyone by email (role + optional message) from the Members page; the email (owner on CC / Reply-To) links to `/invite/<token>`, where the invitee signs in with ORCID and accepts. Accepting **activates a PENDING account** (the owner vouches — no admin step), fills a blank account email, and adds the membership (an existing member's role is never changed). Single-use links, 30-day expiry; owners can Copy link / Resend / Revoke pending invitations. The token survives the ORCID round-trip in `localStorage` (`RequireAuth` resumes it).
- (The lighter public **join-request** flow already exists; this is the account-level layer above it.)

---

## References

- **Abbreviated botanical citations** — *shipped:* added the reference **title-short** (CSL
  title-short / ColDP `titleShort`, e.g. "Sp. Pl.") with a form field, CSL-JSON mapping, and ColDP
  round-trip; also closed a gap where **containerTitleShort** wasn't exported/imported. Scope: the
  abbreviated **author** form stays on the name's authorship field (not a reference field) — see the
  2026-07-24 scope decision. (IPNI author-abbreviation help on the name remains a possible future item.)
- **CSL-JSON reference import** — *shipped:* `RefMapping.fromCslJson` + `Import CSL-JSON` modal
  (array or single object, paste or `.json` file), reusing the DOI/BibTeX/RIS create path.
- **DOI consolidation** — *shipped:* "Find DOI…" on the reference form searches Crossref over the
  reference's structured fields (`CrossrefClient.searchWorks`), lists scored candidates, and picking
  one fills the DOI. *Follow-up:* a DataCite fallback (Crossref-only for now — the main DOI source
  for literature); the live Crossref call is mocked in tests (see live-verification checklist).
- **References list total count** — *shipped:* `GET /references/count` drives the header total
  ("References (N)"), "Page X of M", and precise last-page detection. (A full MRT-table swap of the
  plain Mantine list is a separate UI item.)
- **BHL page links (nomenclatural protologue)** *(shipped; spec `docs/superpowers/specs/2026-07-23-bhl-integration-design.md`)* — for literature with **no DOI** (not in Crossref). Two-level flow, key-gated (`coldp.bhl.api-key`): (1) link a **reference → a BHL item** (volume) from the References editor (`reference.bhl_item_id`, "Find on BHL"); (2) on the taxon form, once the name's nomenclatural reference has an item, **"Find page on BHL"** shows the pages where the name appears (BHL `GetNameMetadata` index — the likely protologue) plus all item pages, and picking one fills **`publishedInPageLink`** + `publishedInPage`. Follow-ups: validate the `GetNameMetadata` response mapping on the first live call (BhlClient is mocked in tests); a global "earliest appearance" suggestion across all of BHL before a reference is linked.

## Validation & issues

- **Remaining validation rules** — *shipped:* **`infraspecific_missing_species`** (an accepted
  infraspecific name with no species ancestor — a subspecies parented straight under a genus;
  WARNING) and **`dangling_reference`** (a usage whose taxonomic `reference_id[]` cites a deleted
  reference — the one pointer with no array FK; ERROR). *Possible follow-up:* dangling
  `name_relation.related_usage_id` / `reference_id` (also FK-less, but separate rows rather than
  per-usage fields). *(rank_vs_parent, genus_mismatch, species_epithet_mismatch, genus_year_after_species, year_vs_reference, synonym_of_non_accepted, synonym_without_accepted, duplicate_name, unparsable_name, missing_published_in also done.)*
- **Evaluate the CLB backend issue enum** — *done (152 issues reviewed, both batches shipped).* Most
  CLB issues are import-pipeline artifacts or `*_INVALID` field checks that Blixa prevents at write
  time (enum parsing → 400), so they're moot here. Mapped the computable name-structure gaps to
  8 new rules. Batch 1 (pure functions of the usage): **`uppercase_epithet`**, **`missing_genus`**,
  **`binomial_above_genus`** (HIGHER_RANK_BINOMIAL), **`gender_not_applicable`**. Batch 2 (deferred
  checks): **`superfluous_authorship`** (autonym carrying its own author — subsumes
  NOMINOTYPICAL_AUTHORSHIP_DIFFERS) and **`suspicious_name_characters`** (homoglyph / diacritic via the
  parser's `UnicodeUtils`), both pure; plus the two query-backed rules **`duplicate_child_records`**
  (per-usage GROUP BY across distribution/vernacular/media/estimate/property — DUPLICATE_DISTRIBUTIONS
  etc.) and **`synonym_rank_differs`** (synonym_accepted rank join). Remaining CLB issues are
  prevented-at-write or import-only and out of scope.
- **Subtree (group) revalidation** — *shipped; spec `docs/superpowers/specs/2026-07-24-subtree-revalidation-design.md`.* Third trigger granularity between per-usage (auto) and whole-project (on-demand): `ValidationService.revalidateSubtree` over `findSubtreeIds`. Manual **"Revalidate this group"** action on the taxon (owner/editor; `POST /usages/{id}/revalidate` → subtree-scoped summary), plus automatic revalidation when an **objective-tagged** `name_usage` lock is released or swept (new `SubtreeValidationEvent`, async `AFTER_COMMIT` + `fallbackExecution=true`). Catches relational rules the single-usage trigger misses (genus_year_after_species, duplicate_name, synonym_rank_differs on neighbours). *(Not built: auto-on-objective-close — rejected; a subtree filter on the Issues panel.)*
- **Backend test coverage** — `GET /issues?entityId=` filter and the etymology PUT round-trip (code correct on inspection, untested).

## Tools & import

- **DwC-A import adapter** — *shipped; spec `docs/superpowers/specs/2026-07-24-dwca-import-design.md`.* `DwcaAdapter` + `DwcaToColdp` read a Darwin Core Archive (`org.gbif:dwca-io`) and write a ColDP staging archive the existing importer loads. Content-sniffs `meta.xml` to tell a DwC-A `.zip` from a ColDP `.zip`. Taxon core → NameUsage (status normalized to the ColDP vocab); classification both normalized (`parentNameUsageID`/`acceptedNameUsageID`) and flat (synthesize higher taxa from the Linnaean columns, deduped by path); VernacularName + Distribution + SpeciesProfile (→ extinct/environment) extensions. *(No DwC-A export — out of scope. v1 excludes references/type/multimedia extensions, `higherClassification` string, multi-target pro-parte.)*
- **Homotypic grouping** — *Side 1 shipped:* in-taxon detection + nested synonymy. Select an accepted
  taxon, auto-detect basionym-anchored homotypic groups among its synonyms (CLB's `BasionymSorter` and
  `AuthorComparator` over parsed authorship), confirm, and persist as `name_relation` rows; the synonymy renders nested (≡/=)
  like the COL portal. `name_relation` is now the single source of truth for basionym (the
  `basionym_id` column was dropped; import/export go through the relation). *Side 2 shipped:* scan a focal taxon's accepted subtree for homotypic clusters resolving to >1
  accepted name (incl. via synonyms), pick a survivor (most descendants suggested), and demote the
  others to homotypic synonyms; pro-parte / dual-status flagged. Consolidation page + `GET/POST
  …/usages/{id}/homotypic/{conflicts,consolidate}`.
- **Nomenclature module reuse** — *shipped; spec `docs/superpowers/specs/2026-10-29-nomenclature-module-design.md`.*
  Homotypic grouping now runs on CLB's `BasionymSorter`/`AuthorComparator` (replacing the former
  BasionymSorter-lite), merge author matching goes through `AuthorComparator`, and relation types use
  CLB's `NomRelType`. New **name relation cleanup**: scan a subtree or the whole project for conflicting
  name relations, review them on the "Clean name relations" page and delete the chosen ones (version
  check + audit). `GET …/name-relations/conflicts`, `POST …/name-relations/cleanup`.
- **GBIF occurrence import into TypeMaterial** — *shipped; spec `docs/superpowers/specs/2026-07-25-gbif-occurrence-type-material-design.md`.* The Types tab's "Import from GBIF" resolves the name to COL (its `col:` id, else name-match to COL — the GBIF backbone is deprecated), queries GBIF occurrences against GBIF's COL checklist (`checklistKey` + the COL taxonID), and lists type specimens as TypeMaterial candidates (deduped by `occurrenceId`) for the curator to tick + import via the normal create path.
- **Distribution map preview** — *mostly shipped* as a bespoke maplibre-gl view (richer than
  portal-components: distribution polygons focal/children via CLB `/vocab/area/{gaz}:{id}` GeoJSON,
  type-specimen points, GBIF occurrence raster + preflight count, COL-match, WebGL-degradation).
  *2026-07-24:* now **fits the view to the taxon's geometry**; **colours distributions by
  establishment means** using ChecklistBank's palette (with a legend); and a **click popover**
  shows the complete distribution record. Minor remaining: click popups for **type-specimen
  points** (only distribution polygons have them today); threat-status styling.
- **Shared taxon property keys** — *shipped:* manage a project's standard **property keys**
  (`col:property`): the taxon Property tab's key field is a Mantine **Autocomplete** sourced from the
  project's used ∪ defined keys; a `property_key` table (Flyway V4) holds optional **descriptions**;
  a **PropertyKeysModal** (Project → Settings → *Manage property keys*) shows the project-wide
  **overview** with usage counts + editable descriptions, add-a-key, per-key definition removal, and
  **reconciliation** (merge variant spellings → one canonical, rewriting `property.property`).
  Endpoints `GET /property-keys`, `PUT /property-keys` (body `{key,description}`), `DELETE
  /property-keys?key=…`, `POST /property-keys/merge`. Mirrors the journal-title reconciliation.

## UI / polish

- **Tree children paging** — *shipped* (spec `docs/superpowers/specs/2026-07-24-tree-children-paging-design.md`).
  Children/roots load a page (50) at a time via `useInfiniteQuery` with a **"Load N more"** row
  (precise remaining count from `node.childCount`; roots use a page-length heuristic). Removes the
  silent 50-cap that truncated large sibling lists. Deterministic offset paging guaranteed by an
  `n.id` tiebreaker in `TreeMapper`'s ORDER BY.
- **Tree row virtualization** — *content-visibility approach shipped:* each `TreeNodeRow` sets
  `content-visibility:auto` + `contain-intrinsic-size:auto 32px`, so the browser skips layout/paint
  of off-screen node subtrees — native "virtualization-lite" that smooths scrolling of large expanded
  trees with no rewrite and every tree feature/test intact. *Optional deeper follow-up:* full
  `@tanstack/react-virtual` windowing (only viewport rows in the DOM) — a ~day-scale rewrite that
  centralizes expand state + child fetching and splits `TreeNodeRow` into a presentational row; only
  worth it if profiling at Lepidoptera scale shows React reconciliation (not paint) is the bottleneck.
- **nomStatus as a Select** — currently a free-text input showing the enum name.
- **Name header + bulk status in tree order** — *shipped.* The edit form opens with a `NameHeader`
  (full name + authorship, rank, status); a synonym/misapplied name adds a "Synonym of" line
  listing every accepted name with a red status badge when a target is not actually accepted
  (the `synonym_of_non_accepted` case, previously invisible because `/tree/path` 404'd on a
  non-accepted anchor). `findPath` now anchors on accepted **or unassessed** taxa, so unassessed
  chains get a classification line too. `POST /usages/bulk-status` selects by ids, the Names
  **filter** ("Select all N matching") or a **subtree** ("Accept subtree…" in the ⋮ menu), checks
  the backbone guards against the batch's end state and applies it top-down (→ accepted) /
  bottom-up (→ unassessed); capped at 10k names, revalidated as one `BulkValidationEvent`
  including the synonyms of changed names.
- **Link tracked changes to the current work objective** — *shipped* (spec
  `docs/superpowers/specs/2026-07-24-work-objective-as-discussion-design.md`). Design pivot: the
  work objective **is a discussion** — the redundant `task` entity was retired (no data migration;
  `change.task_id` was null everywhere). A prominent top-right **objective selector** (`AppLayout`)
  picks/creates an OPEN discussion or **None** (the default; ordinary editing is never gated); the
  `api()` client sends **`X-Objective-Id`** on writes so `AuditService` stamps `change.discussion_id`,
  and locks acquired while editing carry `lock.discussion_id` (shown in Activity). History gained an
  objective filter + shows the objective per change row. Deferred: close/reopen from the selector,
  server-side (cross-device) active objective.

## Deployment / docs

- **User documentation** *(implemented; spec `docs/superpowers/specs/2026-10-13-user-documentation-design.md`)*:
  in-app `/help` (markdown, Diátaxis structure), contextual `?` links, a curated Felidae playground
  dataset + "Try it with demo data", and Playwright-generated screenshots.

- Drop the Postgres-only docker compose; document configuring the pg dbname/user/password + Flyway init (confirm whether the backend auto-migrates on boot).
- Rename the "full" docker compose to just `docker-compose.yml`.

---

## Audited as DONE (filtered out of the backlog)

For transparency — these were open in the source files but the commit audit shows them shipped:

- **From `todo-next.md`/small items**: env-var dir configs, landing/login cleanup + ORCID-aware `/signin`, larger logo, metadata-page reorg, license gating, status-column chips, Change-status submenu, wider reference modal, BibTeX file upload, `/names` h3 heading, member auto-provision bug, BibTeX double-bracket bug, **reference full-text search**, **year/range filter**, reference-type enum, structured CSL authors, CSL-generated citations + style picker, member join flow, history deep-links, DOI import (3 forms + DataCite), journal reconciliation.
- **From `todo.md`/`features.md`**: acc↔syn workflow (P1–P4), the 10 validation rules above, issues dashboard + reviewer/datetime tracking + revalidate-on-demand, history changelog, references editor, all 7 name/taxon child entities, COL map + single & bulk identifier matching, ColDP export + import, supervised project merge, per-scope identifier match, bulk name insert, direct CLB taxon import, reference PDF upload/hosting, RIS import, landing page + join-request onboarding, Release entity (version/issued/metrics).
