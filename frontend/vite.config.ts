import { fileURLToPath } from 'node:url'
import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'
import { cspPlugin } from './csp.ts'
import { DEFAULT_API_BASE, DEFAULT_KEYCLOAK_AUTHORITY } from './src/config/defaults.ts'

// https://vite.dev/config/
export default defineConfig(({ mode }) => {
  // The env files next to this config, as Vite loads them for import.meta.env (whatever the cwd).
  const env = loadEnv(mode, fileURLToPath(new URL('.', import.meta.url)), 'VITE_')
  const apiBase = env.VITE_API_BASE ?? DEFAULT_API_BASE
  const authority = env.VITE_KEYCLOAK_AUTHORITY ?? DEFAULT_KEYCLOAK_AUTHORITY
  return {
    plugins: [react(), cspPlugin(apiBase, authority)],
  }
})
