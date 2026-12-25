import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest';
import { api, ApiError } from './client';
import { readActiveObjectiveId, writeActiveObjectiveId } from './activeObjective';

describe('api client', () => {
  beforeEach(() => {
    document.cookie = 'XSRF-TOKEN=tok-123; path=/';
  });
  afterEach(() => {
    vi.restoreAllMocks();
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
    localStorage.clear();
  });

  test('a write to a project attaches the active objective as X-Objective-Id', async () => {
    writeActiveObjectiveId(4, 42);
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    await api('/api/projects/4/references', { method: 'POST', json: { citation: 'x' } });
    const [, init] = fetchMock.mock.calls.at(-1)!;
    expect((init?.headers as Record<string, string>)['X-Objective-Id']).toBe('42');
  });

  test('no active objective -> no X-Objective-Id header (ungrouped, the default)', async () => {
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    await api('/api/projects/4/references', { method: 'POST', json: { citation: 'x' } });
    const [, init] = fetchMock.mock.calls.at(-1)!;
    expect((init?.headers as Record<string, string>)['X-Objective-Id']).toBeUndefined();
  });

  test('the objective header is never sent on a GET', async () => {
    writeActiveObjectiveId(4, 42);
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(
      new Response(JSON.stringify([]), { status: 200 }),
    );
    await api('/api/projects/4/references');
    const [, init] = fetchMock.mock.calls.at(-1)!;
    expect((init?.headers as Record<string, string>)['X-Objective-Id']).toBeUndefined();
  });

  test("a different project's write does not carry project 4's objective", async () => {
    writeActiveObjectiveId(4, 42);
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    await api('/api/projects/9/references', { method: 'POST', json: { citation: 'x' } });
    const [, init] = fetchMock.mock.calls.at(-1)!;
    expect((init?.headers as Record<string, string>)['X-Objective-Id']).toBeUndefined();
  });

  test('a write refused because the objective is closed drops it, so trying again works', async () => {
    writeActiveObjectiveId(4, 42);
    vi.spyOn(global, 'fetch').mockImplementation(async (_url, init) =>
      (init?.headers as Record<string, string>)['X-Objective-Id']
        ? new Response(JSON.stringify({ error: 'non-open', code: 'objective_not_open' }), { status: 400 })
        : new Response(null, { status: 204 }),
    );
    const save = () => api('/api/projects/4/references', { method: 'POST', json: { citation: 'x' } });

    await expect(save()).rejects.toMatchObject({
      status: 400,
      message: expect.stringMatching(/^Not saved, because your work objective is no longer open/),
    });
    expect(readActiveObjectiveId(4)).toBeNull();
    await expect(save()).resolves.toBeUndefined();
  });

  test('a refused objective leaves one picked meanwhile alone, and other 400s do not drop any', async () => {
    writeActiveObjectiveId(4, 42);
    const fetchMock = vi.spyOn(global, 'fetch').mockImplementation(async () => {
      writeActiveObjectiveId(4, 43);
      return new Response(JSON.stringify({ code: 'objective_not_open' }), { status: 400 });
    });
    await expect(api('/api/projects/4/references', { method: 'POST' })).rejects.toThrow();
    expect(readActiveObjectiveId(4)).toBe(43);

    fetchMock.mockImplementation(async () => new Response(JSON.stringify({ error: 'bad year' }), { status: 400 }));
    await expect(api('/api/projects/4/references', { method: 'POST' })).rejects.toThrow('bad year');
    expect(readActiveObjectiveId(4)).toBe(43);
  });

  test('GET sends credentials and no CSRF header', async () => {
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ ok: true }), { status: 200 }),
    );
    await api('/api/me');
    const [, init] = fetchMock.mock.calls[0];
    expect(init?.credentials).toBe('include');
    expect((init?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBeUndefined();
  });

  test('POST includes the X-XSRF-TOKEN header from the cookie', async () => {
    const fetchMock = vi.spyOn(global, 'fetch').mockResolvedValue(new Response(null, { status: 204 }));
    await api('/api/projects', { method: 'POST', json: { slug: 'x', title: 'X' } });
    const [, init] = fetchMock.mock.calls.at(-1)!;
    expect((init?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('tok-123');
    expect(init?.body).toBe(JSON.stringify({ slug: 'x', title: 'X' }));
  });

  test('throws ApiError with the {error} body message', async () => {
    vi.spyOn(global, 'fetch').mockResolvedValue(
      new Response(JSON.stringify({ error: 'nope' }), { status: 409 }),
    );
    await expect(api('/api/projects', { method: 'POST', json: {} })).rejects.toMatchObject({
      status: 409,
      message: 'nope',
    } satisfies Partial<ApiError>);
  });
});
