import { Anchor, Button, Checkbox, FileInput, Group, Modal, Select, SimpleGrid, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { useForm } from '@mantine/form';
import { notifications } from '@mantine/notifications';
import { useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, messageFor } from '../api/client';
import { getVocab } from '../api/coldp';
import { attachReferencePdf, createReference, removeReferencePdf, updateReference } from '../api/references';
import { clearReferenceBhlItem, getBhlConfig } from '../api/bhl';
import type { CreateRefPayload, CslName, Reference } from '../api/types';
import CslNameEditor from './CslNameEditor';
import BhlLinkModal from './BhlLinkModal';
import DoiCandidatesModal from './DoiCandidatesModal';

export interface ReferenceFormProps {
  pid: number;
  reference: Reference | null; // edit target, or null for create
  initial?: CreateRefPayload | null; // prefill for a new reference (e.g. DOI resolution)
  opened: boolean;
  readOnly?: boolean; // for viewers: shows everything, changes nothing
  onClose: () => void;
}

// Scalar (string) fields only -- author/editor are CslName[] and citationManual is a boolean, both
// handled separately below (see FormValues).
const FIELDS = [
  'citation',
  'title',
  'titleShort',
  'containerTitle',
  'containerTitleShort',
  'type',
  'issued',
  'volume',
  'issue',
  'page',
  'publisher',
  'doi',
  'isbn',
  'issn',
  'link',
  'accessed',
  'remarks',
] as const;
type FormValues = Record<(typeof FIELDS)[number], string> & {
  author: CslName[];
  editor: CslName[];
  citationManual: boolean;
};

// Type-driven fields: which detail rows are relevant per CSL type. The form shows a row when its
// type lists it OR any of its fields already has a value (so editing an existing reference never
// hides populated data). An unmapped or blank type shows every row (a safe default). Core fields
// (citation, type, author/editor, title, year, DOI, link) always show.
type DetailRow = 'container' | 'numbering' | 'identifiers';
const ROW_FIELDS: Record<DetailRow, (typeof FIELDS)[number][]> = {
  container: ['containerTitle', 'containerTitleShort'],
  numbering: ['volume', 'issue', 'page'],
  identifiers: ['publisher', 'isbn', 'issn'],
};
const ROWS_FOR_TYPE: Record<string, DetailRow[]> = {
  'article-journal': ['container', 'numbering', 'identifiers'],
  'article-magazine': ['container', 'numbering'],
  'article-newspaper': ['container', 'numbering'],
  article: ['container', 'numbering'],
  chapter: ['container', 'numbering', 'identifiers'],
  'paper-conference': ['container', 'numbering', 'identifiers'],
  entry: ['container', 'numbering', 'identifiers'],
  'entry-dictionary': ['container', 'numbering', 'identifiers'],
  'entry-encyclopedia': ['container', 'numbering', 'identifiers'],
  book: ['numbering', 'identifiers'],
  thesis: ['identifiers'],
  report: ['numbering', 'identifiers'],
  dataset: ['identifiers'],
  broadcast: ['container'],
  webpage: [],
  'post-weblog': [],
  post: [],
  manuscript: [],
  speech: [],
  personal_communication: [],
};
const EMPTY: FormValues = {
  ...(Object.fromEntries(FIELDS.map((f) => [f, ''])) as Record<(typeof FIELDS)[number], string>),
  author: [],
  editor: [],
  citationManual: false,
};

function toValues(src: Reference | CreateRefPayload): FormValues {
  const rec = src as Record<string, unknown>;
  const v: FormValues = { ...EMPTY };
  for (const f of FIELDS) {
    const raw = rec[f];
    v[f] = raw == null ? '' : String(raw);
  }
  v.author = (rec.author as CslName[] | null | undefined) ?? [];
  v.editor = (rec.editor as CslName[] | null | undefined) ?? [];
  v.citationManual = Boolean(rec.citationManual);
  return v;
}

// A row a user clicked "Add" on but never filled in -- dropped on submit rather than sent as a
// meaningless `{}` entry.
function isBlankName(n: CslName): boolean {
  return (
    !n.family?.trim() &&
    !n.given?.trim() &&
    !n.literal?.trim() &&
    !n['dropping-particle']?.trim() &&
    !n['non-dropping-particle']?.trim() &&
    !n.suffix?.trim()
  );
}

function toPayload(v: FormValues): CreateRefPayload {
  const out: Record<string, unknown> = {};
  for (const f of FIELDS) {
    const val = v[f].trim();
    if (val) out[f] = val;
  }
  out.author = v.author.filter((n) => !isBlankName(n));
  out.editor = v.editor.filter((n) => !isBlankName(n));
  out.citationManual = v.citationManual;
  return out as CreateRefPayload;
}

// Create/edit a reference. Also the review target of DOI resolution: `initial` pre-fills a new one.
export default function ReferenceForm({
  pid,
  reference,
  initial,
  opened,
  readOnly = false,
  onClose,
}: ReferenceFormProps) {
  const queryClient = useQueryClient();
  const form = useForm<FormValues>({ initialValues: EMPTY });

  // The reference `type` dropdown's data (CSL-JSON wire ids, e.g. "article-journal") -- same vocab
  // endpoint TaxonDetail's Rank/Nomenclatural-status selects use, so it shares that query's cache.
  const { data: vocab } = useQuery({ queryKey: ['vocab'], queryFn: getVocab, staleTime: Infinity });
  const typeInputProps = form.getInputProps('type');
  // Never blank on load: a stored `type` that predates this vocab (or was written by a source that
  // used a slightly different CSLType spelling) still shows up as a selectable option rather than
  // silently vanishing from the dropdown -- mirrors TaxonDetail's rankData/nomStatusData.
  const cslTypeData = useMemo(
    () => Array.from(new Set([...(vocab?.cslTypes ?? []), form.values.type].filter(Boolean))),
    [vocab?.cslTypes, form.values.type],
  );

  // Show a detail row when the selected type marks it relevant, or when any of its fields already
  // carries a value (never hide populated data). Unknown/blank type -> show every row.
  const showRow = (row: DetailRow) => {
    const rows = ROWS_FOR_TYPE[form.values.type];
    if (rows === undefined) return true;
    return rows.includes(row) || ROW_FIELDS[row].some((f) => form.values[f].trim() !== '');
  };

  // The version the shown values belong to, set together with them. Attaching a PDF or linking a BHL
  // item right here raises it too, or the next save would be refused. If the version rose by more than
  // that, someone else changed the reference: it stays, so that the save is refused.
  const [version, setVersion] = useState(reference?.version ?? 0);
  const followOwnChange = (updated: Reference) =>
    setVersion((v) => (updated.version === v + 1 ? updated.version : v));

  // The PDF control's own state, separate from the form's text fields: pdfUrl mirrors the loaded
  // reference but is updated locally on attach/remove success (rather than only via a parent
  // refetch) so the View/Remove <-> FileInput swap happens immediately.
  const [pdfUrl, setPdfUrl] = useState<string | null>(reference?.pdfUrl ?? null);
  const [pdfFile, setPdfFile] = useState<File | null>(null);
  const [pdfError, setPdfError] = useState<string | null>(null);
  // Like pdfUrl: mirrors reference.bhlItemId but updated locally on link/unlink for an immediate swap.
  const [bhlItemId, setBhlItemId] = useState<number | null>(reference?.bhlItemId ?? null);
  const [bhlOpen, setBhlOpen] = useState(false);
  // DOI consolidation: search Crossref for this (persisted) reference's DOI from its fields.
  const [doiFindOpen, setDoiFindOpen] = useState(false);
  const { data: bhlConfig } = useQuery({
    queryKey: ['bhlConfig', pid],
    queryFn: () => getBhlConfig(pid),
    staleTime: 5 * 60 * 1000,
  });
  const clearBhl = useMutation({
    mutationFn: () => clearReferenceBhlItem(pid, reference!.id),
    onSuccess: (updated) => {
      setBhlItemId(null);
      followOwnChange(updated);
      queryClient.invalidateQueries({ queryKey: ['references', pid] });
    },
    onError: (e) => notifications.show({ color: 'red', message: messageFor(e, 'Failed to unlink') }),
  });

  useEffect(() => {
    if (opened) {
      form.setValues(reference ? toValues(reference) : initial ? toValues(initial) : EMPTY);
      setVersion(reference?.version ?? 0);
      setPdfUrl(reference?.pdfUrl ?? null);
      setPdfFile(null);
      setPdfError(null);
      setBhlItemId(reference?.bhlItemId ?? null);
      setBhlOpen(false);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [opened, reference?.id, initial]);

  const mutation = useMutation({
    mutationFn: (values: FormValues) => {
      const payload = toPayload(values);
      return reference
        ? updateReference(pid, reference.id, { ...payload, version })
        : createReference(pid, payload);
    },
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ['references', pid] });
      notifications.show({ message: reference ? 'Saved' : 'Reference created' });
      onClose();
    },
    onError: (e) => {
      if (e instanceof ApiError && e.status === 409) {
        notifications.show({ color: 'orange', message: 'Changed by someone else — reopen to retry' });
        return;
      }
      notifications.show({ color: 'red', message: messageFor(e, 'Could not save the reference') });
    },
  });

  // A PDF only makes sense for an already-persisted reference (it attaches to a reference id) --
  // both mutations below are only reachable while `reference` is set (see the PDF section's guard).
  const attachPdf = useMutation({
    mutationFn: (file: File) => attachReferencePdf(pid, reference!.id, file),
    onSuccess: async (updated) => {
      setPdfUrl(updated.pdfUrl);
      setPdfFile(null);
      setPdfError(null);
      followOwnChange(updated);
      await queryClient.invalidateQueries({ queryKey: ['references', pid] });
      notifications.show({ message: 'PDF attached' });
    },
    onError: (e) => setPdfError(messageFor(e, 'Could not attach the PDF')),
  });

  const removePdf = useMutation({
    mutationFn: () => removeReferencePdf(pid, reference!.id),
    onSuccess: async (updated) => {
      setPdfUrl(updated.pdfUrl);
      setPdfError(null);
      followOwnChange(updated);
      await queryClient.invalidateQueries({ queryKey: ['references', pid] });
      notifications.show({ message: 'PDF removed' });
    },
    onError: (e) => setPdfError(messageFor(e, 'Could not remove the PDF')),
  });

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size="xl"
      title={readOnly ? 'Reference' : reference ? 'Edit reference' : 'New reference'}
    >
      <form onSubmit={form.onSubmit((v) => mutation.mutate(v))}>
        <Stack gap="sm">
          {/* a disabled fieldset disables every control in it */}
          <fieldset disabled={readOnly} style={{ border: 0, margin: 0, padding: 0, minWidth: 0 }}>
            <Stack gap="sm">
              <TextInput
                label="Citation"
                readOnly={!form.values.citationManual}
                description={
                  !form.values.citationManual
                    ? "Generated from the fields above in the project's citation style."
                    : undefined
                }
                {...form.getInputProps('citation')}
              />
              <Checkbox
                label="Enter citation manually"
                {...form.getInputProps('citationManual', { type: 'checkbox' })}
              />
              {/* Type sits directly below the citation and drives which detail rows show (see showRow). */}
              <Select
                label="Type"
                searchable
                clearable
                data={cslTypeData}
                {...typeInputProps}
                onChange={(v) => typeInputProps.onChange(v ?? '')}
              />
              <CslNameEditor
                label="Author"
                value={form.values.author}
                onChange={(v) => form.setFieldValue('author', v)}
              />
              <CslNameEditor
                label="Editor"
                value={form.values.editor}
                onChange={(v) => form.setFieldValue('editor', v)}
              />
              <SimpleGrid cols={2}>
                <TextInput label="Title" {...form.getInputProps('title')} />
                <TextInput
                  label="Title (short)"
                  placeholder="e.g. Sp. Pl."
                  {...form.getInputProps('titleShort')}
                />
              </SimpleGrid>
              {showRow('container') && (
                <SimpleGrid cols={2}>
                  <TextInput label="Container title" {...form.getInputProps('containerTitle')} />
                  <TextInput label="Container title (short)" {...form.getInputProps('containerTitleShort')} />
                </SimpleGrid>
              )}
              {showRow('numbering') && (
                <SimpleGrid cols={3}>
                  <TextInput label="Volume" {...form.getInputProps('volume')} />
                  <TextInput label="Issue" {...form.getInputProps('issue')} />
                  <TextInput label="Page" {...form.getInputProps('page')} />
                </SimpleGrid>
              )}
              {showRow('identifiers') && (
                <SimpleGrid cols={3}>
                  <TextInput label="Publisher" {...form.getInputProps('publisher')} />
                  <TextInput label="ISBN" {...form.getInputProps('isbn')} />
                  <TextInput label="ISSN" {...form.getInputProps('issn')} />
                </SimpleGrid>
              )}
              <SimpleGrid cols={3}>
                <TextInput label="Year" {...form.getInputProps('issued')} />
                <Stack gap={2}>
                  <TextInput label="DOI" {...form.getInputProps('doi')} />
                  {reference && !readOnly && (
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      style={{ alignSelf: 'flex-start' }}
                      onClick={() => setDoiFindOpen(true)}
                    >
                      Find DOI…
                    </Button>
                  )}
                </Stack>
                <TextInput label="Link" {...form.getInputProps('link')} />
              </SimpleGrid>
              {/* PDF hosting: only meaningful for an already-saved reference -- a create form (no id
                  yet) hides the control entirely rather than showing a disabled one. */}
              {reference && (pdfUrl || !readOnly) && (
                <div>
                  <Text size="sm" fw={500} mb={4}>
                    PDF
                  </Text>
                  {pdfUrl ? (
                    <Group gap="xs">
                      <Anchor href={pdfUrl} target="_blank" rel="noreferrer">
                        View PDF
                      </Anchor>
                      {!readOnly && (
                        <Button
                          size="xs"
                          variant="subtle"
                          color="red"
                          onClick={() => removePdf.mutate()}
                          loading={removePdf.isPending}
                        >
                          Remove
                        </Button>
                      )}
                    </Group>
                  ) : (
                    <Group align="flex-end" gap="xs">
                      <FileInput
                        placeholder="Select a PDF"
                        accept="application/pdf"
                        value={pdfFile}
                        onChange={(f) => {
                          setPdfFile(f);
                          setPdfError(null);
                        }}
                        style={{ flex: 1 }}
                        clearable
                      />
                      <Button
                        size="xs"
                        onClick={() => pdfFile && attachPdf.mutate(pdfFile)}
                        disabled={!pdfFile}
                        loading={attachPdf.isPending}
                      >
                        Attach
                      </Button>
                    </Group>
                  )}
                  {pdfError && (
                    <Text c="red" size="sm">
                      {pdfError}
                    </Text>
                  )}
                </div>
              )}
              {/* BHL item link: only for a saved reference, and only when BHL is configured (or already
                  linked). Piece 1 -- names citing this reference then find the exact page within it. */}
              {reference && (bhlItemId != null || (bhlConfig?.available && !readOnly)) && (
                <div>
                  <Text size="sm" fw={500} mb={4}>
                    BHL item
                  </Text>
                  {bhlItemId != null ? (
                    <Group gap="xs">
                      <Anchor
                        href={`https://www.biodiversitylibrary.org/item/${bhlItemId}`}
                        target="_blank"
                        rel="noreferrer"
                      >
                        BHL item {bhlItemId}
                      </Anchor>
                      {!readOnly && (
                        <Button
                          size="xs"
                          variant="subtle"
                          color="red"
                          onClick={() => clearBhl.mutate()}
                          loading={clearBhl.isPending}
                        >
                          Unlink
                        </Button>
                      )}
                    </Group>
                  ) : (
                    <Button size="xs" variant="light" onClick={() => setBhlOpen(true)}>
                      Find on BHL…
                    </Button>
                  )}
                </div>
              )}
              {reference && (
                <BhlLinkModal
                  pid={pid}
                  refId={reference.id}
                  prefill={reference.citation ?? reference.title ?? ''}
                  opened={bhlOpen}
                  onClose={() => setBhlOpen(false)}
                  onLinked={(updated) => {
                    setBhlItemId(updated.bhlItemId ?? null);
                    followOwnChange(updated);
                  }}
                />
              )}
              {reference && (
                <DoiCandidatesModal
                  pid={pid}
                  referenceId={reference.id}
                  opened={doiFindOpen}
                  onClose={() => setDoiFindOpen(false)}
                  onPick={(doi) => form.setFieldValue('doi', doi)}
                />
              )}
              <TextInput
                label="Accessed"
                placeholder="YYYY-MM-DD"
                {...form.getInputProps('accessed')}
              />
              <Textarea label="Remarks" rows={2} {...form.getInputProps('remarks')} />
            </Stack>
          </fieldset>
          <Group justify="flex-end">
            <Button variant="default" onClick={onClose}>
              {readOnly ? 'Close' : 'Cancel'}
            </Button>
            {!readOnly && (
              <Button type="submit" loading={mutation.isPending}>
                {reference ? 'Save' : 'Create'}
              </Button>
            )}
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
