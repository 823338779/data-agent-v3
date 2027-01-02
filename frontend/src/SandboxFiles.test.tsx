import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { SandboxFiles } from './SandboxFiles';

const route = '/api/sandbox/sessions/chat_01/files/';
const file = { name: '价格 +%.txt', sizeBytes: 8, downloadUrl: route + '~5Lu35qC8ICslLnR4dA' };
const nestedFile = { name: 'charts/sales.png', sizeBytes: 128, downloadUrl: route + '~Y2hhcnRzL3NhbGVzLnBuZw' };
const receipt = (...files: unknown[]) => JSON.stringify({ exitCode: 0, files });

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it('restores multiple files including nested paths from the receipt without polling or executing markup', () => {
  vi.stubGlobal('fetch', vi.fn());
  const name = '<img src=x>';
  const result = receipt(file, nestedFile, { ...file, name, downloadUrl: route + '~PGltZyBzcmM9eD4' });
  render(<SandboxFiles result={result} />).unmount();
  render(<SandboxFiles result={result} />);
  expect(screen.getAllByRole('button')).toHaveLength(3);
  expect(screen.getByText(name)).toBeTruthy();
  expect(screen.getByText('charts/sales.png')).toBeTruthy();
  expect(document.querySelector('img')).toBeNull();
  expect(fetch).not.toHaveBeenCalled();
});

it('ignores invalid results, traversal and foreign URLs', () => {
  for (const result of ['oops', receipt(), receipt(null), JSON.stringify({ exitCode: 1, files: [file] }),
    receipt({ name: '../secret.txt', sizeBytes: 1, downloadUrl: route + '~Li4vc2VjcmV0LnR4dA' }),
    receipt({ name: 'a/../b.txt', sizeBytes: 1, downloadUrl: route + '~YS8uLi9iLnR4dA' }),
    ...['https://example.com', '//example.com', route + '..', route + 'a%2Fb', route + 'other.txt']
      .map(downloadUrl => receipt({ ...file, downloadUrl }))]) {
    render(<SandboxFiles result={result} />);
  }
  expect(screen.queryAllByRole('button')).toHaveLength(0);
});

it.each([404, 410])('reports unavailable files for %i', async status => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(null, { status })));
  render(<SandboxFiles result={receipt(file)} />);
  fireEvent.click(screen.getByRole('button'));
  expect(await screen.findByText('文件已过期或不存在')).toBeTruthy();
});
