import { expect, it, vi } from 'vitest';
import { errorReport } from './errorReport.js';

it('keeps the bundled crash location and omits private diary, request and user content', () => {
  vi.stubGlobal('location', { origin: 'https://nutri.example' });
  try {
    const privateValue = 'DIARY-QA-PRIVATE';
    const report = errorReport({
      event_id: 'event', request: { url: '/?key=' + privateValue }, user: { email: privateValue },
      extra: { text: privateValue }, breadcrumbs: [{ message: privateValue }],
      exception: { values: [{ type: 'TypeError', value: privateValue, stacktrace: { frames: [
        { filename: '/assets/App-abc.js?q=' + privateValue, function: privateValue, lineno: 8, colno: 12 },
        { filename: 'https://external.example/' + privateValue },
      ] } }] },
    });
    expect(JSON.stringify(report)).not.toContain(privateValue);
    expect(report.exception.values[0].stacktrace.frames).toEqual([{ filename: '/assets/App-abc.js', lineno: 8, colno: 12 }]);
  } finally { vi.unstubAllGlobals(); }
});
