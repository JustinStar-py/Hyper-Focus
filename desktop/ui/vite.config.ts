import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vite';
import { svelte } from '@sveltejs/vite-plugin-svelte';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export default defineConfig(({ mode }) => {
  const isPreview = mode === 'preview';
  const adapterFile = isPreview
    ? path.resolve(__dirname, 'src/api/mockAdapter.ts')
    : path.resolve(__dirname, 'src/api/tauriAdapter.ts');

  return {
    plugins: [svelte()],
    base: isPreview ? './' : '/',
    clearScreen: false,
    resolve: {
      alias: {
        '@backend-adapter': adapterFile,
      },
    },
    define: {
      __HF_PREVIEW_MODE__: JSON.stringify(isPreview),
    },
    server: {
      port: isPreview ? 4173 : 1420,
      strictPort: !isPreview,
      host: '127.0.0.1',
    },
    build: {
      target: 'es2022',
      sourcemap: false,
      emptyOutDir: true,
    },
  };
});
