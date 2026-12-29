// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import React, { useState } from 'react';
import { colors } from '../config/uiConfig';
import { strings } from '../config/strings';

const ConfigPanel: React.FC = () => {
  // Closed by default: the panel is intentionally empty, so it should rest as
  // a single quiet line instead of an open, empty box. The open state is not
  // persisted — every visit starts closed.
  const [open, setOpen] = useState<boolean>(false);

  return (
    <div style={{ border: '2px solid ' + colors.configBorder, borderRadius: 10, background: colors.configBackground }}>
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
          padding: 12,
          cursor: 'pointer',
          border: 'none',
          borderBottom: open ? ('1px solid ' + colors.configBorder) : 'none',
          background: colors.configBackground,
          borderRadius: open ? '10px 10px 0 0' : 10,
          color: colors.bodyText,
        }}
      >
        <span
          aria-hidden="true"
          style={{ display: 'inline-block', transform: open ? 'rotate(90deg)' : 'none', transition: 'transform 0.2s', marginRight: 6 }}
        >
          {strings.configPanel.collapseToggle}
        </span>
        {strings.configPanel.heading}
      </button>
      {open && (
        <div style={{ padding: 16 }}>
          <div style={{ color: colors.mutedText }}>{strings.configPanel.emptyNotice}</div>
        </div>
      )}
    </div>
  );
};

export default ConfigPanel;
