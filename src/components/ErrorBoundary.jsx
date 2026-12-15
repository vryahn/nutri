import { Component } from 'react';
import { errorReport } from '../lib/errorReport.js';

// Start monitoring in parallel. Only capture React errors after the privacy filter is installed.
const monitoring = import.meta.env.PROD && import.meta.env.VITE_SENTRY_DSN
  ? import('@sentry/react').then(({ init, captureException }) => {
    init({
      dsn: import.meta.env.VITE_SENTRY_DSN,
      ignoreErrors: [/Object Not Found Matching Id:/],
      sendDefaultPii: false,
      maxBreadcrumbs: 0,
      beforeSend: errorReport,
    });
    return captureException;
  }).catch(() => null)
  : null;

// Fixed bilingual text: if something broke at this level, there is no guarantee
// that i18n (or any other context) is still safe to use.
export default class ErrorBoundary extends Component {
  state = { hasError: false };

  static getDerivedStateFromError() {
    return { hasError: true };
  }

  componentDidCatch(error, info) {
    if (import.meta.env.DEV) console.error('ErrorBoundary', error, info);
    monitoring?.then(capture => capture?.(error));
  }

  render() {
    if (!this.state.hasError) return this.props.children;
    return (
      <div className="min-h-screen flex flex-col items-center justify-center gap-4 px-4 text-center bg-bg text-text">
        <p className="font-display text-xl">Algo salió mal · Something went wrong</p>
        <button
          onClick={() => window.location.reload()}
          className="min-h-[44px] px-4 rounded-xl bg-accent-deep text-on-accent font-medium press"
        >
          Recargar · Reload
        </button>
      </div>
    );
  }
}
