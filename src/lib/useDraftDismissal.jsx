import { useState } from 'react';
import { flushSync } from 'react-dom';
import ConfirmSheet from '../components/ConfirmSheet.jsx';
import { t } from './i18n.js';

export function useDraftDismissal(hasDraft, onClose) {
  const [confirming, setConfirming] = useState(false);
  function requestClose() {
    if (hasDraft) setConfirming(true);
    else onClose();
  }
  function discardDraft() {
    // Restore focus to the underlying sheet before dismissing that sheet too.
    flushSync(() => setConfirming(false));
    onClose();
  }
  const confirmation = confirming && (
    <ConfirmSheet
      title={t('¿Descartar los cambios?')}
      body={t('Hay cambios sin guardar. Si cierras, se perderán.')}
      confirmLabel={t('Descartar')}
      onConfirm={discardDraft}
      onClose={() => setConfirming(false)}
    />
  );
  return { requestClose, confirmation };
}
