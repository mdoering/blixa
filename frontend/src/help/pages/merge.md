# Merge duplicates & projects

Blixa has two kinds of merge:

- **Merge selected records** joins two or more duplicate names, or duplicate references, *within*
  a project into one record.
- **Merge project** brings all the names and references of *another* project into this one. Blixa
  matches them against what you already have and lets you review every match first.

Both need the **owner** or **editor** role.

## Merge selected names

Use this when the same name was entered more than once and you want a single record.

You pick one record as the **survivor**. Everything attached to the others moves to it: children,
synonyms, genus links, name relations, vernacular names, distributions, type material, media,
properties, estimates and discussions. The other records are then deleted. The survivor keeps its own name,
authorship, status, published-in reference and other fields. Nothing is copied over field by field.

1. Open **Names** and search for the duplicates, e.g. type `Lynx rufus` and filter by rank.
2. Tick the checkbox of each duplicate row (at least two).
3. Click **Merge 2 selected…** (the number matches your selection).
4. The dialog lists each record with its id, any source identifiers (e.g. `col:…`), its rank and
   status, and badges counting what is attached to it (children, synonyms, vernacular names …).
5. Under **Keep this record as the survivor**, pick the record to keep. Blixa pre-selects the one
   with the most attached data.
6. Click **Merge 2 records into …**.

The table refreshes and the merged duplicates are gone. The survivor is revalidated, and the merge
is recorded in [History](/help/collaborate#history).

If any of the records has accepted children, the survivor must be an **accepted** name. Accepted
children can only sit under an accepted name. A synonym can't take over vernacular names, distributions
or other taxon data either: pick the accepted or unassessed name as the survivor.

A name can't be merged into one that sits below it in the tree, such as a genus into its own
subgenus. Keep the higher name as the survivor, or move the lower one out first.

### Example: the duplicate bobcat

The playground has *Lynx rufus* (Schreber, 1777) twice (flaw F3). The [Issues](/help/validation)
page shows two `duplicate_name` warnings, and it also appears as a homotypic conflict.

![Merging the two Lynx rufus records, picking the survivor](/help/img/merge-records-modal.png)

1. On **Names**, search `Lynx rufus` and set the rank to species. Two identical rows appear.
2. Tick both and click **Merge 2 selected…**.
3. One record has the subspecies *L. r. fasciatus* and *L. r. rufus* as children (badge
   **children 2**). The other was added later and has nothing attached. Blixa pre-selects the first.
   Keep it.
4. Click **Merge 2 records into Lynx rufus (Schreber, 1777)**.

Both `duplicate_name` warnings disappear shortly afterwards.

If the duplicates are not exact, check them side by side first. If one is really a synonym of the
other, [demote it](/help/synonyms) instead of merging.

## Merge selected references

Use this when the same publication was entered twice, e.g. once with a DOI and once without.

1. Open **References** and search for the duplicates.
2. Tick the checkbox of each duplicate (at least two).
3. Click **Merge 2 selected…**.
4. Pick the survivor. The badges show how many names and other records cite each reference.
5. Click **Merge 2 records into …**.

Every name, synonym link, vernacular name, distribution and other record that cited a merged
reference now cites the survivor. If the survivor has no PDF yet, it takes over that of a merged
reference. Any other PDF of a merged reference is deleted.

## Merge another project

Use this when you want to bring a second dataset into an existing checklist: an updated version of
a source, an extra regional list, or a group exported from ChecklistBank.

Blixa always imports a ColDP or other file into a **new** project. To combine it with your existing
checklist:

1. **Import the file as a new project** (see [Start a checklist](/help/start-a-checklist)). This
   project is only a staging area. Check its [Issues](/help/validation) and fix anything obvious
   there first.
2. **Open your main project** (the target) and go to **Project** → **Tools**.
3. Under **Merge project**, click **Merge…**.
4. In **Source project**, pick the staging project. You can only pick projects you are a member of.
5. Click **Start merge**. Blixa works out a plan ("Computing merge plan…"). Nothing in your project
   changes yet.

![The Tools tab](/help/img/project-tools.png)

### Read the plan

When the plan is ready, **Impact** sums up what would happen:

- **Names**: **new** (no match in your project), **matched** (same name and rank, compatible
  authorship), **possible homonym** (same name but conflicting authorship, or a misapplied name on
  one side only, so possibly a different name) and **possible fuzzy** (a similar spelling).
- **References**: **new**, **matched** (same DOI or same citation) and **possible** (a similar
  citation).
- **new accepted** and **new synonyms**: how many accepted names and synonyms would be added.
- **unanchored**: new names with no matched higher taxon in your tree. They would be added as new
  top-level taxa, so review them before you apply.
- **status differs**: matched names that don't have the same status in both projects, for example
  accepted in the source and a synonym in yours. See
  [When the status differs](#when-the-status-differs).

Only **matched** records are joined automatically. **Possible** matches are added as **new**
unless you confirm them. A yellow **Unreviewed possible matches** box warns you when any are left.

### Review the mapping

Use this to check and correct the matches before anything is applied.

1. Click **Review mapping**. Two tabs, **Names** and **References**, list every source record with
   its **Source**, **Category**, matched **Target** and **Score**. Names also show their status on
   both sides, in orange if it differs.
2. Filter by category with the chips (**All**, **Matched**, **Possible homonym**, **Possible fuzzy**,
   **New**, or **Possible** for references), or pick **Status differs** to see only the matched
   names with a different status.
3. Correct rows with the **Actions** buttons:
   - **Confirm**: accept a possible match as a real match.
   - **Reject**: a matched record is really a different name, so add it as new instead.
   - **Re-point**: match the record to a different name or reference in your project. Search for it
     in **Pick a target …**.
   - **Undo**: take back a correction you haven't saved yet.
4. Click **Save overrides** (or **Discard**). The impact counts update. Corrections you haven't saved
   are also saved when you apply the merge, and Blixa asks before you close the window without them.

If the plan is no use, e.g. because you picked the wrong project, click **Discard plan**. Nothing has
been added to your project at that point.

### Apply the merge

1. Choose a **Mode**. It decides what happens to **matched** records:

   | Mode | Matched records | New records |
   |---|---|---|
   | **Overwrite** | The source wins: its values replace yours, and its vernacular names, distributions etc. replace your sets for that name. | Added |
   | **Fill gaps** (default) | Your values are kept. Only empty fields are filled, and missing synonyms, relations and other records are added. | Added |
   | **New only** | Left untouched. | Added |

2. Decide on **Run in one transaction**:
   - **On** (default): all or nothing. If something fails, your project is left exactly as it was.
   - **Off**: the merge is saved in batches. Use this for very large merges. If it fails halfway,
     what was applied stays, and the result is still consistent. Start a new merge from the same
     source with **Fill gaps** to finish: records that were already added now count as matched
     instead of being duplicated.

   Blixa switches this off for you for plans with more than 5,000 records ("large plan") and when
   every record is new ("full import — no transaction needed").

3. Click **Apply merge** (**Save corrections and apply** if you have unsaved ones). When it says **Merge complete.**, Blixa lists the records that need a
   look, such as names it had to place elsewhere. Then click **Open target project**, **Start a new
   merge**, or **Close**.

### When the status differs

A merge never changes the status of a name that is already in your project. Where the source
disagrees, its other names follow your classification:

- **Accepted in the source, a synonym in yours:** new names below it go under its accepted name,
  and new synonyms of it are linked to that accepted name. Its vernacular names, distributions and
  other taxon records are not copied, because a synonym can't have any.
- **A synonym in the source, accepted in yours:** the name stays accepted and is not linked to
  anything.
- **Unassessed in yours:** a new accepted name can't sit below an unassessed one, so it goes under
  the next accepted taxon above.

If your synonym has several accepted names, or none, Blixa uses the next higher taxon instead. All of
these are listed when the merge is complete. If you agree with the source, change the status
yourself with [Demote or Promote](/help/synonyms#demote-a-name).

A **misapplied** name only ever matches another misapplied name. It is not the same as the accepted
name with the same spelling, so it is added next to it.

### What a merge keeps

- **Matched names and references keep your ids**, so links and identifiers stay stable. The source
  record's id is recorded as an extra identifier on them, e.g. `src:42`.
- **References bring everything along**, including their PDF and BHL link. A PDF your reference already
  has is never replaced.
- **A subgenus within a species name makes no difference**: *Aedes (Stegomyia) aegypti* matches
  *Aedes aegypti*.
- **If two source records match the same record of yours**, the first counts. The second only fills
  what is still empty, even with **Overwrite**.
- **New accepted names** are placed under their nearest matched higher taxon. For example, a new
  species goes under the matching genus in your tree.
- **New synonyms** of a matched accepted name are added to it.
- References are merged first, so new names point to the right (merged) references.
- Your project is revalidated afterwards. Check [Issues](/help/validation) and the
  [homotypic conflicts](/help/synonyms) for anything the merge brought in.

After a successful merge you can delete the staging project (**Project** → **Tools** →
**Delete project** in the staging project, owner only).

For small additions, a single genus or one species' synonymy from ChecklistBank,
[Import from ChecklistBank](/help/checklistbank#import-from-checklistbank) is quicker. It adds
records directly without matching.
