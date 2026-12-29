// frigg
// Copyright (C) 2026 Carlos de Obaldia Pastor
// SPDX-License-Identifier: AGPL-3.0-or-later

import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  root: '.',
  server: {
    // Bind IPv4 explicitly: without this Vite may listen on IPv6 only
    // (pc00, 2026-12-29) and Firefox cannot reach http://127.0.0.1:5173.
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      // Forward API calls to whichever backend owns 8080: Java (run_local_java.sh) or Python (run_local_python.sh).
      '/api': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
  },
});
