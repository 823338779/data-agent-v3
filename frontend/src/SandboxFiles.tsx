import { useState } from 'react';
import { ApiError, downloadSandboxFile } from './api';
import type { SandboxFile } from './types';

function isSandboxFile(file: SandboxFile): boolean {
  if (typeof file?.name !== 'string' || typeof file.downloadUrl !== 'string' ||
      !Number.isSafeInteger(file.sizeBytes) || file.sizeBytes < 0) return false;
  const match = /^\/api\/sandbox\/runs\/[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\/files\/([^/?#\\]+)$/.exec(file.downloadUrl);
  const segment = /^[a-zA-Z0-9._-]+$/.test(file.name) ? file.name
    : '~' + btoa(String.fromCharCode(...new TextEncoder().encode(file.name)))
      .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  return !!match && !['.', '..'].includes(file.name) && !/[/\\\x00-\x1f\x7f]/.test(file.name)
    && match[1] === segment;
}

function FileDownload({ file }: { file: SandboxFile }) {
  const [error, setError] = useState('');
  const [loading, setLoading] = useState(false);
  async function download() {
    setLoading(true);
    setError('');
    try {
      await downloadSandboxFile(file);
    } catch (err) {
      setError(err instanceof ApiError && [404, 410].includes(err.status)
        ? '文件已过期或不存在' : '文件下载失败，请重试。');
    } finally {
      setLoading(false);
    }
  }
  return <div className="sandbox-file">
    <strong>{file.name}</strong>
    <span>{file.sizeBytes.toLocaleString()} B</span>
    <button type="button" onClick={download} disabled={loading}>{loading ? '下载中…' : '下载文件'}</button>
    {error && <span role="alert">{error}</span>}
  </div>;
}

export function SandboxFiles({ result }: { result: string }) {
  let files: SandboxFile[];
  try {
    const receipt = JSON.parse(result);
    if (receipt.exitCode !== 0 || !Array.isArray(receipt.files)) return null;
    files = receipt.files.filter(isSandboxFile);
  } catch {
    return null;
  }
  return files.map(file => <FileDownload key={file.downloadUrl} file={file} />);
}
