// The Details form's values and how they combine with what the server has. Kept free of React so the
// merge rules can be unit-tested.
import type { NameUsage } from '../api/types';
import { scopedIds } from '../child/map/mapUrls';

export interface EditableFields {
  scientificName: string;
  authorship: string;
  rank: string;
  status: string;
  publishedInReferenceId: number | '';
  publishedInYear: number | '';
  publishedInPage: string;
  publishedInPageLink: string;
  nomStatus: string;
  // Grammatical gender: editable on a genus (its own gender); on a bi/trinomial the parent genus
  // defines it and only genderAgreement is editable.
  gender: string;
  // Null means unknown, which is not the same as "no agreement".
  genderAgreement: boolean | null;
  etymology: string;
  remarks: string;
  // One entry per project.identifierScopes scope (e.g. "ipni"), keyed by the bare scope and holding
  // the ids of usage.alternativeId's `<scope>:<id>` entries, separated by commas. Dynamic
  // per-project, so plain string keys rather than a fixed field per scope.
  identifiers: Record<string, string>;
}

// `scopes` may still be empty while the project loads; its identifier fields then follow later.
export function toFormValues(u: NameUsage, scopes: string[]): EditableFields {
  return {
    scientificName: u.scientificName ?? '',
    authorship: u.authorship ?? '',
    rank: u.rank ?? '',
    status: u.status ?? 'ACCEPTED',
    publishedInReferenceId: u.publishedInReferenceId ?? '',
    publishedInYear: u.publishedInYear ?? '',
    publishedInPage: u.publishedInPage ?? '',
    publishedInPageLink: u.publishedInPageLink ?? '',
    nomStatus: u.nomStatus ?? '',
    gender: u.gender ?? '',
    genderAgreement: u.genderAgreement ?? null,
    etymology: u.etymology ?? '',
    remarks: u.remarks ?? '',
    identifiers: Object.fromEntries(scopes.map((s) => [s, scopedIds(u.alternativeId, s).join(', ')])),
  };
}

type FieldValue = string | number | boolean | null;

const IDENTIFIER = 'identifiers.';

// Every field under its form path, identifiers as `identifiers.<scope>`.
function flatten({ identifiers, ...fields }: EditableFields): Record<string, FieldValue> {
  const flat: Record<string, FieldValue> = { ...fields };
  for (const [scope, ids] of Object.entries(identifiers)) flat[IDENTIFIER + scope] = ids;
  return flat;
}

// A cleared Select holds null and a cleared input '', so both count as empty.
function same(a: FieldValue | undefined, b: FieldValue | undefined): boolean {
  return (a ?? '') === (b ?? '');
}

// The paths of the fields in `current` that differ from the loaded values.
export function editedFields(loaded: EditableFields, current: EditableFields): string[] {
  const from = flatten(loaded);
  return Object.entries(flatten(current))
    .filter(([field, value]) => !same(value, from[field]))
    .map(([field]) => field);
}

// Brings a form in line with newly loaded values without losing edits: a field edited since `loaded`
// keeps its edit, every other one takes the `next` value. `conflicts` are the edited fields that also
// changed on the server, to something else.
export function mergeEdits(
  loaded: EditableFields,
  current: EditableFields,
  next: EditableFields,
): { values: EditableFields; conflicts: string[] } {
  const was = flatten(loaded);
  const now = flatten(current);
  const server = flatten(next);
  const merged = { ...server };
  const conflicts: string[] = [];
  for (const field of editedFields(loaded, current)) {
    if (!(field in server)) continue; // a scope that was removed from the project
    merged[field] = now[field];
    if (!same(was[field], server[field]) && !same(now[field], server[field])) conflicts.push(field);
  }
  const identifiers: Record<string, string> = {};
  for (const scope of Object.keys(next.identifiers)) {
    identifiers[scope] = merged[IDENTIFIER + scope] as string;
    delete merged[IDENTIFIER + scope];
  }
  return { values: { ...merged, identifiers } as unknown as EditableFields, conflicts };
}

const FIELD_LABELS: Record<string, string> = {
  scientificName: 'Scientific name',
  authorship: 'Authorship',
  rank: 'Rank',
  status: 'Status',
  publishedInReferenceId: 'Published in reference',
  publishedInYear: 'Published in year',
  publishedInPage: 'Published in page',
  publishedInPageLink: 'Published in page link',
  nomStatus: 'Nomenclatural status',
  gender: 'Gender',
  genderAgreement: 'Gender agreement',
  etymology: 'Etymology',
  remarks: 'Remarks',
};

// "Remarks: other text" -- a field's label and the value it has in `values`.
export function describeField(values: EditableFields, field: string): string {
  const label = field.startsWith(IDENTIFIER)
    ? field.slice(IDENTIFIER.length).toUpperCase()
    : (FIELD_LABELS[field] ?? field);
  const value = flatten(values)[field];
  if (value == null || value === '') return `${label}: empty`;
  if (typeof value === 'boolean') return `${label}: ${value ? 'yes' : 'no'}`;
  return `${label}: ${field === 'publishedInReferenceId' ? '#' : ''}${value}`;
}
