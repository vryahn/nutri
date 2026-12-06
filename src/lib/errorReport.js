// Keep the release and bundled source coordinates needed to diagnose a crash.
// Messages, URL parameters, component props and interaction history can contain diary data.
export function errorReport(event) {
  const exceptions = event.exception?.values || [];
  const first = exceptions[0];
  if (!first) return null;
  if (first.type === 'EvalError' && first.stacktrace?.frames?.at(-2)?.filename === '<anonymous>') return null;
  const values = exceptions.map(error => {
    const type = /^(?:Type|Range|Reference|Syntax|URI|Eval|Aggregate)?Error$/.test(error.type) ? error.type : 'Error';
    const frames = [];
    for (const frame of error.stacktrace?.frames || []) {
      try {
        const url = new URL(frame.filename, location.origin);
        if (url.origin === location.origin && /^\/assets\/[\w.-]+\.js$/.test(url.pathname)) {
          frames.push({ filename: url.pathname, lineno: frame.lineno, colno: frame.colno });
        }
      } catch { /* injected and inline frames carry no bundled source location */ }
    }
    return { type, value: type, stacktrace: { frames } };
  });
  const { event_id, level, timestamp, environment, release, platform } = event;
  return { event_id, level, timestamp, environment, release, platform, exception: { values } };
}
