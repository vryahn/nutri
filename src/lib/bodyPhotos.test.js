import { beforeEach, describe, expect, it, vi } from 'vitest';

const storage = vi.hoisted(() => ({ upload: vi.fn(), download: vi.fn(), remove: vi.fn(), info: vi.fn() }));
vi.mock('./supabase.js', () => ({ supabase: { storage: { from: () => storage } } }));

import { confirmBodyPhotoStorage } from './bodyPhotos.js';

const path = 'fixture/photo.jpg';
const jpeg = new Blob([new Uint8Array([255, 216, 255])], { type: 'image/jpeg' });
const lostResponse = Error('Response interrupted');
const active = () => {};

beforeEach(() => vi.resetAllMocks());

describe('progress photo acknowledgement', () => {
  it('recovers an ambiguous upload only when Storage contains the exact intended bytes', async () => {
    storage.upload.mockResolvedValue({ error: lostResponse });
    storage.download.mockResolvedValueOnce({ data: new Blob([new Uint8Array([255, 216, 1])]) });
    storage.download.mockResolvedValueOnce({ data: jpeg.slice() });
    storage.info.mockResolvedValue({ data: { name: path } });
    const operation = { kind: 'add', path, blob: jpeg };
    await expect(confirmBodyPhotoStorage(operation, active)).rejects.toBe(lostResponse);
    await expect(confirmBodyPhotoStorage(operation, active)).resolves.toBe(true);
    expect(storage.upload).toHaveBeenLastCalledWith(path, jpeg, { contentType: 'image/jpeg', upsert: false });
    expect(storage.download).toHaveBeenLastCalledWith(path, {}, { cache: 'no-store' });
  });

  it('keeps an ambiguous upload pending when cached bytes match but the object no longer exists', async () => {
    const missing = { status: 400, statusCode: '404', message: 'Object not found' };
    storage.upload.mockResolvedValueOnce({ error: lostResponse }).mockResolvedValueOnce({ error: null });
    storage.download.mockResolvedValue({ data: jpeg.slice() });
    storage.info.mockResolvedValue({ error: missing });
    const operation = { kind: 'add', path, blob: jpeg };
    await expect(confirmBodyPhotoStorage(operation, active)).rejects.toBe(missing);
    await expect(confirmBodyPhotoStorage(operation, active)).resolves.toBe(true);
    expect(storage.upload).toHaveBeenCalledTimes(2);
    expect(storage.info).toHaveBeenCalledExactlyOnceWith(path);
  });

  it('keeps a deletion pending unless Storage confirms that its object is absent', async () => {
    storage.remove.mockResolvedValue({ error: lostResponse });
    storage.info.mockResolvedValueOnce({ data: { name: path } });
    storage.info.mockResolvedValueOnce({ error: { status: 400, statusCode: '404', message: 'Object not found' } });
    const operation = { kind: 'delete', path };
    await expect(confirmBodyPhotoStorage(operation, active)).rejects.toThrow('Photo still exists');
    await expect(confirmBodyPhotoStorage(operation, active)).resolves.toBe(false);
    expect(storage.info).toHaveBeenCalledWith(path);
  });

  it('checks the original session again before reconciling a failed upload', async () => {
    let accountSwitched = false;
    storage.upload.mockImplementation(async () => {
      accountSwitched = true;
      return { error: lostResponse };
    });
    const checkActive = () => { if (accountSwitched) throw Error('Photo session changed'); };
    await expect(confirmBodyPhotoStorage({ kind: 'add', path, blob: jpeg }, checkActive)).rejects.toThrow('Photo session changed');
    expect(storage.download).not.toHaveBeenCalled();
  });
});
