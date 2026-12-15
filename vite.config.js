import { gzipSync } from 'node:zlib';
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import { VitePWA } from 'vite-plugin-pwa';
import { nativeContract } from './scripts/native-contract.mjs';

export default defineConfig({
  server: { port: Number(process.env.PORT) || 5173 },
  plugins: [
    react(),
    {
      name: 'initial-js-budget',
      apply: 'build',
      writeBundle(_, bundle) {
        const entry = Object.values(bundle).find(chunk =>
          chunk.type === 'chunk' && chunk.isEntry && chunk.facadeModuleId?.endsWith('/index.html'));
        if (!entry) this.error('No se pudo identificar el JS de entrada de index.html.');
        const bytes = gzipSync(entry.code).byteLength;
        if (bytes > 250_000) this.error(`JS inicial de Nutri: ${bytes} bytes gzip. Máximo 250000 (BIBLIA §5.1).`);
      },
    },
    // Lets the installed macOS app detect it was built against older contracts.
    {
      name: 'native-contract',
      apply: 'build',
      generateBundle() {
        this.emitFile({ type: 'asset', fileName: 'native-contract.json', source: JSON.stringify({ contract: nativeContract() }) + '\n' });
      },
    },
    VitePWA({
      registerType: 'autoUpdate',
      injectRegister: false,
      // /about is the static landing page: without this, the installed SW
      // would rewrite it to the app shell on clients with the PWA.
      workbox: { navigateFallbackDenylist: [/^\/about/] },
      includeAssets: ['icon.svg', 'apple-touch-icon.png'],
      manifest: {
        name: 'Nutrimetry',
        short_name: 'nutri.',
        description: 'Registro nutricional personal',
        theme_color: '#071010',
        background_color: '#071010',
        display: 'standalone',
        start_url: '/',
        icons: [
          { src: 'icon.svg', sizes: 'any', type: 'image/svg+xml', purpose: 'any' },
          { src: 'icon-192.png', sizes: '192x192', type: 'image/png' },
          { src: 'icon-512.png', sizes: '512x512', type: 'image/png' },
        ],
      },
    }),
  ],
});
