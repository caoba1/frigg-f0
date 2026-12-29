// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useEffect, useState } from 'react';
import { subscribeLogs, getLogs } from '../utils/debug';
import { colors } from '../config/uiConfig';
import { strings } from '../config/strings';

const DebugLog: React.FC = () => {
  const [lines, setLines] = useState<string[]>(() => getLogs().slice(-20));
  // Collapsed by default: these are developer messages, and seeing them on
  // the initial screen makes a healthy app look broken. Same collapsible
  // pattern as ConfigPanel.
  const [open, setOpen] = useState<boolean>(false);
  useEffect(() => {
    const unsub = subscribeLogs((msg) => {
      setLines(l => [...l.slice(-18), msg]);
    });
    return unsub;
  }, []);
  return (
    <div style={{ border: '1px solid ' + colors.border, borderRadius: 10, background: colors.white }}>
      <button
        type="button"
        aria-expanded={open}
        onClick={() => setOpen(o => !o)}
        style={{
          display: 'block',
          width: '100%',
          textAlign: 'left',
          fontWeight: 600,
          fontSize: 16,
          fontFamily: 'inherit',
          padding: '12px 16px',
          cursor: 'pointer',
          border: 'none',
          background: 'none',
          color: colors.bodyText,
        }}
      >
        <span
          aria-hidden="true"
          style={{ display: 'inline-block', transform: open ? 'rotate(90deg)' : 'none', transition: 'transform 0.2s', marginRight: 6 }}
        >
          ›
        </span>
        {strings.debugLog.heading}
      </button>
      {open && (
        <div style={{ maxHeight: 200, overflow: 'auto', fontFamily: 'monospace', fontSize: 12, padding: '0 16px 12px' }}>
          {lines.slice().reverse().map((l, i) => <div key={i} style={{ opacity: 0.95 }}>{l}</div>)}
        </div>
      )}
    </div>
  );
};

export default DebugLog;
