import { useRef } from 'react';
import { useBeforeUnload, useBlocker } from 'react-router';
export const leave = '有未儲存的變更，確定要離開嗎？';
export function useUnsaved(dirty: boolean) {
  const saved = useRef(false);
  useBlocker(() => !saved.current && dirty && !window.confirm(leave));
  useBeforeUnload((e) => {
    if (!saved.current && dirty) {
      e.preventDefault();
      e.returnValue = true;
    }
  });
  return {
    markSaved: () => {
      saved.current = true;
    },
    canLeave: () => !dirty || window.confirm(leave),
  };
}
