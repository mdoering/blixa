import { describe, expect, test } from 'vitest';
import type { NameUsage } from '../api/types';
import { describeField, editedFields, mergeEdits, toFormValues } from './usageForm';

const usage = {
  scientificName: 'Aus bus', authorship: 'Smith', rank: 'species', status: 'ACCEPTED',
  remarks: null, genderAgreement: null, publishedInReferenceId: 7, alternativeId: ['ipni:1', 'ipni:2'],
} as unknown as NameUsage;
const loaded = toFormValues(usage, ['ipni']);

describe('editedFields', () => {
  test('a freshly loaded form has none, however emptiness is written', () => {
    expect(editedFields(loaded, loaded)).toEqual([]);
    expect(editedFields(loaded, { ...loaded, nomStatus: null as unknown as string })).toEqual([]);
  });
  test('"no agreement" is an edit of an unknown agreement', () => {
    expect(editedFields(loaded, { ...loaded, genderAgreement: false })).toEqual(['genderAgreement']);
  });
  test('identifiers are compared per scope', () => {
    expect(editedFields(loaded, { ...loaded, identifiers: { ipni: '1' } })).toEqual(['identifiers.ipni']);
  });
});

describe('mergeEdits', () => {
  test('keeps edits and takes the new value of everything else', () => {
    const { values, conflicts } = mergeEdits(
      loaded,
      { ...loaded, remarks: 'mine', identifiers: { ipni: '3' } },
      { ...loaded, authorship: 'Smith, 1900' },
    );
    expect(values).toEqual({
      ...loaded, authorship: 'Smith, 1900', remarks: 'mine', identifiers: { ipni: '3' },
    });
    expect(conflicts).toEqual([]);
  });
  test('reports a field changed on both sides, unless to the same value', () => {
    const mine = { ...loaded, remarks: 'mine', authorship: 'Jones' };
    const { values, conflicts } = mergeEdits(loaded, mine, { ...loaded, remarks: 'theirs', authorship: 'Jones' });
    expect(values.remarks).toBe('mine');
    expect(conflicts).toEqual(['remarks']);
  });
  test('adds the identifier fields once the scopes are known, without touching other edits', () => {
    const early = toFormValues(usage, []);
    const { values } = mergeEdits(early, { ...early, remarks: 'mine' }, loaded);
    expect(values).toEqual({ ...loaded, remarks: 'mine' });
  });
});

test('describeField names a field and its value', () => {
  expect(describeField(loaded, 'authorship')).toBe('Authorship: Smith');
  expect(describeField(loaded, 'remarks')).toBe('Remarks: empty');
  expect(describeField(loaded, 'publishedInReferenceId')).toBe('Published in reference: #7');
  expect(describeField(loaded, 'identifiers.ipni')).toBe('IPNI: 1, 2');
});
